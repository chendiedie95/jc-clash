// nodeexit.go：v2.8.0 逐节点出口探针。
//
// 节点列表每个节点显示出口 IP 的国家/运营商（不只是延迟）。
// 复用现有测速通道 + ip-api 多源回落（lookupEgressGeo）。
// 当前节点直接经本机混合端口查；非当前节点起一个临时 mihomo 子进程，
// 只含该节点的最小配置，经临时混合端口查，超时、杀进程、清理临时目录。
// IP 只存掩码，不存完整出口 IP。
// 节流：只自动测收藏节点和当前分组，或手动触发；每节点 1 小时缓存；
// 一批最多 10 个；临时核心一次只跑一个，顺序探。
// 与安卓 NodeExitProbe 对齐（节流规则、缓存时长、批量上限一致）。
package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"gopkg.in/yaml.v3"
)

// NodeExitInfo：一个节点的出口探针结果（只存掩码 IP）。
// v2.9.0：缓存的键改成节点 ID（Node 是显示名），订阅刷新改了名
// 探针记录还认得出同一节点。
type NodeExitInfo struct {
	ID       string `json:"id"`
	Node     string `json:"node"`
	MaskedIP string `json:"masked_ip"`
	Country  string `json:"country"`
	Org      string `json:"org"`
	OK       bool   `json:"ok"`
	ProbedAt int64  `json:"probed_at"` // 毫秒时间戳
}

// DisplayText：列表里显示的“国家 · 运营商”。
func (e NodeExitInfo) DisplayText() string {
	if !e.OK {
		return "未测"
	}
	if e.Org != "" {
		return e.Country + " · " + e.Org
	}
	return e.Country
}

const (
	nodeExitCacheTTL = time.Hour
	nodeExitMaxBatch = 10
)

// nodeExitCandidate：批量挑选的候选（纯函数入参）。
type nodeExitCandidate struct {
	Name      string
	Favorite  bool
	InGroup   bool
	Manual    bool
}

// shouldProbeNodeExit：节流判断（纯函数，可单测）——
// 缓存期内不探；手动触发可探；自动只探收藏或当前分组节点。
func shouldProbeNodeExit(isFavorite, inCurrentGroup, manual bool, nowMs, lastProbeMs int64) bool {
	if nowMs-lastProbeMs < int64(nodeExitCacheTTL/time.Millisecond) {
		return false
	}
	if manual {
		return true
	}
	return isFavorite || inCurrentGroup
}

// pickNodeExitBatch：挑一批要测的节点（纯函数，可单测）——
// 手动优先，其次收藏，再当前分组；最多 10 个；跳过缓存期内的。
func pickNodeExitBatch(cands []nodeExitCandidate, lastProbe map[string]int64, nowMs int64) []string {
	var manual, fav, grp []string
	for _, c := range cands {
		if last, ok := lastProbe[c.Name]; ok && nowMs-last < int64(nodeExitCacheTTL/time.Millisecond) {
			continue
		}
		switch {
		case c.Manual:
			manual = append(manual, c.Name)
		case c.Favorite:
			fav = append(fav, c.Name)
		case c.InGroup:
			grp = append(grp, c.Name)
		}
	}
	out := append(append(append([]string{}, manual...), fav...), grp...)
	if len(out) > nodeExitMaxBatch {
		out = out[:nodeExitMaxBatch]
	}
	return out
}

// nodeExitGet：按节点 ID 取缓存（没测过返回 false）。
func (a *App) nodeExitGet(id string) (NodeExitInfo, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.state.NodeExit == nil {
		return NodeExitInfo{}, false
	}
	info, ok := a.state.NodeExit[id]
	return info, ok
}

// nodeExitIDForName：节点名 → 节点 ID（先按池里的 lock，找不到按
// 节点定义算指纹；池里也没有就返回名字本身当键，老数据还能对上）。
func (a *App) nodeExitIDForName(name string) string {
	a.mu.Lock()
	defer a.mu.Unlock()
	pool := a.nodePoolLocked()
	if id := pool.idForName(a.currentSubKeyLocked(), name); id != "" {
		return id
	}
	for _, p := range a.proxyMaps {
		if m, ok := p.(map[string]interface{}); ok {
			if n, _ := m["name"].(string); n == name {
				return nodeIDFor(m)
			}
		}
	}
	return name
}

// nodeExitPut：写缓存并存盘（键是节点 ID，ID 为空时回落到名字）。
func (a *App) nodeExitPut(info NodeExitInfo) {
	key := info.ID
	if key == "" {
		key = info.Node
	}
	a.mu.Lock()
	if a.state.NodeExit == nil {
		a.state.NodeExit = map[string]NodeExitInfo{}
	}
	a.state.NodeExit[key] = info
	a.mu.Unlock()
	a.saveState()
}

// freeTCPPort：找一个空闲本机 TCP 端口（临时核心混合端口用）。
func freeTCPPort() int {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0
	}
	defer ln.Close()
	return ln.Addr().(*net.TCPAddr).Port
}

// waitTCPPort：等端口能连上（临时核心启动用；超时返回 false）。
func waitTCPPort(host string, port int, timeout time.Duration) bool {
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		conn, err := net.DialTimeout("tcp", net.JoinHostPort(host, fmt.Sprint(port)), 500*time.Millisecond)
		if err == nil {
			conn.Close()
			return true
		}
		time.Sleep(200 * time.Millisecond)
	}
	return false
}

// buildNodeExitTempConfig：临时核心的最小配置（纯函数，可单测）——
// 只含目标节点一个代理 + PROXY 策略组 + MATCH 兜底。
func buildNodeExitTempConfig(nodeDef map[string]interface{}, name string, mixPort int) map[string]interface{} {
	return map[string]interface{}{
		"mixed-port": mixPort,
		"allow-lan":  false,
		"mode":       "rule",
		"log-level":  "warning",
		"ipv6":       false,
		"proxies":    []interface{}{nodeDef},
		"proxy-groups": []interface{}{
			map[string]interface{}{
				"name":    "PROXY",
				"type":    "select",
				"proxies": []interface{}{name},
			},
		},
		"rules": []interface{}{"MATCH,PROXY"},
	}
}

// probeNodeExitCurrent：探当前节点的出口（经本机混合端口，多源回落）。
func (a *App) probeNodeExitCurrent(name string) NodeExitInfo {
	now := time.Now().UnixMilli()
	fail := NodeExitInfo{ID: a.nodeExitIDForName(name), Node: name, ProbedAt: now}
	a.mu.Lock()
	running := a.running
	a.mu.Unlock()
	if !running {
		return fail
	}
	res, _, _ := lookupEgressGeo("zh", func(rawURL string) ([]byte, error) {
		return a.queryEgressViaProxy(rawURL, 8*time.Second)
	})
	if res.IP == "" {
		return fail
	}
	return NodeExitInfo{
		ID: fail.ID, Node: name, MaskedIP: maskIP(res.IP),
		Country: res.Country, Org: res.Org, OK: true, ProbedAt: now,
	}
}

// probeNodeExitTempCore：探非当前节点的出口（临时 mihomo 子进程）。
// 找不到节点定义、核心文件缺失、校验/启动/查询失败都返回 OK=false，不编数字。
func (a *App) probeNodeExitTempCore(name string) NodeExitInfo {
	now := time.Now().UnixMilli()
	fail := NodeExitInfo{ID: a.nodeExitIDForName(name), Node: name, ProbedAt: now}
	a.mu.Lock()
	var def map[string]interface{}
	for _, p := range a.proxyMaps {
		if m, ok := p.(map[string]interface{}); ok {
			if n, _ := m["name"].(string); n == name {
				def = m
				break
			}
		}
	}
	corePath := a.corePath()
	a.mu.Unlock()
	if def == nil {
		return fail
	}
	if _, err := os.Stat(corePath); err != nil {
		return fail
	}
	dir, err := os.MkdirTemp("", "jcgo-nodeexit-*")
	if err != nil {
		return fail
	}
	defer os.RemoveAll(dir)
	mixPort := freeTCPPort()
	if mixPort == 0 {
		return fail
	}
	out, err := yaml.Marshal(buildNodeExitTempConfig(def, name, mixPort))
	if err != nil {
		return fail
	}
	cfgPath := filepath.Join(dir, "config.yaml")
	if err := os.WriteFile(cfgPath, out, 0600); err != nil {
		return fail
	}
	// 先校验（-t），不过不启动。
	if _, err := exec.Command(corePath, "-t", "-d", dir, "-f", cfgPath).Output(); err != nil {
		return fail
	}
	cmd := exec.Command(corePath, "-d", dir)
	cmd.Dir = dir
	if err := cmd.Start(); err != nil {
		return fail
	}
	defer func() {
		if cmd.Process != nil {
			cmd.Process.Kill()
		}
		cmd.Wait()
	}()
	if !waitTCPPort("127.0.0.1", mixPort, 10*time.Second) {
		return fail
	}
	proxyURL, _ := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", mixPort))
	fetch := func(rawURL string) ([]byte, error) {
		client := &http.Client{
			Transport: &http.Transport{Proxy: http.ProxyURL(proxyURL)},
			Timeout:   8 * time.Second,
		}
		resp, err := client.Get(rawURL)
		if err != nil {
			return nil, err
		}
		defer resp.Body.Close()
		if resp.StatusCode != 200 {
			return nil, fmt.Errorf("状态码 %d", resp.StatusCode)
		}
		return io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	}
	res, _, _ := lookupEgressGeo("zh", fetch)
	if res.IP == "" {
		return fail
	}
	return NodeExitInfo{
		ID: fail.ID, Node: name, MaskedIP: maskIP(res.IP),
		Country: res.Country, Org: res.Org, OK: true, ProbedAt: now,
	}
}

// probeNodeExit：探一个节点（当前节点走本机通道，其余走临时核心），
// 结果写缓存。调用方在后台 goroutine 里跑，别在 HTTP 处理里同步等。
func (a *App) probeNodeExit(name string) NodeExitInfo {
	a.mu.Lock()
	current := a.state.SelectedNode
	running := a.running
	a.mu.Unlock()
	var info NodeExitInfo
	if running && name == current {
		info = a.probeNodeExitCurrent(name)
	} else {
		info = a.probeNodeExitTempCore(name)
	}
	a.nodeExitPut(info)
	return info
}

// nodeExitCurrentGroup：当前节点所在的自建策略组里的节点名
// （没进任何自建组时返回空，批量探针只探收藏）。
func (a *App) nodeExitCurrentGroup() map[string]bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	inGroup := map[string]bool{}
	current := a.state.SelectedNode
	if current == "" {
		return inGroup
	}
	for _, g := range a.state.ProxyGroups {
		found := false
		for _, m := range g.Proxies {
			if m == current {
				found = true
				break
			}
		}
		if found {
			for _, m := range g.Proxies {
				inGroup[m] = true
			}
		}
	}
	return inGroup
}

// apiNodeExit：逐节点出口探针接口。
// GET：返回全部缓存；POST {action:"probe",node} 手动探一个；
// POST {action:"probe-batch"} 按节流策略批量探（后台顺序跑，UI 轮询 GET 看结果）。
func apiNodeExit(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		exits := map[string]NodeExitInfo{}
		for k, v := range app.state.NodeExit {
			exits[k] = v
		}
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "exits": exits})
		return
	}
	var req struct {
		Action string `json:"action"` // probe | probe-batch
		Node   string `json:"node"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	switch req.Action {
	case "probe":
		node := strings.TrimSpace(req.Node)
		if node == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误：node 不能为空"})
			return
		}
		known := node == autoGroupName
		app.mu.Lock()
		for _, n := range app.proxies {
			if n == node {
				known = true
				break
			}
		}
		app.mu.Unlock()
		if !known {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "节点不在当前订阅里"})
			return
		}
		go app.probeNodeExit(node)
		writeJSON(w, map[string]interface{}{"ok": true, "probing": true, "node": node})
	case "probe-batch":
		app.mu.Lock()
		proxies := append([]string{}, app.proxies...)
		favs := map[string]bool{}
		for _, f := range app.state.Favorites {
			favs[f] = true
		}
		lastProbe := map[string]int64{}
		for _, info := range app.state.NodeExit {
			// v2.9.0：缓存的键是节点 ID，批量挑选按名字算，取显示名的上次探针时间。
			lastProbe[info.Node] = info.ProbedAt
		}
		app.mu.Unlock()
		inGroup := app.nodeExitCurrentGroup()
		var cands []nodeExitCandidate
		for _, n := range proxies {
			if n == autoGroupName {
				continue
			}
			cands = append(cands, nodeExitCandidate{
				Name: n, Favorite: favs[n], InGroup: inGroup[n],
			})
		}
		batch := pickNodeExitBatch(cands, lastProbe, time.Now().UnixMilli())
		go func() {
			for _, n := range batch {
				app.probeNodeExit(n)
			}
		}()
		writeJSON(w, map[string]interface{}{"ok": true, "probing": batch})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
	}
}

// nodeExitJSONLocked：节点列表接口里附带的出口缓存；调用方须已持 a.mu
// （apiStatus 已持锁，调这个；没持锁的调用方用 nodeExitJSON）。
func (a *App) nodeExitJSONLocked() map[string]NodeExitInfo {
	out := map[string]NodeExitInfo{}
	for k, v := range a.state.NodeExit {
		out[k] = v
	}
	return out
}

// nodeExitJSON：同上（自己拿锁；没持锁的调用方用，如 apiProxies）。
func (a *App) nodeExitJSON() map[string]NodeExitInfo {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.nodeExitJSONLocked()
}
