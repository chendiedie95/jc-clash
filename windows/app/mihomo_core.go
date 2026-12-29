// mihomo_core.go：mihomo 适配器（2b 步骤 ②，只搬运、不改行为）。
//
// MihomoCore 实现 coreapi.Core（DESIGN.md §4.2 的 Windows 映射）：
// powerOn / powerOff / ctlSelect / ctlDelayReq / trafficLoop / connLoop 的
// 核心部分搬到这里；系统代理、MITM、托盘留在外层（powerOn/powerOff 里）。
//
// 锁规矩（照搬原有调用点的锁状态，别改）：
//   - Start/Stop 由 powerOn/powerOff 在持 a.mu 时调，内部不拿 a.mu；
//   - SelectNode/SetMode/TestDelay/NodeEndpoint 不拿 a.mu（与原 ctl* 一致）；
//   - Traffic/Connections/State 内部拿 a.mu读快照，调用方不得在持 a.mu 时调它们；
//   - trafficLoop/connLoop 是进程级常驻 goroutine（G-8）：500ms 轮询 running
//     标志、WS 立即重拨、connLoop 拨失败睡 2 秒；connLoop 内含节点流量累计
//     副作用，原样保留，不抄安卓的轮询模式。
//
// 端口（G-11）：适配器只读 a.ctlPort——main.go:441 freePort(9090) 漂移后的
// 实际值；代码里任何地方都不写死 9090。
//
// 与 DESIGN.md §3.3 有两处有意的出入（行为不变优先）：
//   - TestDelay 不查 a.running：控制器拨失败时仍报“控制器连不上”
//     （v2.3.3 的原因文案，delay_test.go TestDelayConnect 断言了它），
//     而不是 ErrNotRunning；
//   - Traffic/Connections 停机时也返回缓存快照（停机后计数器已清零，
//     与原来 traffic.watch/apiConnections 的行为一致），不返回 ErrNotRunning。
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/gorilla/websocket"

	"miniclash/coreapi"
)

// MihomoCore：mihomo 子进程形态的 Core 实现。
type MihomoCore struct {
	app *App
}

// core 返回 App 绑定的 MihomoCore（懒创建；App 只经指针使用，sync.Once 安全）。
// 测试里直接 &App{...} 构造的实例也能用，不用先调构造器。
func (a *App) core() *MihomoCore {
	a.coreOnce.Do(func() { a.coreInst = &MihomoCore{app: a} })
	return a.coreInst
}

var _ coreapi.Core = (*MihomoCore)(nil)

// mihomoProtocols：Capabilities 自述的协议表，与订阅解析支持的类型一致
// （DESIGN.md §2.1 安卓 SUPPORTED_TYPES 同一份集合）。
var mihomoProtocols = []string{"vless", "vmess", "trojan", "ss", "hysteria2", "tuic", "socks5", "http", "trusttunnel", "anytls"}

func (m *MihomoCore) Name() string    { return "mihomo" }
func (m *MihomoCore) Version() string { return currentCoreVersion }

// Capabilities：Windows mihomo 的能力自述（DESIGN.md §4.2）。
// HotSetMode=true（PATCH /configs 真热改）；Logs=true（core.log 文件可读）。
func (m *MihomoCore) Capabilities() coreapi.Capabilities {
	return coreapi.Capabilities{
		OutboundOnly:   false,
		Protocols:      append([]string{}, mihomoProtocols...),
		SeamlessSwitch: true,
		DelayViaCore:   true,
		Traffic:        true,
		Connections:    true,
		Logs:           true,
		HotSetMode:     true,
	}
}

// Verify：启动前验真（原 App.verifyCore：SHA256 比对官方哈希，失败再看 pinned hash）。
func (m *MihomoCore) Verify(ctx context.Context) error {
	return m.app.verifyCore()
}

// State：a.running 的只读映射（内部拿 a.mu；调用方不得在持 a.mu 时调）。
func (m *MihomoCore) State() coreapi.State {
	a := m.app
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.running {
		return coreapi.StateRunning
	}
	return coreapi.StateIdle
}

// Start：启动核心（原 powerOn 的核心部分；系统代理与 MITM 不在这里）。
// 调用方（powerOn）持 a.mu，内部不拿锁。cfg 只用 HomeDir（默认 coreWorkDir）；
// 配置文件本身由 App 侧 writeCoreConfig 在 Start 之前写好，Nodes 在这里不用，
// 只原样带进 cfg 供以后（JcCore 组合适配器）用。
// 已在跑返回 ErrAlreadyRunning；配置/启动失败返回可读错误。
func (m *MihomoCore) Start(ctx context.Context, cfg coreapi.CoreConfig) error {
	a := m.app
	if a.running {
		return coreapi.ErrAlreadyRunning
	}
	workDir := cfg.HomeDir
	if workDir == "" {
		workDir = a.coreWorkDir()
	}
	// 核心文件缺了就先解出来（比如被用户删了），再验真
	if err := extractCore(); err != nil {
		a.lastErr = "解压核心失败: " + err.Error()
		logger.Println(a.lastErr)
		return err
	}
	// 先验真：核心对不上官方哈希就不启动
	if err := a.verifyCore(); err != nil {
		a.lastErr = err.Error()
		logger.Println(a.lastErr)
		return err
	}
	cmd := exec.Command(a.corePath(), "-d", workDir)
	// v2.3.1（A6 省内存）：给核心堆内存设个软上限（只触发更频繁的 GC，不会 OOM），
	// 防止核心常驻内存无限涨；界面进程不受影响。
	// v2.3.5：96MiB → 64MiB（核心实测常驻约 60MB，留一点余量再压）。
	cmd.Env = append(os.Environ(), "GOMEMLIMIT=64MiB")
	logPath := filepath.Join(workDir, "core.log")
	if lf, err := os.OpenFile(logPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600); err == nil {
		cmd.Stdout = lf
		cmd.Stderr = lf
		a.coreLog = lf
	}
	// 记下核心日志当前大小，TUN 检查只看本次启动后新写的内容
	var logStartSize int64
	if fi, err := os.Stat(logPath); err == nil {
		logStartSize = fi.Size()
	}
	// 旧核心的端口可能还没释放干净，等一下再起新核心，避免 bind 冲突
	// （否则新核心 bind 失败却不退出，会静默跑成“聋子核心”）
	if !a.waitPortsFree(2 * time.Second) {
		return fmt.Errorf("核心启动失败：端口（%d/%d）仍被占用，可能是旧核心未完全退出，请稍后重试", a.mixPort, a.ctlPort)
	}
	if err := cmd.Start(); err != nil {
		return fmt.Errorf("核心启动失败: %v", err)
	}
	a.coreCmd = cmd
	// v2.3.4（SIGTERM 修残留核心）：记下核心进程 pid；App 被杀时下次启动
	// 靠这个文件认出残留核心并杀掉，端口就不会漂到 7891。
	_ = os.WriteFile(a.corePidPath(), []byte(strconv.Itoa(cmd.Process.Pid)), 0600)
	// 等控制器就绪；新核心 bind 失败时日志里会有 listen error，
	// 就绪检查可能连上还没退出的旧核心而误判，所以每轮都查一下日志
	ready := false
	for i := 0; i < 50; i++ {
		time.Sleep(200 * time.Millisecond)
		if a.coreLogHasListenError(logPath, logStartSize) {
			_ = cmd.Process.Kill()
			_ = cmd.Wait()
			a.coreCmd = nil
			return fmt.Errorf("核心启动失败：端口（%d/%d）被占用，旧核心可能未完全退出，请稍后重试", a.mixPort, a.ctlPort)
		}
		if a.ctlOK() {
			ready = true
			break
		}
	}
	if !ready {
		_ = cmd.Process.Kill()
		a.coreCmd = nil
		return fmt.Errorf("核心启动超时（控制器无响应）")
	}
	// TUN 开着时确认虚拟网卡真建起来了：mihomo 建不出网卡也不会退出，
	// 只在日志里记一行 error，必须自己查，否则会静默跑在“假 TUN”状态
	if a.state.TunEnabled {
		if err := a.checkTunUp(logPath, logStartSize); err != nil {
			_ = cmd.Process.Kill()
			_ = cmd.Wait()
			a.coreCmd = nil
			return err
		}
	}
	// 应用保存的模式
	if a.state.Mode != "" {
		_ = m.SetMode(ctx, coreapi.Mode(a.state.Mode))
	}
	// 恢复上次选中的节点
	if a.state.SelectedNode != "" {
		_ = m.SelectNode(ctx, a.state.SelectedNode)
	}
	return nil
}

// Stop：停止核心（原 powerOff 的核心部分；MITM、pid 文件删除、系统代理恢复
// 不在这里，在外层 powerOff）。已停返回 nil（幂等）。
func (m *MihomoCore) Stop(ctx context.Context) error {
	a := m.app
	if a.coreCmd != nil && a.coreCmd.Process != nil {
		// 先发 SIGTERM 让核心优雅退出（清理 TUN 路由等），2 秒后还没退再强杀；
		// Windows 不支持 SIGTERM，直接强杀
		if runtime.GOOS != "windows" {
			_ = a.coreCmd.Process.Signal(syscall.SIGTERM)
			done := make(chan error, 1)
			go func() { done <- a.coreCmd.Wait() }()
			select {
			case <-done:
			case <-time.After(2 * time.Second):
				_ = a.coreCmd.Process.Kill()
				_ = a.coreCmd.Wait()
			}
		} else {
			_ = a.coreCmd.Process.Kill()
			_ = a.coreCmd.Wait()
		}
		a.coreCmd = nil
	}
	if a.coreLog != nil {
		_ = a.coreLog.Close()
		a.coreLog = nil
	}
	a.running = false
	a.trafficUp, a.trafficDn, a.speedUp, a.speedDn = 0, 0, 0, 0
	a.trafficBaseUp, a.trafficBaseDn = 0, 0
	return nil
}

// ApplyConfig：加载/应用配置（原 writeCoreConfig + validateCoreConfig）。
// RawYAML 非空时先写临时文件、mihomo -t 校验通过再替换（写坏不把在跑的
// 核心弄停）；为空时按现有逻辑重生成整份配置（含校验不过退保底规则）。
// 不替调用方决定重启时机（在跑时调用方按老规矩重启生效）。
func (m *MihomoCore) ApplyConfig(ctx context.Context, cfg coreapi.CoreConfig) error {
	a := m.app
	if cfg.RawYAML != "" {
		if err := m.validateYAMLBytes([]byte(cfg.RawYAML)); err != nil {
			return err
		}
		return os.WriteFile(filepath.Join(a.coreWorkDir(), "config.yaml"), []byte(cfg.RawYAML), 0600)
	}
	return a.writeCoreConfig(a.proxyMaps, a.proxies)
}

// Validate：只校验配置，不写、不重启。RawYAML 非空时校验这份文本，
// 为空时校验磁盘上现有的 config.yaml（原 validateCoreConfig）。
func (m *MihomoCore) Validate(ctx context.Context, cfg coreapi.CoreConfig) error {
	a := m.app
	if cfg.RawYAML != "" {
		return m.validateYAMLBytes([]byte(cfg.RawYAML))
	}
	return a.validateCoreConfig()
}

// validateYAMLBytes：把 YAML 写进工作目录的临时文件，用 mihomo -t 校验，
// 校验完删掉临时文件（不碰在用的 config.yaml）。
func (m *MihomoCore) validateYAMLBytes(data []byte) error {
	a := m.app
	tmpPath := filepath.Join(a.coreWorkDir(), "config.validate.tmp.yaml")
	if err := os.WriteFile(tmpPath, data, 0600); err != nil {
		return err
	}
	defer os.Remove(tmpPath)
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, a.corePath(), "-t", "-d", a.coreWorkDir(), "-f", tmpPath)
	out, err := cmd.CombinedOutput()
	if err != nil {
		lines := strings.Split(strings.TrimSpace(string(out)), "\n")
		if len(lines) > 5 {
			lines = lines[len(lines)-5:]
		}
		return fmt.Errorf("%v: %s", err, strings.Join(lines, " | "))
	}
	return nil
}

// SelectNode：不断流切换节点（原 ctlSelect）。手动组和全局组保持同步
// （全局模式下走 GLOBAL 组）；任一失败返回错误，调用方回落重启。
func (m *MihomoCore) SelectNode(ctx context.Context, name string) error {
	a := m.app
	payload, _ := json.Marshal(map[string]string{"name": name})
	if _, err := a.ctlReq("PUT", "/proxies/"+url.PathEscape(groupName), payload); err != nil {
		return err
	}
	_, err := a.ctlReq("PUT", "/proxies/"+url.PathEscape(globalGroupName), payload)
	return err
}

// SetMode：切换分流模式（原 ctlSetMode）。PATCH /configs，真热改。
func (m *MihomoCore) SetMode(ctx context.Context, mode coreapi.Mode) error {
	a := m.app
	payload, _ := json.Marshal(map[string]string{"mode": string(mode)})
	_, err := a.ctlReq("PATCH", "/configs", payload)
	return err
}

// Proxies：读控制器当前节点组（原 ctlProxies 的本体，不在 Core 接口里；
// apiProxies/apiStatus 经 App.ctlProxies 调这里）。
func (m *MihomoCore) Proxies(ctx context.Context) (all []string, now string, err error) {
	a := m.app
	out, err := a.ctlReq("GET", "/proxies", nil)
	if err != nil {
		return nil, "", err
	}
	var resp struct {
		Proxies map[string]struct {
			All  []string `json:"all"`
			Now  string   `json:"now"`
			Type string   `json:"type"`
		} `json:"proxies"`
	}
	if err := json.Unmarshal(out, &resp); err != nil {
		return nil, "", err
	}
	g, ok := resp.Proxies[groupName]
	if !ok {
		return nil, "", fmt.Errorf("控制器里没有节点组")
	}
	return g.All, g.Now, nil
}

// delayReq：调核心控制器 /delay 测单个节点（原 ctlDelayReq）。
// timeout 是核心侧判超时的毫秒（现状 8 秒）；客户端超时比它长 4 秒，
// 不然没等核心判超时就先断了。失败返回原始错误，由 TestDelay 分类。
func (m *MihomoCore) delayReq(name, testURL string, timeout time.Duration) (int, error) {
	a := m.app
	u := "/proxies/" + url.PathEscape(name) + "/delay?url=" + url.QueryEscape(testURL) + "&timeout=" + strconv.Itoa(int(timeout.Milliseconds()))
	req, err := http.NewRequest(http.MethodGet, a.ctlURL(u), nil)
	if err != nil {
		return -1, err
	}
	req.Header.Set("Authorization", "Bearer "+a.secret)
	client := &http.Client{Timeout: timeout + 4*time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return -1, err
	}
	defer resp.Body.Close()
	out, _ := io.ReadAll(resp.Body)
	if resp.StatusCode >= 300 {
		return -1, fmt.Errorf("控制器返回 %d: %s", resp.StatusCode, strings.TrimSpace(string(out)))
	}
	var d struct {
		Delay int `json:"delay"`
	}
	if err := json.Unmarshal(out, &d); err != nil || d.Delay <= 0 {
		return -1, fmt.Errorf("控制器返回的延迟无效")
	}
	return d.Delay, nil
}

// TestDelay：经核心测速（CONNECT 语义，原 delayConnect 的控制器调用部分 +
// 原因分类；408 的“直连测速地址也不通”后缀仍由 App 侧 delayConnect 用
// delayBatch 判定，这里不碰 batch）。
// 原因分类（与 delay.go 文件头注释一致）：拨号失败/超时 →“控制器连不上”；
// 408 →“节点拉测速地址超时”；延迟无效 →“超时”；其他非 408 状态 →“控制器异常”。
// 失败时返回 DelayResult（Ms=-1、Reason 写清）与原始错误；成功时 Ms 为毫秒数。
func (m *MihomoCore) TestDelay(ctx context.Context, nodeName string, testURL string, timeout time.Duration) (coreapi.DelayResult, error) {
	fail := func(reason string, err error) (coreapi.DelayResult, error) {
		return coreapi.DelayResult{Ms: -1, Method: coreapi.DelayMethodConnect, Reason: reason}, err
	}
	ms, err := m.delayReq(nodeName, testURL, timeout)
	if err == nil {
		return coreapi.DelayResult{Ms: ms, Method: coreapi.DelayMethodConnect}, nil
	}
	// 控制器本身连不上（拨号失败/连不上 127.0.0.1:控制器端口）
	var opErr *net.OpError
	if errors.As(err, &opErr) && opErr.Op == "dial" {
		return fail("控制器连不上", err)
	}
	var urlErr *url.Error
	if errors.As(err, &urlErr) && urlErr.Timeout() {
		return fail("控制器连不上", err)
	}
	// 核心判了超时（408）：节点拉测速地址超时
	if strings.Contains(err.Error(), "控制器返回 408") {
		return fail("节点拉测速地址超时", err)
	}
	// 延迟无效：核心回了无法解析的结果，按超时算
	if strings.Contains(err.Error(), "延迟无效") {
		return fail("超时", err)
	}
	if strings.Contains(err.Error(), "控制器返回 ") {
		return fail("控制器异常", err)
	}
	return fail("超时", err)
}

// strMapOf：把嵌套 map（yaml.v3 解析出的 map[string]interface{}，
// 少数路径是 map[interface{}]interface{}）统一成 map[string]interface{}。
func strMapOf(v interface{}) map[string]interface{} {
	switch t := v.(type) {
	case map[string]interface{}:
		return t
	case map[interface{}]interface{}:
		out := make(map[string]interface{}, len(t))
		for k, val := range t {
			if s, ok := k.(string); ok {
				out[s] = val
			}
		}
		return out
	}
	return nil
}

// nodeFromMap：把 proxyMaps 里的一条节点 map 转成 coreapi.Node（DESIGN.md §5.4）。
// 转换规则：type/name/server/port/uuid/tls/servername/fingerprint/alpn/flow/
// network 按键直取；reality-opts 是嵌套 map：public-key → RealityPublicKey，
// short-id → RealityShortID；Hy2 / TT 的 SNI 在 map 里叫 "sni"，
// servername 为空时认 sni；username / cipher / alterId / congestion-controller /
// udp-relay-mode / zero-rtt / skip-cert-verify / obfs / obfs-password /
// ports / hop-interval / up / down / client-random-auth-key 按键直取（hop-interval 认 "60s" 或秒数；
// up / down 是 Hy2 带宽，认 "100 Mbps" / "10 MB/s" / 字节数，见 parseBandwidth；
// client-random-auth-key 是 TT 的 client_random 派生 key（hex，snake_case 键也认）。
// 缺字段不补默认值、不猜测，缺了就是缺了，校验时报出来。
// Raw 透传整条 map（敏感字段落盘/分享前必须脱敏）。
func nodeFromMap(m map[string]interface{}) coreapi.Node {
	n := coreapi.Node{
		Type:                strField(m, "type"),
		Name:                strField(m, "name"),
		Server:              strField(m, "server"),
		UUID:                strField(m, "uuid"),
		Password:            strField(m, "password"),
		TLS:                 false,
		ServerName:          strField(m, "servername", "sni"),
		Fingerprint:         strField(m, "fingerprint"),
		Flow:                strField(m, "flow"),
		Network:             strField(m, "network"),
		Username:            strField(m, "username"),
		ClientRandomAuthKey: strField(m, "client-random-auth-key", "client_random_auth_key"),
		Cipher:              strField(m, "cipher"),
		AlterID:             intField(m, "alterId"),
		CongestionControl:   strField(m, "congestion-controller"),
		UDPRelayMode:        strField(m, "udp-relay-mode"),
		ObfsType:            strField(m, "obfs"),
		ObfsPassword:        strField(m, "obfs-password"),
		HopPorts:            strField(m, "ports"),
		UpBandwidthBps:      parseBandwidth(m["up"]),
		DownBandwidthBps:    parseBandwidth(m["down"]),
		Raw:                 m,
	}
	if p, ok := proxyPortOf(m["port"]); ok {
		n.Port = p
	}
	if tls, ok := m["tls"].(bool); ok {
		n.TLS = tls
	}
	if skip, ok := m["skip-cert-verify"].(bool); ok {
		n.SkipCertVerify = skip
	}
	if zr, ok := m["zero-rtt"].(bool); ok {
		n.ZeroRTT = zr
	}
	n.HopIntervalSeconds = parseHopInterval(m["hop-interval"])
	if alpn, ok := m["alpn"].([]interface{}); ok {
		for _, v := range alpn {
			if s, ok := v.(string); ok {
				n.ALPN = append(n.ALPN, s)
			}
		}
	} else if alpn, ok := m["alpn"].([]string); ok {
		n.ALPN = append(n.ALPN, alpn...)
	} else if s, ok := m["alpn"].(string); ok && s != "" {
		n.ALPN = append(n.ALPN, s)
	}
	if ro := strMapOf(m["reality-opts"]); ro != nil {
		n.RealityPublicKey = strField(ro, "public-key")
		n.RealityShortID = strField(ro, "short-id")
	}
	return n
}

// parseHopInterval：hop-interval 解析——数字是秒数，字符串认 "60s" / "60"，
// 解析失败返回 0（Hy2 默认 60 秒）。
func parseHopInterval(v interface{}) int {
	switch t := v.(type) {
	case int:
		return t
	case int64:
		return int(t)
	case float64:
		return int(t)
	case string:
		s := strings.TrimSpace(t)
		s = strings.TrimSuffix(s, "s")
		s = strings.TrimSuffix(s, "S")
		if n, err := strconv.Atoi(s); err == nil {
			return n
		}
	}
	return 0
}

// parseBandwidth：Hy2 up / down 带宽解析，返回字节/秒。
// 数字直取（就是字节/秒）；字符串认 "100 Mbps" / "10 MB/s" /
// "1.5 Gbps" / "1024"（裸数字 = 字节/秒）；解析失败返回 0（缺字段）。
// 单位约定（与 Clash 订阅写法一致）：带 bps 后缀的按比特算（除以 8），
// 不带 bps 的按字节算；K/M/G/T 按 1000 进，Ki/Mi/Gi/Ti 按 1024 进。
// 单位不区分大小写，所以 "MBps" 这种写法与 "Mbps" 无法区分、一律按
// 比特算——要写字节就用 "MB/s" 或 "MB"。负数原样返回，
// 由 hysteria2.ValidateNode 拒掉（不在这里静默成 0）。
func parseBandwidth(v interface{}) int64 {
	switch t := v.(type) {
	case int:
		return int64(t)
	case int64:
		return t
	case float64:
		return int64(t)
	case string:
		return parseBandwidthString(strings.TrimSpace(t))
	}
	return 0
}

func parseBandwidthString(s string) int64 {
	if s == "" {
		return 0
	}
	i := 0
	for i < len(s) && ((s[i] >= '0' && s[i] <= '9') || s[i] == '.' || s[i] == '-' || s[i] == '+') {
		i++
	}
	if i == 0 {
		return 0
	}
	num, err := strconv.ParseFloat(s[:i], 64)
	if err != nil {
		return 0
	}
	unit := strings.ToLower(strings.TrimSpace(s[i:]))
	unit = strings.TrimSuffix(unit, "/s")
	mult := 1.0
	isBits := false
	switch unit {
	case "", "b":
		// 字节，不缩放。
	case "kb":
		mult = 1e3
	case "mb":
		mult = 1e6
	case "gb":
		mult = 1e9
	case "tb":
		mult = 1e12
	case "kib":
		mult = 1024
	case "mib":
		mult = 1024 * 1024
	case "gib":
		mult = 1024 * 1024 * 1024
	case "tib":
		mult = 1024 * 1024 * 1024 * 1024
	case "bps", "bit", "bits":
		isBits = true
	case "kbps", "kbit", "kbits":
		mult, isBits = 1e3, true
	case "mbps", "mbit", "mbits":
		mult, isBits = 1e6, true
	case "gbps", "gbit", "gbits":
		mult, isBits = 1e9, true
	case "tbps", "tbit", "tbits":
		mult, isBits = 1e12, true
	default:
		return 0
	}
	v := num * mult
	if isBits {
		v /= 8
	}
	if v >= 9.22e18 {
		return int64(^uint64(0) >> 1)
	}
	return int64(v)
}

// nodesFromProxyMaps：整份 proxyMaps 转结构化节点表（Start 的 cfg 用）。
func nodesFromProxyMaps(maps []interface{}) []coreapi.Node {
	nodes := make([]coreapi.Node, 0, len(maps))
	for _, p := range maps {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		nodes = append(nodes, nodeFromMap(m))
	}
	return nodes
}

// NodeEndpoint：取某节点的出站地址（server + port + 协议类型），
// 供 App 侧 TCP / ICMP 测速直连用。节点不存在返回错误。
func (m *MihomoCore) NodeEndpoint(ctx context.Context, nodeName string) (server string, port int, proto string, err error) {
	a := m.app
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, p := range a.proxyMaps {
		mm, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		if n, _ := mm["name"].(string); n == nodeName {
			addr, ok := proxyAddrOf(mm)
			if !ok {
				return "", 0, "", fmt.Errorf("节点 %q 没有可用的服务器地址", nodeName)
			}
			host, portStr, _ := net.SplitHostPort(addr)
			pt, _ := strconv.Atoi(portStr)
			return host, pt, strField(mm, "type"), nil
		}
	}
	return "", 0, "", fmt.Errorf("找不到节点 %q", nodeName)
}

// Traffic：流量快照（累计值 + 速率，见 coreapi.TrafficSnapshot）。
// 读 trafficLoop 缓存的累计值；速率由两次采样差值算（trafficLoop 里算好）。
// 内部拿 a.mu；调用方不得在持 a.mu 时调。
func (m *MihomoCore) Traffic(ctx context.Context) (coreapi.TrafficSnapshot, error) {
	a := m.app
	a.mu.Lock()
	defer a.mu.Unlock()
	return coreapi.TrafficSnapshot{
		UpTotal:   a.trafficUp,
		DownTotal: a.trafficDn,
		UpSpeed:   a.speedUp,
		DownSpeed: a.speedDn,
		At:        a.trafficAt,
	}, nil
}

// Connections：当前活动连接快照（connLoop 缓存的 a.connList 转换而来）。
// 内部拿 a.mu；调用方不得在持 a.mu 时调。
// 注意：coreapi.Connection 没有 network/duration 字段——Chains 是
// connEntry 里 " → " 拼起的字符串拆回来的（节点名里含 " → " 的极端情况
// 会拆错，归属逻辑不受影响，见 connLoop 里 nodeOfChains 用的是拆之前的
// 原始 chains）；StartedAt 由 duration 反推，当天误差 ±1 秒。
func (m *MihomoCore) Connections(ctx context.Context) ([]coreapi.Connection, error) {
	a := m.app
	a.mu.Lock()
	defer a.mu.Unlock()
	now := time.Now()
	out := make([]coreapi.Connection, 0, len(a.connList))
	for _, e := range a.connList {
		var chains []string
		if e.Chains != "" {
			chains = strings.Split(e.Chains, " → ")
		}
		out = append(out, coreapi.Connection{
			ID:        e.ID,
			Host:      e.Host,
			Rule:      e.Rule,
			Chains:    chains,
			Upload:    e.Upload,
			Download:  e.Download,
			UpSpeed:   e.UpSpeed,
			DownSpeed: e.DownSpeed,
			StartedAt: now.Add(-time.Duration(e.Duration) * time.Second),
		})
	}
	return out, nil
}

var (
	coreLogLevelRe = regexp.MustCompile(`level=([a-zA-Z]+)`)
	coreLogTimeRe  = regexp.MustCompile(`time="([^"]+)"`)
)

// Logs：最近的日志行（最多 n 条，n <= 0 时默认 200），读 <workDir>/core.log 尾行。
// 级别过滤按行首的 mihomo 日志级别解析（level=warning 这种）；level="" 不过滤。
func (m *MihomoCore) Logs(ctx context.Context, n int, level string) ([]coreapi.LogEvent, error) {
	a := m.app
	if n <= 0 {
		n = 200
	}
	logPath := filepath.Join(a.coreWorkDir(), "core.log")
	f, err := os.Open(logPath)
	if err != nil {
		return nil, coreapi.ErrNotSupported
	}
	defer f.Close()
	// 只读最后 1MB，避免 core.log 轮转前过大时全读
	const maxTail = 1 << 20
	var data []byte
	if fi, err := f.Stat(); err == nil && fi.Size() > maxTail {
		if _, err := f.Seek(fi.Size()-maxTail, io.SeekStart); err == nil {
			data, _ = io.ReadAll(f)
		}
	} else {
		data, _ = io.ReadAll(f)
	}
	lines := strings.Split(string(data), "\n")
	if len(lines) > n {
		lines = lines[len(lines)-n:]
	}
	level = strings.ToLower(strings.TrimSpace(level))
	out := make([]coreapi.LogEvent, 0, len(lines))
	for _, ln := range lines {
		ln = strings.TrimRight(ln, "\r")
		if strings.TrimSpace(ln) == "" {
			continue
		}
		lv := ""
		if mm := coreLogLevelRe.FindStringSubmatch(ln); mm != nil {
			lv = strings.ToLower(mm[1])
		}
		if level != "" && lv != level {
			continue
		}
		at := time.Time{}
		if mm := coreLogTimeRe.FindStringSubmatch(ln); mm != nil {
			if t, err := time.Parse(time.RFC3339, mm[1]); err == nil {
				at = t
			}
		}
		out = append(out, coreapi.LogEvent{At: at, Level: lv, Message: ln})
	}
	return out, nil
}

// trafficLoop 订阅核心的流量推送，缓存最新值
// （原 main.go 的 App.trafficLoop，原样搬运：500ms 轮询 running 标志，
// WS 断了立即重拨；速率由 upTotal/downTotal 两次采样差值算）。
func (m *MihomoCore) trafficLoop() {
	a := m.app
	for {
		time.Sleep(500 * time.Millisecond)
		a.mu.Lock()
		running := a.running
		a.mu.Unlock()
		if !running {
			continue
		}
		u := fmt.Sprintf("ws://127.0.0.1:%d/traffic", a.ctlPort)
		header := http.Header{"Authorization": []string{"Bearer " + a.secret}}
		conn, _, err := websocket.DefaultDialer.Dial(u, header)
		if err != nil {
			logger.Printf("流量推送连接失败: %v", err)
			continue
		}
		for {
			_, msg, err := conn.ReadMessage()
			if err != nil {
				break
			}
			var t struct {
				Up        int64 `json:"up"`
				Down      int64 `json:"down"`
				UpTotal   int64 `json:"upTotal"`
				DownTotal int64 `json:"downTotal"`
			}
			if err := json.Unmarshal(msg, &t); err != nil {
				continue
			}
			a.mu.Lock()
			now := time.Now()
			if !a.trafficAt.IsZero() && a.trafficUp > 0 {
				dt := now.Sub(a.trafficAt).Seconds()
				if dt > 0 {
					a.speedUp = int64(float64(t.UpTotal-a.trafficUp) / dt)
					a.speedDn = int64(float64(t.DownTotal-a.trafficDn) / dt)
					if a.speedUp < 0 {
						a.speedUp = 0
					}
					if a.speedDn < 0 {
						a.speedDn = 0
					}
				}
			}
			a.trafficUp, a.trafficDn, a.trafficAt = t.UpTotal, t.DownTotal, now
			a.addTrafficDelta(t.UpTotal, t.DownTotal)
			a.mu.Unlock()
		}
		conn.Close()
	}
}

// connLoop 订阅核心的 /connections 推送，只存本机内存，代理关了就清空
// （原 features.go 的 App.connLoop，原样搬运：500ms 轮询 running 标志，
// WS 拨失败睡 2 秒再试；收到快照后按连接 id 累计增量归到节点流量与域名
// 流量里的副作用保留在循环内，别丢）。
func (m *MihomoCore) connLoop() {
	a := m.app
	for {
		time.Sleep(500 * time.Millisecond)
		a.mu.Lock()
		running := a.running
		a.mu.Unlock()
		if !running {
			a.mu.Lock()
			a.connList = nil
			a.mu.Unlock()
			continue
		}
		u := fmt.Sprintf("ws://127.0.0.1:%d/connections", a.ctlPort)
		header := http.Header{"Authorization": []string{"Bearer " + a.secret}}
		conn, _, err := websocket.DefaultDialer.Dial(u, header)
		if err != nil {
			time.Sleep(2 * time.Second)
			continue
		}
		for {
			_, msg, err := conn.ReadMessage()
			if err != nil {
				break
			}
			var payload struct {
				Connections []struct {
					ID       string `json:"id"`
					Metadata struct {
						Host            string `json:"host"`
						DestinationIP   string `json:"destinationIP"`
						DestinationPort string `json:"destinationPort"`
						Network         string `json:"network"`
						Type            string `json:"type"`
					} `json:"metadata"`
					Rule          string   `json:"rule"`
					RulePayload   string   `json:"rulePayload"`
					Chains        []string `json:"chains"`
					Upload        int64    `json:"upload"`
					Download      int64    `json:"download"`
					UploadSpeed   int64    `json:"uploadSpeed"`
					DownloadSpeed int64    `json:"downloadSpeed"`
					Start         string   `json:"start"`
				} `json:"connections"`
			}
			if err := json.Unmarshal(msg, &payload); err != nil {
				continue
			}
			now := time.Now()
			// 按节点记流量（A3）：先取当前节点名集合（chains 里最后一个已知节点名才算）
			a.mu.Lock()
			known := map[string]bool{}
			for _, n := range a.proxies {
				known[n] = true
			}
			a.mu.Unlock()
			list := make([]connEntry, 0, len(payload.Connections))
			snaps := make([]nodeConnSnap, 0, len(payload.Connections))
			domainSnaps := make([]domainConnSnap, 0, len(payload.Connections))
			for _, c := range payload.Connections {
				host := c.Metadata.Host
				if host == "" {
					host = c.Metadata.DestinationIP + ":" + c.Metadata.DestinationPort
				}
				dur := int64(0)
				if t, err := time.Parse(time.RFC3339, c.Start); err == nil {
					dur = int64(now.Sub(t).Seconds())
					if dur < 0 {
						dur = 0
					}
				}
				list = append(list, connEntry{
					ID: c.ID, Host: host, Rule: c.Rule,
					Chains: strings.Join(c.Chains, " → "),
					Upload: c.Upload, Download: c.Download,
					UpSpeed: c.UploadSpeed, DownSpeed: c.DownloadSpeed,
					Duration: dur, Network: c.Metadata.Network,
				})
				if node := nodeOfChains(c.Chains, known); node != "" {
					snaps = append(snaps, nodeConnSnap{ID: c.ID, Node: node, Up: c.Upload, Down: c.Download})
				}
				// v2.3.4（F10）：按目标域名记流量（域名排行近似版）
				if dom := domainOfHost(host); dom != "" {
					domainSnaps = append(domainSnaps, domainConnSnap{ID: c.ID, Domain: dom, Up: c.Upload, Down: c.Download})
				}
			}
			a.mu.Lock()
			a.connList = list
			a.connAt = now
			a.accumulateNodeTrafficLocked(snaps)
			a.accumulateDomainTrafficLocked(domainSnaps)
			a.mu.Unlock()
		}
		conn.Close()
	}
}
