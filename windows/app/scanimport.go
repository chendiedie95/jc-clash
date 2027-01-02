// scanimport.go — 扫码导入节点（v2.3.3，移植自安卓 ScanImport + NodeUriParser）。
//
// 背景：v2.3.1 之前扫码只认 https 订阅链接，单节点码（小火箭分享的二维码）
// 一律被拒。安卓 v2.3.2 新写了 NodeUriParser + ScanImport，把单节点码导进
// 本地“扫码节点”订阅；Windows 的订阅解析器已有 parseProxyURI（认单节点 URI），
// 这里只做分类 + 存取 + 导入流程，解析复用 parseProxyURI。
// v2.3.3：小火箭分享订阅的二维码是 sub://<base64>，扫码分类不认 sub 这个头，
// 落到节点解析器就报“不支持的协议：sub”；现在 classifyScanned 先剥 sub://
// 再解 base64，解出的文本递归走正常分类。
//
// 分类（classifyScanned）：
//   - 订阅链接：单行 https://… → 走原 doImportSubscription 流程；
//   - sub://：小火箭分享订阅（v2.3.3），剥头解 base64 后递归分类；
//   - 单节点：vless/vmess/trojan/ss/hy2/tuic/anytls/socks5/http 等 URI，
//     或整条 URI 再包一层 base64（最多解两层）；多行节点码一次全导，
//     坏行只跳过那行并记原因；
//   - 不合法：内容不对给明确提示（“这不是节点码/订阅链接”“扫到的不是 https
//     订阅链接，已拒绝导入”“没扫到内容”等）。
//
// 存储：扫码节点存 dataDir/scanned.yaml（{"proxies": [...]})，照安卓 SubStore
// 存 yaml 的做法——parseYAMLProxies 直接复用校验/归一化，不用 JSON 浮点往返。
// 订阅列表里它占一行，URL 用哨兵 local://scanned（UI 用 url 当主键，空串不行）；
// 名字是“扫码节点”，同名节点覆盖不重复。

package main

import (
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"

	"gopkg.in/yaml.v3"
)

// scannedSubName / scannedSubURL：扫码节点在订阅列表里的名字与主键 URL。
// local://scanned 不是真链接，只是个哨兵——subDisplayName 不认 host "scanned" 就会
// 回落到存下来的名字“扫码节点”；subMaskURL 无 userinfo 原样返回，UI 删除确认框里
// 特判显示名字而不是这串哨兵。
const (
	scannedSubName = "扫码节点"
	scannedSubURL  = "local://scanned"
)

// scanKind：扫码内容的三类。
type scanKind int

const (
	scanInvalid      scanKind = iota // 不合法，给明确提示
	scanSubscription                 // 订阅链接
	scanNodes                        // 单节点（一个或多个）
)

// scanOutcome：一次分类的结果。
type scanOutcome struct {
	kind    scanKind
	url     string        // 订阅链接（kind=scanSubscription 时）
	proxies []interface{} // 解析好的节点（kind=scanNodes 时）
	reason  string        // 不合法时的提示（kind=scanInvalid 时）
	skipped []string      // 多行导入时被跳过的行及原因
}

// proxyName：取节点 map 里的 name（不是 map 或没名字时返回 ""）。
func proxyName(m interface{}) string {
	if pm, ok := m.(map[string]interface{}); ok {
		if n, _ := pm["name"].(string); n != "" {
			return n
		}
	}
	return ""
}

// scannedPath：扫码节点文件的完整路径。
func (a *App) scannedPath() string {
	return filepath.Join(a.dataDir, "scanned.yaml")
}

// loadScannedNodes：读扫码节点文件。不存在返回空、nil（还没扫过码）；
// 存在但解析失败返回错误——不静默覆盖，避免把坏文件当空处理丢了节点。
func (a *App) loadScannedNodes() ([]interface{}, []string, error) {
	b, err := os.ReadFile(a.scannedPath())
	if err != nil {
		if os.IsNotExist(err) {
			return nil, nil, nil
		}
		return nil, nil, err
	}
	proxies, names, err := parseYAMLProxies(b)
	if err != nil {
		return nil, nil, fmt.Errorf("扫码节点文件损坏：%w", err)
	}
	return proxies, names, nil
}

// saveScannedNodes：把节点写回扫码节点文件（0600）。
func (a *App) saveScannedNodes(maps []interface{}) error {
	b, err := yaml.Marshal(map[string]interface{}{"proxies": maps})
	if err != nil {
		return err
	}
	return os.WriteFile(a.scannedPath(), b, 0600)
}

// mergeScannedNodes：按名合并扫码节点，同名新覆盖旧（不重复），返回合并后的
// 节点与名字。顺序：先旧后新，新节点追加在末尾。
func mergeScannedNodes(existing []interface{}, fresh []interface{}) ([]interface{}, []string) {
	merged := append([]interface{}{}, existing...)
	idx := map[string]int{}
	for i, m := range merged {
		if n := proxyName(m); n != "" {
			idx[n] = i
		}
	}
	for _, m := range fresh {
		n := proxyName(m)
		if n == "" {
			continue
		}
		if i, ok := idx[n]; ok {
			merged[i] = m
		} else {
			idx[n] = len(merged)
			merged = append(merged, m)
		}
	}
	names := make([]string, 0, len(merged))
	for _, m := range merged {
		if n := proxyName(m); n != "" {
			names = append(names, n)
		}
	}
	return merged, names
}

// classifyScanned：把扫码得到的原始文本分成三类（订阅 / 单节点 / 不合法）。
func classifyScanned(raw string) scanOutcome {
	return classifyScannedDepth(raw, 0)
}

func classifyScannedDepth(raw string, depth int) scanOutcome {
	lines := []string{}
	for _, ln := range strings.Split(raw, "\n") {
		ln = strings.TrimSpace(ln)
		if ln != "" {
			lines = append(lines, ln)
		}
	}
	if len(lines) == 0 {
		return scanOutcome{kind: scanInvalid, reason: "没扫到内容"}
	}
	if len(lines) == 1 {
		return classifyScannedSingle(lines[0], depth)
	}
	// 多行：逐行分类，节点全导；订阅链接混在里面记为跳过（不能和节点码混着导），
	// 坏行只跳过那行并记原因。
	var nodes []interface{}
	var skipped []string
	for _, ln := range lines {
		one := classifyScannedSingle(ln, depth)
		switch one.kind {
		case scanNodes:
			nodes = append(nodes, one.proxies...)
		case scanSubscription:
			skipped = append(skipped, "订阅链接不能和节点码混在一起："+ln)
		default:
			skipped = append(skipped, one.reason)
		}
	}
	if len(nodes) == 0 {
		reason := "这不是节点码/订阅链接"
		if len(skipped) > 0 {
			reason = skipped[0]
		}
		return scanOutcome{kind: scanInvalid, reason: reason, skipped: skipped}
	}
	return scanOutcome{kind: scanNodes, proxies: nodes, skipped: skipped}
}

// classifyScannedSingle：单行分类。
func classifyScannedSingle(line string, depth int) scanOutcome {
	if strings.HasPrefix(line, "https://") {
		return scanOutcome{kind: scanSubscription, url: line}
	}
	if strings.HasPrefix(line, "http://") {
		if u, err := url.Parse(line); err == nil && u.User != nil {
			// http 带账号密码：当节点码（parseScannedNodeURI 会按 http 节点解析）
			return classifyScannedNode(line)
		}
		if err := validSubscriptionURL(line); err == nil {
			// 本地测试订阅（127.0.0.1/localhost/::1）：Windows 允许 http 本地订阅，
			// 照 validSubscriptionURL 的规矩（v2.3.2 修：原来一律拒掉，e2e 的
			// qr-sub.png 就是本地 http 订阅链接，扫码导入被误杀）
			return scanOutcome{kind: scanSubscription, url: line}
		}
		return scanOutcome{kind: scanInvalid, reason: "扫到的不是 https 订阅链接，已拒绝导入"}
	}
	// sub://：小火箭分享订阅的格式（v2.3.3）。scheme 大小写不敏感；剥掉
	// sub:// 后用宽松 base64 解开，解出的文本递归走正常分类（https 订阅就
	// 按订阅导、节点码/多行就按节点导）；解不开就把剩下的当原始 URL 再试
	// 一次（比如 sub://https://… 这种没编码的写法）；两条路都走不通才明确
	// 报错。base64 套娃照旧最多解两层（depth 计数）。
	if strings.HasPrefix(strings.ToLower(line), "sub://") {
		rest := strings.TrimSpace(line[len("sub://"):])
		if rest == "" {
			return scanOutcome{kind: scanInvalid, reason: "sub:// 订阅码是空的"}
		}
		if depth < 2 {
			if decoded, ok := decodeBase64Loose(rest); ok {
				return classifyScannedDepth(decoded, depth+1)
			}
		}
		if out := classifyScannedSingle(rest, depth); out.kind != scanInvalid {
			return out
		}
		return scanOutcome{kind: scanInvalid, reason: "sub:// 订阅码解不开：不是有效的 base64"}
	}
	if strings.Contains(line, "://") {
		return classifyScannedNode(line)
	}
	// 无协议头：整条可能被包了一层 base64，先解开再分（最多两层，照安卓）
	if depth < 2 {
		if decoded, ok := decodeBase64Loose(line); ok {
			return classifyScannedDepth(decoded, depth+1)
		}
	}
	return scanOutcome{kind: scanInvalid, reason: "这不是节点码/订阅链接"}
}

// classifyScannedNode：单条节点 URI 解析成一个节点。
func classifyScannedNode(line string) scanOutcome {
	m, err := parseScannedNodeURI(line)
	if err != nil {
		return scanOutcome{kind: scanInvalid, reason: err.Error()}
	}
	return scanOutcome{kind: scanNodes, proxies: []interface{}{m}}
}

// parseScannedNodeURI：解析一条节点 URI（复用订阅解析器 parseProxyURI），
// 补上扫码场景才有的明确报错与名字兜底。
func parseScannedNodeURI(line string) (map[string]interface{}, error) {
	lower := strings.ToLower(line)
	if strings.HasPrefix(lower, "ssr://") {
		return nil, errors.New("SSR 协议核心不支持，导不进来")
	}
	if strings.HasPrefix(lower, "https://") {
		return nil, errors.New("https 链接是订阅，不是节点码")
	}
	if strings.HasPrefix(lower, "http://") {
		u, err := url.Parse(line)
		if err != nil || u.User == nil {
			return nil, errors.New("http 链接没有账号密码，不是代理节点码")
		}
	}
	m, err := parseProxyURI(line)
	if err != nil {
		return nil, err
	}
	// 名字为空时默认“服务器:端口”（照安卓；parseURIList 兜底是“节点-%d”，
	// 扫码单条没有行号，用地址更直观）。
	if name, _ := m["name"].(string); name == "" {
		if server, _ := m["server"].(string); server != "" {
			if port, ok := m["port"].(int); ok && port > 0 {
				m["name"] = fmt.Sprintf("%s:%d", server, port)
			} else {
				m["name"] = server
			}
		}
	}
	return m, nil
}

// decodeBase64Loose：松散解一层 base64（标准/URL-safe/缺 padding 都认）。
// 长度太短或含非法字符时拒绝——避免把普通文字误当 base64 解开。
func decodeBase64Loose(s string) (string, bool) {
	t := strings.Map(func(r rune) rune {
		if r == ' ' || r == '\t' || r == '\r' || r == '\n' {
			return -1
		}
		return r
	}, s)
	if len(t) < 8 {
		return "", false
	}
	for _, c := range t {
		if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '+' || c == '/' || c == '-' || c == '_' || c == '=') {
			return "", false
		}
	}
	b, err := b64decode(t)
	if err != nil || len(b) == 0 {
		return "", false
	}
	return string(b), true
}

// applyLocalNodes：把一组节点当成当前订阅写进核心配置并切到扫码订阅。
// 镜像 applySubscription 的锁序：先写配置，再持 mu 改状态，解锁后 saveState。
// selected 为空时按 defaultSelectedNode 规则（当前选中还在列表里就留着，否则第一个）。
func (a *App) applyLocalNodes(maps []interface{}, names []string, selected string) error {
	if len(names) == 0 {
		return errors.New("扫码节点是空的")
	}
	// v2.9.0：扫码/本地节点也进节点池（订阅键 "local"）。
	a.refreshNodePool("local", maps)
	if err := a.writeCoreConfig(maps, names); err != nil {
		return err
	}
	a.mu.Lock()
	cur := a.state.SelectedNode
	if selected == "" {
		selected = cur
	}
	sel, err := defaultSelectedNode(selected, names)
	if err != nil {
		a.mu.Unlock()
		return err
	}
	a.proxies = names
	a.proxyMaps = maps
	a.state.SubscriptionURL = scannedSubURL
	a.state.Aggregated = false
	a.upsertScannedEntry(len(names))
	a.state.LastUpdatedAt = time.Now().Unix()
	a.state.SelectedNode = sel
	a.mu.Unlock()
	a.saveState()
	return nil
}

// upsertScannedEntry：把扫码订阅条目写进订阅列表（按 URL 主键去重；没有就追加）。
// 调用方须持 a.mu。
func (a *App) upsertScannedEntry(nodeCount int) {
	now := time.Now().Unix()
	for i := range a.state.Subscriptions {
		if a.state.Subscriptions[i].URL == scannedSubURL {
			a.state.Subscriptions[i].Name = scannedSubName
			a.state.Subscriptions[i].NodeCount = nodeCount
			a.state.Subscriptions[i].LastUpdatedAt = now
			return
		}
	}
	a.state.Subscriptions = append(a.state.Subscriptions, SubEntry{
		Name: scannedSubName, URL: scannedSubURL, NodeCount: nodeCount, LastUpdatedAt: now,
	})
}

// applyScannedCurrent：切回已存的扫码节点（从 scanned.yaml 载入，不联网）。
// applySubscription 遇到哨兵 URL 时走这里，所以启动恢复、自动更新、切换订阅
// 都不会把 local://scanned 当远程订阅拉取。
func (a *App) applyScannedCurrent() error {
	maps, names, err := a.loadScannedNodes()
	if err != nil {
		return err
	}
	if len(names) == 0 {
		return errors.New("扫码节点是空的")
	}
	return a.applyLocalNodes(maps, names, "")
}

// importScannedNodes：把刚扫到的节点导进扫码订阅。
// 镜像 doImportSubscription：持 refreshMu；正在跑代理时先停、导完再按原状态恢复
// （powerOnWithFallback：TUN 失败自动切回系统代理模式并返回警告）。
// 返回合并后的总数、选中的首节点名、警告（跳过的行 / TUN 回退等）。
func (a *App) importScannedNodes(fresh []interface{}, skipped []string) (count int, selected string, warn string, err error) {
	a.refreshMu.Lock()
	defer a.refreshMu.Unlock()
	// 最后一道校验：坏节点记“名字：原因”，全坏直接报错不碰现有文件。
	valid := make([]interface{}, 0, len(fresh))
	var bad []string
	for _, m := range fresh {
		pm, ok := m.(map[string]interface{})
		if !ok {
			bad = append(bad, "节点格式错误")
			continue
		}
		nt, _ := pm["type"].(string)
		if err := validateProxyFields(nt, pm); err != nil {
			bad = append(bad, proxyName(m)+": "+err.Error())
			continue
		}
		valid = append(valid, m)
	}
	if len(valid) == 0 {
		return 0, "", "", fmt.Errorf("节点码解析失败：%s", strings.Join(bad, "；"))
	}
	existing, _, err := a.loadScannedNodes()
	if err != nil {
		return 0, "", "", err
	}
	merged, names := mergeScannedNodes(existing, valid)
	// 选中的是刚扫的第一个节点（照安卓），之后按名取它在合并后列表里的位置。
	firstName := proxyName(valid[0])
	if err := a.saveScannedNodes(merged); err != nil {
		return 0, "", "", err
	}
	wasRunning := a.running
	if wasRunning {
		a.powerOff()
	}
	if err := a.applyLocalNodes(merged, names, firstName); err != nil {
		if wasRunning {
			a.powerOnWithFallback()
		}
		return 0, "", "", err
	}
	if wasRunning {
		if w, err := a.powerOnWithFallback(); err != nil {
			return len(names), firstName, w, err
		} else if w != "" {
			warn = w
		}
	}
	if len(bad) > 0 {
		skipped = append(skipped, bad...)
	}
	if len(skipped) > 0 {
		if warn != "" {
			warn += "\n"
		}
		warn += "已跳过 " + strings.Join(skipped, "；")
	}
	return len(names), firstName, warn, nil
}
