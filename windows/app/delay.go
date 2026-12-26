// delay.go：测速（v2.3.3，参考小火箭的多方法测速）。
//
// 背景：之前测速只有一种——走核心控制器 /delay 拉测速地址，单次超时 5 秒，
// 失败只记 -1。用户真机上代理明明在跑流量，点“测速”却三个节点全显示“不通”，
// 根本看不出是控制器连不上、节点拉地址超时，还是测速地址本身不通。
//
// 现在四种方法（设置里选，默认自动）：
//   - TCP：直连节点服务器 IP:端口测 TCP 握手耗时，不走代理，开关没开也能测；
//   - ICMP：调系统 ping 测节点服务器，不走代理；ping 不可用、没权限、超时
//     一律明确报“ICMP 不可用/不通”，绝不编数字、绝不悄悄回落成 TCP；
//   - CONNECT：走核心控制器 /delay 拉测速地址，全程经代理（就是以前的
//     HTTP，只是改叫 CONNECT；旧设置里的 "http" 照认）；
//   - 自动：TCP 优先（v2.3.3：TCP 就是“自己到节点的延迟”，不依赖核心、
//     更快；通了直接用 TCP 的数），TCP 不通再 CONNECT 补一次，两种都失败
//     才显示“不通”。Hy2/TUIC 走 UDP，TCP 握手不适用，跳过 TCP 直接 CONNECT。
//     ICMP 不进自动——经常不可用，放自动里反而添乱，只手动选。
//
// 测速地址也能换（设置里预设 + 手动输入，默认 gstatic generate_204），
// 是 CONNECT 用的。
//
// 失败原因会区分几类写清楚：
//   - “控制器连不上”：连 127.0.0.1:控制器端口都失败（核心没起来/控制器挂了）；
//   - “节点拉测速地址超时”：控制器能连，但节点拉测速地址超时（节点慢/节点到地址不通）；
//     直连测速地址也打不开时只在后面补一句，不直接怪地址——国内直连 gstatic
//     本来就常被屏蔽（v2.3.2 修 408 误诊）；
//   - “超时”：控制器回了无法解析的结果等其他情况；
//   - “控制器异常”：控制器回了非 408 的错误状态码。
//
// 成功时返回用的方法（CONNECT/TCP/ICMP），界面显示成“123ms · TCP”。
package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os/exec"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

// 测速方式（存在 AppState.DelayMethod，空 = 自动）。
// "http" 是旧值：CONNECT 改名前存的就是它，照认（normalize 时并到 connect）。
const (
	delayMethodAuto    = "auto"
	delayMethodHTTP    = "http" // 旧值，兼容用
	delayMethodConnect = "connect"
	delayMethodTCP     = "tcp"
	delayMethodICMP    = "icmp"
)

// HTTP 测速单次超时（原来 5 秒，慢节点上不够，放宽到 8 秒）；
// 控制器请求本身的客户端超时要比它长 4 秒（见 MihomoCore.delayReq），
// 不然没等核心判超时就先断了。
const (
	delayConnectTimeout = 8 * time.Second
	delayTCPTimeout     = 5 * time.Second
	// ICMP 测速单次超时（系统 ping 一次的等待上限；进程本身再多留 1 秒兜底）。
	delayICMPTimeout = 5 * time.Second
	// 直连验证测速地址的超时（v2.3.2：5 秒→3 秒，直连 gstatic 本来就常被屏蔽，
	// 等太久只是拖慢整批测速）。
	delayURLCheckTimeout = 3 * time.Second
)

// 测速结果：MS < 0 表示失败，Reason 写清是哪一步失败。
type delayResult struct {
	MS     int    `json:"ms"`
	Method string `json:"method"` // "CONNECT" / "TCP" / "ICMP"，失败时是最后尝试的方法（自动回落都失败时为空）
	Reason string `json:"reason"` // 成功时为空
}

// normalizeDelayMethod：非法值回落到自动；旧值 "http" 并到 connect。
func normalizeDelayMethod(m string) string {
	switch m {
	case delayMethodConnect, delayMethodTCP, delayMethodICMP:
		return m
	case delayMethodHTTP:
		return delayMethodConnect
	case delayMethodAuto:
		return delayMethodAuto
	default:
		return delayMethodAuto
	}
}

// delayMethod：当前测速方式（加锁读，避免与设置写入竞态；测速是多
// goroutine 并发的，直接读 a.state.DelayMethod 会和 apiSettings 的写竞态）。
func (a *App) delayMethod() string {
	a.mu.Lock()
	defer a.mu.Unlock()
	return normalizeDelayMethod(a.state.DelayMethod)
}

// effectiveDelayURL：用户设的测速地址优先，没设用默认（环境变量可覆盖默认）。
func (a *App) effectiveDelayURL() string {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.state.DelayURL != "" {
		return a.state.DelayURL
	}
	return delayTestURL
}

// validDelayURL：测速地址必须是 http/https 且带 host。
func validDelayURL(u string) error {
	p, err := url.Parse(u)
	if err != nil {
		return err
	}
	if p.Scheme != "http" && p.Scheme != "https" {
		return fmt.Errorf("测速地址必须以 http:// 或 https:// 开头")
	}
	if p.Hostname() == "" {
		return fmt.Errorf("测速地址缺少 host")
	}
	return nil
}

// proxyAddrOf：从一条代理配置（proxyMaps 里的 map）取“服务器:端口”。
// 端口是范围（如 Hy2 跳跃端口 "20000-50000"）或缺失时返回 false，TCP 测不了。
func proxyAddrOf(m map[string]interface{}) (string, bool) {
	server, _ := m["server"].(string)
	if server == "" {
		return "", false
	}
	port, ok := proxyPortOf(m["port"])
	if !ok {
		return "", false
	}
	return net.JoinHostPort(server, strconv.Itoa(port)), true
}

func proxyPortOf(v interface{}) (int, bool) {
	switch p := v.(type) {
	case int:
		if p > 0 && p <= 65535 {
			return p, true
		}
	case int64:
		if p > 0 && p <= 65535 {
			return int(p), true
		}
	case float64:
		if p > 0 && p <= 65535 && p == float64(int(p)) {
			return int(p), true
		}
	case string:
		// 必须是单个数字；"20000-50000" 这种范围不行
		if n, err := strconv.Atoi(strings.TrimSpace(p)); err == nil && n > 0 && n <= 65535 {
			return n, true
		}
	}
	return 0, false
}

// delayBatch：一批测速里共享的诊断状态（测速地址直连能不能打开只查一次）。
type delayBatch struct {
	mu         sync.Mutex
	urlChecked bool
	urlOK      bool
}

// urlReachable：本机直连测速地址能不能打开（只查一次，后面复用结果）。
func (b *delayBatch) urlReachable(u string) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	if !b.urlChecked {
		b.urlChecked = true
		b.urlOK = checkDelayURLDirect(u)
	}
	return b.urlOK
}

// checkDelayURLDirect：本机直连 GET 一下测速地址（3 秒），2xx/3xx 算通。
func checkDelayURLDirect(u string) bool {
	ctx, cancel := context.WithTimeout(context.Background(), delayURLCheckTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
	if err != nil {
		return false
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	return resp.StatusCode >= 200 && resp.StatusCode < 400
}

// delayConnect：CONNECT 测速（走控制器 /delay，就是以前的 HTTP，只是改叫
// CONNECT；实现不变），返回毫秒与失败原因。
// 2b 步骤 ②：控制器调用与原因分类搬进 MihomoCore.TestDelay（见 mihomo_core.go），
// 这里只保留 408 的直连验证后缀（v2.3.2 修误诊）：核心判了超时就是
// 节点拉测速地址超时，直连验证只用来补一句——直连能打开就是节点的问题，
// 直连也打不开不能直接怪地址（国内直连 gstatic 本来就常被屏蔽）。
func (a *App) delayConnect(name, testURL string, b *delayBatch) (int, string) {
	// 2b 步骤 ⑤：经当前在用的核心测速（组合适配器透传给前端控制器，
	// 流量经 socks5 条目 → 引擎 → 目标节点，全程真实）。
	res, _ := a.currentCore().TestDelay(context.Background(), name, testURL, delayConnectTimeout)
	if res.Ms >= 0 {
		return res.Ms, ""
	}
	if res.Reason == "节点拉测速地址超时" && b != nil && !b.urlReachable(testURL) {
		return -1, "节点拉测速地址超时；直连测速地址也不通"
	}
	return -1, res.Reason
}

// classifyTCPError：TCP 直连失败的原因（不带方法前缀，调用方拼）。
func classifyTCPError(err error) string {
	var dnsErr *net.DNSError
	if errors.As(err, &dnsErr) {
		return "域名解析失败"
	}
	var netErr net.Error
	if errors.As(err, &netErr) && netErr.Timeout() {
		return "连接超时"
	}
	if strings.Contains(err.Error(), "connection refused") {
		return "服务器拒连"
	}
	return "连不上"
}

// tcpDelay：直连节点服务器测 TCP 握手耗时（毫秒）；失败返回原因。
func tcpDelay(addr string, timeout time.Duration) (int, string) {
	start := time.Now()
	conn, err := net.DialTimeout("tcp", addr, timeout)
	if err != nil {
		return -1, classifyTCPError(err)
	}
	_ = conn.Close()
	return int(time.Since(start).Milliseconds()), ""
}

// delayTCP：对一个节点做 TCP 测速。ok=false 表示这个节点没法 TCP 测
// （配置里没拿到单个服务器:端口，如 Hy2 跳跃端口），不是失败。
func (a *App) delayTCP(name string) (ms int, reason string, ok bool) {
	addr, found := a.proxyAddr(name)
	if !found {
		return -1, "", false
	}
	ms, r := tcpDelay(addr, delayTCPTimeout)
	if r != "" {
		return -1, "TCP " + r, true
	}
	return ms, "", true
}

// proxyTypeOf：按节点名取它的协议类型（proxyMaps 里 "type" 字段）。
func (a *App) proxyTypeOf(name string) string {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, p := range a.proxyMaps {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		if n, _ := m["name"].(string); n == name {
			t, _ := m["type"].(string)
			return t
		}
	}
	return ""
}

// tcpNotApplicable：UDP 协议（Hy2/TUIC）不走 TCP 握手，自动模式跳过 TCP
// 直接 HTTP。其他协议（VLESS/VMess/Trojan/SS/AnyTLS/SOCKS5/HTTP 等）都
// 先试 TCP；类型未知也先试 TCP，测不了时 delayTCP 会回 ok=false 再走 HTTP。
func tcpNotApplicable(proxyType string) bool {
	switch strings.ToLower(strings.TrimSpace(proxyType)) {
	case "hysteria2", "hysteria", "hy2", "tuic":
		return true
	}
	return false
}

// proxyAddr：按节点名找它的服务器:端口（从保留的 proxyMaps 里取）。
func (a *App) proxyAddr(name string) (string, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, p := range a.proxyMaps {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		if n, _ := m["name"].(string); n == name {
			return proxyAddrOf(m)
		}
	}
	return "", false
}

// pingCommand：系统 ping 命令（包级变量，单测可覆盖成不存在的路径来测
// “不可用”分支）。
var pingCommand = "ping"

// pingTimeRe：从 ping 输出里抓耗时。Windows 英文 "time=1ms"、中文
// "时间=1ms"、Linux "time=0.123 ms" 都认；"time<1ms" 抓到的 1 按 1ms 算。
var pingTimeRe = regexp.MustCompile(`(?:time|时间)\s*[=<]\s*([\d.]+)\s*ms`)

// icmpAvailable：系统有没有 ping 命令。
func icmpAvailable() bool {
	_, err := exec.LookPath(pingCommand)
	return err == nil
}

// icmpDelay：调系统 ping 测一次 host（毫秒）。ping 不可用、没权限、超时
// 一律返回明确原因，绝不编数字、绝不回落成别的测法。
func icmpDelay(host string, timeout time.Duration) (int, string) {
	if !icmpAvailable() {
		return -1, "ICMP 不可用（系统没有 ping 命令）"
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout+time.Second)
	defer cancel()
	var args []string
	if runtime.GOOS == "windows" {
		// -n 1 只发一个包，-w 超时毫秒
		args = []string{"-n", "1", "-w", strconv.Itoa(int(timeout.Milliseconds())), host}
	} else {
		// -c 1 只发一个包，-W 超时秒（Linux 上是每个包的等待秒数）
		secs := int(timeout.Seconds())
		if secs < 1 {
			secs = 1
		}
		args = []string{"-c", "1", "-W", strconv.Itoa(secs), host}
	}
	cmd := exec.CommandContext(ctx, pingCommand, args...)
	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr
	err := cmd.Run()
	if ctx.Err() == context.DeadlineExceeded {
		return -1, "ICMP 超时"
	}
	out := stdout.String()
	if err != nil {
		// ping 退非零：先看输出里有没有耗时，有就认；没有再按原因分
		if ms, ok := parsePingTime(out); ok {
			return ms, ""
		}
		msg := strings.ToLower(out + stderr.String())
		if strings.Contains(msg, "unknown host") || strings.Contains(msg, "not known") ||
			strings.Contains(msg, "找不到主机") || strings.Contains(msg, "请求找不到主机") {
			return -1, "ICMP 域名解析失败"
		}
		if strings.Contains(msg, "operation not permitted") || strings.Contains(msg, "permission denied") ||
			strings.Contains(msg, "socket") {
			return -1, "ICMP 不可用（没有权限发 ping）"
		}
		return -1, "ICMP 不通"
	}
	ms, ok := parsePingTime(out)
	if !ok {
		// Windows 上 ping 超时也退 0（只印“请求超时。”），没耗时就是不通
		return -1, "ICMP 不通"
	}
	return ms, ""
}

// parsePingTime：从 ping 输出里解析耗时毫秒（四舍五入）。
func parsePingTime(out string) (int, bool) {
	m := pingTimeRe.FindStringSubmatch(out)
	if m == nil {
		return -1, false
	}
	f, err := strconv.ParseFloat(m[1], 64)
	if err != nil {
		return -1, false
	}
	return int(f + 0.5), true
}

// delayICMP：对一个节点做 ICMP 测速。ok=false 表示这个节点没法 ICMP 测
// （配置里没拿到服务器地址），不是失败。
func (a *App) delayICMP(name string) (ms int, reason string, ok bool) {
	server, found := a.proxyServer(name)
	if !found {
		return -1, "", false
	}
	ms, r := icmpDelay(server, delayICMPTimeout)
	if r != "" {
		return -1, r, true
	}
	return ms, "", true
}

// proxyServer：按节点名找它的服务器（不要端口，ICMP 只 ping 主机）。
func (a *App) proxyServer(name string) (string, bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, p := range a.proxyMaps {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		if n, _ := m["name"].(string); n == name {
			if s, _ := m["server"].(string); s != "" {
				return s, true
			}
			return "", false
		}
	}
	return "", false
}

// 测速结果缓存（v2.3.4，O8）：60 秒内同一节点+同种测速方式直接复用，
// 刚测过的别重复测。缓存 key 含测速方式与测速地址，改了设置就失效。
const delayCacheTTL = 60 * time.Second

type delayCacheEntry struct {
	Result delayResult `json:"result"`
	At     time.Time   `json:"at"`
}

func delayCacheKey(name, method, url string) string {
	return name + "\x00" + method + "\x00" + url
}

// delayNodeCached：带缓存的 delayNode。useCache=false 时直接测（断线检测、
// 定时自动测速用新鲜结果）；命中缓存时返回缓存值，不记 stability（避免
// 同一次测速被重复记两次，见 measureAllDelays 里统一 recordStability）。
func (a *App) delayNodeCached(name string, b *delayBatch, useCache bool) delayResult {
	if useCache {
		key := delayCacheKey(name, a.delayMethod(), a.effectiveDelayURL())
		a.delayCacheMu.Lock()
		if a.delayCache != nil {
			if e, ok := a.delayCache[key]; ok && time.Since(e.At) < delayCacheTTL {
				a.delayCacheMu.Unlock()
				return e.Result
			}
		}
		a.delayCacheMu.Unlock()
		res := a.delayNode(name, b)
		// v2.3.5（B⑨）：测速结果持久化 30 天（只记成功的）
		a.recordDelayHistory(name, res)
		a.delayCacheMu.Lock()
		if a.delayCache == nil {
			a.delayCache = map[string]delayCacheEntry{}
		}
		a.delayCache[key] = delayCacheEntry{Result: res, At: time.Now()}
		// 缓存只留最近 200 条，免得节点多时一直涨
		if len(a.delayCache) > 200 {
			for k, e := range a.delayCache {
				if time.Since(e.At) >= delayCacheTTL {
					delete(a.delayCache, k)
				}
			}
		}
		a.delayCacheMu.Unlock()
		return res
	}
	return a.delayNode(name, b)
}

// delayNode：按设置的方式测一个节点。超时先重测一次再出结果（v2.3.5 A③），
// 少报“不通”；只重测“超时”类失败，控制器连不上这类问题重测也没用，不重试。
// shouldRetryDelay：超时类失败才重测一次（纯函数，可测试）；
// 控制器连不上这类问题重测也没用，不重试。
func shouldRetryDelay(res delayResult) bool {
	return res.MS < 0 && strings.Contains(res.Reason, "超时")
}

func (a *App) delayNode(name string, b *delayBatch) delayResult {
	res := a.delayNodeOnce(name, b)
	if res.MS >= 0 {
		return res
	}
	if !shouldRetryDelay(res) {
		return res
	}
	logger.Printf("测速超时，重测一次：%s（%s）", name, res.Reason)
	res2 := a.delayNodeOnce(name, b)
	if res2.MS >= 0 {
		return res2
	}
	return res2
}

// delayNodeOnce：单次测速（原 delayNode 的本体）。
func (a *App) delayNodeOnce(name string, b *delayBatch) delayResult {
	method := a.delayMethod()
	testURL := a.effectiveDelayURL()
	// 策略组没有服务器地址，只能 CONNECT
	if name == autoGroupName {
		ms, reason := a.delayConnect(name, testURL, b)
		return delayResult{MS: ms, Method: "CONNECT", Reason: reason}
	}
	switch method {
	case delayMethodTCP:
		ms, reason, ok := a.delayTCP(name)
		if !ok {
			return delayResult{MS: -1, Reason: "TCP 不支持该节点"}
		}
		return delayResult{MS: ms, Method: "TCP", Reason: reason}
	case delayMethodICMP:
		ms, reason, ok := a.delayICMP(name)
		if !ok {
			return delayResult{MS: -1, Reason: "ICMP 不支持该节点"}
		}
		return delayResult{MS: ms, Method: "ICMP", Reason: reason}
	case delayMethodConnect:
		ms, reason := a.delayConnect(name, testURL, b)
		return delayResult{MS: ms, Method: "CONNECT", Reason: reason}
	default: // 自动：TCP 优先
		if tcpNotApplicable(a.proxyTypeOf(name)) {
			// Hy2/TUIC 走 UDP，TCP 握手不适用，直接 CONNECT（跟以前一样）
			ms, reason := a.delayConnect(name, testURL, b)
			return delayResult{MS: ms, Method: "CONNECT", Reason: reason}
		}
		ms, tReason, ok := a.delayTCP(name)
		if ok && ms >= 0 {
			return delayResult{MS: ms, Method: "TCP"}
		}
		ms2, hReason := a.delayConnect(name, testURL, b)
		if ms2 >= 0 {
			return delayResult{MS: ms2, Method: "CONNECT"}
		}
		if !ok {
			// TCP 测不了（没拿到单个服务器:端口，如 Hy2 跳跃端口），只报 CONNECT 的失败
			return delayResult{MS: -1, Method: "CONNECT", Reason: hReason}
		}
		// 两种都失败：原因按尝试顺序写 "TCP …；CONNECT …"（tReason 自带 "TCP " 前缀）
		return delayResult{MS: -1, Reason: tReason + "；CONNECT " + hReason}
	}
}
