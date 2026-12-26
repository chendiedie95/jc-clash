package main

import (
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestNormalizeDelayMethod(t *testing.T) {
	if got := normalizeDelayMethod(""); got != delayMethodAuto {
		t.Fatalf("空应回落 auto，得到 %q", got)
	}
	if got := normalizeDelayMethod("tcp"); got != delayMethodTCP {
		t.Fatalf("tcp 应保持，得到 %q", got)
	}
	if got := normalizeDelayMethod("connect"); got != delayMethodConnect {
		t.Fatalf("connect 应保持，得到 %q", got)
	}
	if got := normalizeDelayMethod("icmp"); got != delayMethodICMP {
		t.Fatalf("icmp 应保持，得到 %q", got)
	}
	if got := normalizeDelayMethod("http"); got != delayMethodConnect {
		t.Fatalf("旧值 http 应并到 connect，得到 %q", got)
	}
	if got := normalizeDelayMethod("bogus"); got != delayMethodAuto {
		t.Fatalf("非法应回落 auto，得到 %q", got)
	}
}

func TestValidDelayURL(t *testing.T) {
	if err := validDelayURL("http://www.gstatic.com/generate_204"); err != nil {
		t.Fatalf("gstatic 应合法: %v", err)
	}
	if err := validDelayURL("https://cp.cloudflare.com/generate_204"); err != nil {
		t.Fatalf("cloudflare 应合法: %v", err)
	}
	if err := validDelayURL("ftp://example.com/x"); err == nil {
		t.Fatalf("ftp 应被拒绝")
	}
	if err := validDelayURL("http://"); err == nil {
		t.Fatalf("没 host 应被拒绝")
	}
	if err := validDelayURL("://bad"); err == nil {
		t.Fatalf("坏 URL 应被拒绝")
	}
}

func TestProxyAddrOf(t *testing.T) {
	cases := []struct {
		m    map[string]interface{}
		addr string
		ok   bool
	}{
		{map[string]interface{}{"server": "1.2.3.4", "port": 443}, "1.2.3.4:443", true},
		{map[string]interface{}{"server": "example.com", "port": "8388"}, "example.com:8388", true},
		{map[string]interface{}{"server": "1.2.3.4", "port": float64(8443)}, "1.2.3.4:8443", true}, // YAML 数字
		{map[string]interface{}{"server": "1.2.3.4", "port": "20000-50000"}, "", false},            // Hy2 跳跃端口范围
		{map[string]interface{}{"server": "1.2.3.4"}, "", false},                                   // 没端口
		{map[string]interface{}{"port": 443}, "", false},                                           // 没服务器
		{map[string]interface{}{"server": "::1", "port": 443}, "[::1]:443", true},                  // IPv6
		{map[string]interface{}{"server": "1.2.3.4", "port": 0}, "", false},                        // 非法端口
		{map[string]interface{}{"server": "1.2.3.4", "port": 70000}, "", false},                    // 非法端口
	}
	for i, c := range cases {
		addr, ok := proxyAddrOf(c.m)
		if addr != c.addr || ok != c.ok {
			t.Fatalf("case %d: 得到 (%q,%v)，想要 (%q,%v)", i, addr, ok, c.addr, c.ok)
		}
	}
}

func TestTCPDelaySuccess(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("监听失败: %v", err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			c.Close()
		}
	}()
	ms, reason := tcpDelay(ln.Addr().String(), 5*time.Second)
	if ms < 0 || reason != "" {
		t.Fatalf("本地监听 TCP 应成功，得到 ms=%d reason=%q", ms, reason)
	}
}

func TestTCPDelayRefused(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("监听失败: %v", err)
	}
	addr := ln.Addr().String()
	ln.Close() // 关掉，端口变“拒连”
	ms, reason := tcpDelay(addr, 5*time.Second)
	if ms != -1 || reason != "服务器拒连" {
		t.Fatalf("拒连应返回 -1/服务器拒连（delayTCP 再拼 TCP 前缀），得到 ms=%d reason=%q", ms, reason)
	}
}

// fakeTimeoutError：模拟超时的 net.Error（不依赖真实黑洞地址）。
type fakeTimeoutError struct{}

func (fakeTimeoutError) Error() string   { return "i/o timeout" }
func (fakeTimeoutError) Timeout() bool   { return true }
func (fakeTimeoutError) Temporary() bool { return true }

func TestClassifyTCPError(t *testing.T) {
	if got := classifyTCPError(fakeTimeoutError{}); got != "连接超时" {
		t.Fatalf("超时应分类为连接超时，得到 %q", got)
	}
	if got := classifyTCPError(&net.DNSError{IsNotFound: true, Name: "nope.invalid"}); got != "域名解析失败" {
		t.Fatalf("DNS 失败应分类为域名解析失败，得到 %q", got)
	}
	if got := classifyTCPError(errors.New("dial tcp: connection refused")); got != "服务器拒连" {
		t.Fatalf("拒连应分类为服务器拒连，得到 %q", got)
	}
}

func TestCheckDelayURLDirect(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(204)
	}))
	defer srv.Close()
	if !checkDelayURLDirect(srv.URL) {
		t.Fatalf("本地测试站直连应通")
	}
	if checkDelayURLDirect("http://127.0.0.1:9/nope") {
		t.Fatalf("关了的端口直连应不通")
	}
}

// mockCtlServer：模拟核心控制器（只实现 /delay），delayMap 决定每个节点返回的延迟，
// 小于 0 表示回 408（超时）。
func mockCtlServer(t *testing.T, delayMap map[string]int) (*httptest.Server, int) {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/proxies/") && strings.HasSuffix(r.URL.Path, "/delay") {
			name, _ := url.PathUnescape(strings.TrimSuffix(strings.TrimPrefix(r.URL.Path, "/proxies/"), "/delay"))
			if d, ok := delayMap[name]; ok && d >= 0 {
				fmt.Fprintf(w, `{"delay":%d}`, d)
				return
			}
			w.WriteHeader(408)
			fmt.Fprint(w, `{"message":"timeout"}`)
			return
		}
		w.WriteHeader(200) // 测速地址直连检查用的根路径
	}))
	u, err := url.Parse(srv.URL)
	if err != nil {
		t.Fatalf("解析 mock 地址失败: %v", err)
	}
	port, _ := strconv.Atoi(u.Port())
	return srv, port
}

func TestDelayConnect(t *testing.T) {
	srv, port := mockCtlServer(t, map[string]int{"n-ok": 123, "n-timeout": -1})
	defer srv.Close()
	app := &App{ctlPort: port, secret: "test"}

	// 成功：123ms
	ms, reason := app.delayConnect("n-ok", srv.URL, nil)
	if ms != 123 || reason != "" {
		t.Fatalf("成功应返回 123/空原因，得到 %d/%q", ms, reason)
	}
	// 408 超时（不查直连）：原因“节点拉测速地址超时”
	ms, reason = app.delayConnect("n-timeout", srv.URL, nil)
	if ms != -1 || reason != "节点拉测速地址超时" {
		t.Fatalf("408 应返回 -1/节点拉测速地址超时，得到 %d/%q", ms, reason)
	}
	// 408 超时，但测速地址直连能打开：仍是“节点拉测速地址超时”
	b := &delayBatch{}
	ms, reason = app.delayConnect("n-timeout", srv.URL, b)
	if ms != -1 || reason != "节点拉测速地址超时" {
		t.Fatalf("地址直连通时 408 应是节点拉测速地址超时，得到 %d/%q", ms, reason)
	}
	// 408 超时，且测速地址直连也打不开：仍按节点超时算，只在后面补一句
	// （v2.3.2 修 408 误诊：国内直连 gstatic 本来就常被屏蔽，不能直接怪地址）
	b2 := &delayBatch{}
	ms, reason = app.delayConnect("n-timeout", "http://127.0.0.1:9/nope", b2)
	if ms != -1 || reason != "节点拉测速地址超时；直连测速地址也不通" {
		t.Fatalf("地址直连不通时 408 应补一句，得到 %d/%q", ms, reason)
	}
	// 控制器连不上：原因“控制器连不上”
	dead := &App{ctlPort: 9, secret: "test"}
	ms, reason = dead.delayConnect("n-ok", srv.URL, nil)
	if ms != -1 || reason != "控制器连不上" {
		t.Fatalf("控制器挂了应报控制器连不上，得到 %d/%q", ms, reason)
	}
}

func TestDelayNodeAutoFallback(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("监听失败: %v", err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			c.Close()
		}
	}()
	// 控制器挂了（CONNECT 必失败），但节点 TCP 能通：自动模式 TCP 优先直接通
	app := &App{
		ctlPort: 9, secret: "test", running: true,
		proxyMaps: []interface{}{map[string]interface{}{"name": "n1", "type": "vless", "server": "127.0.0.1", "port": ln.Addr().(*net.TCPAddr).Port}},
	}
	r := app.delayNode("n1", &delayBatch{})
	if r.MS < 0 || r.Method != "TCP" {
		t.Fatalf("自动回落应走 TCP 成功，得到 %+v", r)
	}
}

// countingCtlServer：模拟核心控制器（只实现 /delay），并数 CONNECT 调了几次
// （用来证明自动模式 TCP 通时根本没调 CONNECT）。
func countingCtlServer(t *testing.T, delayMap map[string]int, hits *int32) *httptest.Server {
	t.Helper()
	return httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/proxies/") && strings.HasSuffix(r.URL.Path, "/delay") {
			atomic.AddInt32(hits, 1)
			name, _ := url.PathUnescape(strings.TrimSuffix(strings.TrimPrefix(r.URL.Path, "/proxies/"), "/delay"))
			if d, ok := delayMap[name]; ok && d >= 0 {
				fmt.Fprintf(w, `{"delay":%d}`, d)
				return
			}
			w.WriteHeader(408)
			fmt.Fprint(w, `{"message":"timeout"}`)
			return
		}
		w.WriteHeader(200) // 测速地址直连检查用的根路径
	}))
}

// startTestTCPListener：起一个只接受就关的 TCP 监听，返回监听器与端口。
func startTestTCPListener(t *testing.T) (net.Listener, int) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("监听失败: %v", err)
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			c.Close()
		}
	}()
	return ln, ln.Addr().(*net.TCPAddr).Port
}

// TestDelayNodeAutoTCPFirst（v2.3.3）：自动模式 TCP 优先——TCP 通、CONNECT
// 也能通时直接用 TCP 的数，且 CONNECT 一次都没调（不依赖核心）。
func TestDelayNodeAutoTCPFirst(t *testing.T) {
	ln, port := startTestTCPListener(t)
	defer ln.Close()
	var hits int32
	srv := countingCtlServer(t, map[string]int{"n1": 123}, &hits)
	defer srv.Close()
	app := &App{
		ctlPort: mustPort(t, srv.URL), secret: "test", running: true,
		proxyMaps: []interface{}{map[string]interface{}{"name": "n1", "type": "vless", "server": "127.0.0.1", "port": port}},
	}
	app.state.DelayURL = srv.URL
	r := app.delayNode("n1", &delayBatch{})
	if r.MS < 0 || r.Method != "TCP" {
		t.Fatalf("TCP 通时自动应直接用 TCP，得到 %+v", r)
	}
	if hits != 0 {
		t.Fatalf("TCP 通时不应调 CONNECT，调了 %d 次", hits)
	}
}

// TestDelayNodeAutoTCPFailThenConnect（v2.3.3）：TCP 不通才走 CONNECT 补一次。
func TestDelayNodeAutoTCPFailThenConnect(t *testing.T) {
	ln, port := startTestTCPListener(t)
	ln.Close() // 关掉，端口变“拒连”
	var hits int32
	srv := countingCtlServer(t, map[string]int{"n1": 123}, &hits)
	defer srv.Close()
	app := &App{
		ctlPort: mustPort(t, srv.URL), secret: "test", running: true,
		proxyMaps: []interface{}{map[string]interface{}{"name": "n1", "type": "vless", "server": "127.0.0.1", "port": port}},
	}
	app.state.DelayURL = srv.URL
	r := app.delayNode("n1", &delayBatch{})
	if r.MS != 123 || r.Method != "CONNECT" {
		t.Fatalf("TCP 不通时自动应 CONNECT 补上，得到 %+v", r)
	}
	if hits != 1 {
		t.Fatalf("CONNECT 应恰好调 1 次，调了 %d 次", hits)
	}
}

// TestDelayNodeAutoUDPSkipsTCP（v2.3.3）：Hy2/TUIC 走 UDP，跳过 TCP
// 直接 CONNECT——TCP 端口明明监听着（试了就会通），也必须走 CONNECT。
func TestDelayNodeAutoUDPSkipsTCP(t *testing.T) {
	for _, typ := range []string{"hysteria2", "tuic"} {
		ln, port := startTestTCPListener(t)
		var hits int32
		srv := countingCtlServer(t, map[string]int{"n1": 123}, &hits)
		app := &App{
			ctlPort: mustPort(t, srv.URL), secret: "test", running: true,
			proxyMaps: []interface{}{map[string]interface{}{"name": "n1", "type": typ, "server": "127.0.0.1", "port": port}},
		}
		app.state.DelayURL = srv.URL
		r := app.delayNode("n1", &delayBatch{})
		ln.Close()
		srv.Close()
		if r.MS != 123 || r.Method != "CONNECT" {
			t.Fatalf("%s 应跳过 TCP 直接 CONNECT，得到 %+v", typ, r)
		}
		if hits != 1 {
			t.Fatalf("%s 应恰好调 CONNECT 1 次，调了 %d 次", typ, hits)
		}
	}
}

// TestDelayNodeAutoBothFailReasonOrder（v2.3.3）：两种都失败时原因按
// 尝试顺序写 "TCP …；CONNECT …"，真活检测的 TCP 失败判定（前缀 TCP）仍认。
func TestDelayNodeAutoBothFailReasonOrder(t *testing.T) {
	ln, port := startTestTCPListener(t)
	ln.Close() // TCP 拒连
	srv, ctlPort := mockCtlServer(t, map[string]int{"n2": -1}) // CONNECT 408
	defer srv.Close()
	app := &App{
		ctlPort: ctlPort, secret: "test", running: true,
		proxyMaps: []interface{}{map[string]interface{}{"name": "n2", "type": "vless", "server": "127.0.0.1", "port": port}},
	}
	app.state.DelayURL = srv.URL
	r := app.delayNode("n2", &delayBatch{})
	if r.MS != -1 || r.Method != "" {
		t.Fatalf("都失败应返回 -1/空方法，得到 %+v", r)
	}
	if !strings.HasPrefix(r.Reason, "TCP ") || !strings.Contains(r.Reason, "CONNECT") {
		t.Fatalf("都失败原因应以 TCP 开头并含 CONNECT，得到 %q", r.Reason)
	}
	if !tcpDialFailedReason(r.Reason) {
		t.Fatalf("都失败原因应被真活检测认作 TCP 直连失败，得到 %q", r.Reason)
	}
}

func mustPort(t *testing.T, rawURL string) int {
	t.Helper()
	u, err := url.Parse(rawURL)
	if err != nil {
		t.Fatalf("解析 mock 地址失败: %v", err)
	}
	port, _ := strconv.Atoi(u.Port())
	return port
}

func TestDelayNodeAutoBothFail(t *testing.T) {
	// 控制器挂了，节点 TCP 也拒连：两种都失败，原因要同时写清两步
	app := &App{
		ctlPort: 9, secret: "test", running: true,
		proxyMaps: []interface{}{map[string]interface{}{"name": "n2", "server": "127.0.0.1", "port": 9}},
	}
	r := app.delayNode("n2", &delayBatch{})
	if r.MS != -1 || r.Method != "" {
		t.Fatalf("都失败应返回 -1/空方法，得到 %+v", r)
	}
	if !strings.Contains(r.Reason, "CONNECT") || !strings.Contains(r.Reason, "TCP") {
		t.Fatalf("都失败原因要同时写清 CONNECT 与 TCP 两步，得到 %q", r.Reason)
	}
}

func TestDelayNodeTCPUnsupported(t *testing.T) {
	// Hy2 跳跃端口没有单个端口，TCP 测不了
	app := &App{
		ctlPort: 9, secret: "test", running: true,
		proxyMaps: []interface{}{map[string]interface{}{"name": "hy", "server": "1.2.3.4", "port": "20000-50000"}},
	}
	app.state.DelayMethod = "tcp"
	r := app.delayNode("hy", &delayBatch{})
	if r.MS != -1 || r.Reason != "TCP 不支持该节点" {
		t.Fatalf("跳跃端口 TCP 应报不支持，得到 %+v", r)
	}
}

func TestDelayNodeTCPWhenOff(t *testing.T) {
	// 开关没开也能 TCP 测（自动模式跳过 CONNECT 直接 TCP）
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("监听失败: %v", err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			c.Close()
		}
	}()
	app := &App{
		ctlPort: 9, secret: "test", running: false,
		proxyMaps: []interface{}{map[string]interface{}{"name": "n1", "server": "127.0.0.1", "port": ln.Addr().(*net.TCPAddr).Port}},
	}
	r := app.delayNode("n1", &delayBatch{})
	if r.MS < 0 || r.Method != "TCP" {
		t.Fatalf("关着也能 TCP 测，得到 %+v", r)
	}
}

func TestEffectiveDelayURL(t *testing.T) {
	app := &App{}
	if got := app.effectiveDelayURL(); got != delayTestURL {
		t.Fatalf("没设应用默认地址，得到 %q", got)
	}
	app.state.DelayURL = "https://cp.cloudflare.com/generate_204"
	if got := app.effectiveDelayURL(); got != "https://cp.cloudflare.com/generate_204" {
		t.Fatalf("设了应用用户地址，得到 %q", got)
	}
}

// TestProbeDelay3TCPFallbackNoLoss：CONNECT 全失败（408）但 TCP 通时，
// probeDelay3 的丢包数必须是 0——Windows 的合并在 delayNode 里做，
// 不像安卓 v2.3.1 那样把 CONNECT 的失败次数带进丢包（守卫测试，防回归）。
func TestProbeDelay3TCPFallbackNoLoss(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("监听失败: %v", err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			c.Close()
		}
	}()
	// 控制器对该节点永远回 408
	srv, port := mockCtlServer(t, map[string]int{"n1": -1})
	defer srv.Close()
	app := &App{
		ctlPort: port, secret: "test", running: true,
		proxyMaps: []interface{}{map[string]interface{}{"name": "n1", "server": "127.0.0.1", "port": ln.Addr().(*net.TCPAddr).Port}},
	}
	// 测速地址用 mock 站本身（直连能打开，避免外网直连耗时干扰）
	app.state.DelayURL = srv.URL
	d, _, l, m, r := app.probeDelay3("n1", &delayBatch{})
	if l != 0 {
		t.Fatalf("TCP 通了丢包应为 0，得到 loss=%d", l)
	}
	if d < 0 || m != "TCP" {
		t.Fatalf("TCP 通了应返回延迟/TCP，得到 delay=%d method=%q reason=%q", d, m, r)
	}
}

func TestTCPDialFailedReason(t *testing.T) {
	cases := []struct {
		reason string
		want   bool
	}{
		{"TCP 服务器拒连；CONNECT 节点拉测速地址超时", true},  // 自动模式两种都失败（v2.3.3 起 TCP 在前）
		{"CONNECT 节点拉测速地址超时；TCP 服务器拒连", true}, // 自动模式两种都失败（旧顺序，分类器照认）
		{"CONNECT 超时；TCP 连接超时", true},             // 自动模式两种都失败
		{"CONNECT 控制器连不上；TCP 域名解析失败", true},  // 自动模式两种都失败
		{"TCP 连不上", true},                            // TCP 模式直接失败
		{"TCP 服务器拒连", true},                         // TCP 模式直接失败
		{"节点拉测速地址超时", false},                     // TCP 没试过（Hy2 跳跃端口），不能跳过真拉
		{"超时", false},                                  // TCP 没试过
		{"控制器连不上", false},                           // TCP 没试过
		{"代理未开启，TCP 也不支持该节点", false},             // TCP 没试过（只是文字里带 TCP）
		{"", false},
	}
	for i, c := range cases {
		if got := tcpDialFailedReason(c.reason); got != c.want {
			t.Fatalf("case %d (%q)：得到 %v，想要 %v", i, c.reason, got, c.want)
		}
	}
}

// ================= ICMP 测速（v2.3.3） =================

// TestParsePingTime：三种 ping 输出格式都解析得出毫秒。
func TestParsePingTime(t *testing.T) {
	cases := []struct {
		out  string
		want int
		ok   bool
	}{
		{"来自 127.0.0.1 的回复: 字节=32 时间=1ms TTL=128", 1, true},              // Windows 英文
		{"来自 127.0.0.1 的回复: 字节=32 时间<1ms TTL=128", 1, true},             // Windows 亚毫秒
		{"来自 127.0.0.1 的回复: 字节=32 时间=1ms TTL=128", 1, true},             // Windows 中文
		{"64 bytes from 127.0.0.1: icmp_seq=1 ttl=64 time=0.123 ms", 0, true}, // Linux 亚毫秒
		{"64 bytes from 127.0.0.1: icmp_seq=1 ttl=64 time=12.7 ms", 13, true}, // Linux 四舍五入
		{"请求超时。", -1, false}, // 无耗时
		{"100% packet loss", -1, false},
	}
	for i, c := range cases {
		ms, ok := parsePingTime(c.out)
		if ms != c.want || ok != c.ok {
			t.Fatalf("case %d：得到 (%d,%v)，想要 (%d,%v)", i, ms, ok, c.want, c.ok)
		}
	}
}

// TestDelayICMPUnavailable：系统没 ping 命令时明确报“ICMP 不可用”，不编数、
// 不回落——走 delayNode 的 icmp 档也一样，方法标 ICMP。
func TestDelayICMPUnavailable(t *testing.T) {
	old := pingCommand
	pingCommand = "/nonexistent/ping-jcgo-test"
	defer func() { pingCommand = old }()
	if icmpAvailable() {
		t.Fatalf("不存在的 ping 命令应判不可用")
	}
	ms, reason := icmpDelay("127.0.0.1", time.Second)
	if ms != -1 || reason != "ICMP 不可用（系统没有 ping 命令）" {
		t.Fatalf("没 ping 应返回 -1/ICMP 不可用，得到 %d/%q", ms, reason)
	}
	app := &App{
		proxyMaps: []interface{}{map[string]interface{}{"name": "n1", "type": "vless", "server": "127.0.0.1", "port": 443}},
	}
	app.state.DelayMethod = "icmp"
	r := app.delayNode("n1", &delayBatch{})
	if r.MS != -1 || r.Method != "ICMP" || r.Reason != "ICMP 不可用（系统没有 ping 命令）" {
		t.Fatalf("没 ping 时 icmp 档应报 ICMP 不可用，得到 %+v", r)
	}
}

// TestDelayICMPLocalhost：系统 ping 可用时 ping 127.0.0.1 应通；沙箱若没
// ping 权限则跳过（ICMP 沙箱受限，真机待验），不算失败。
func TestDelayICMPLocalhost(t *testing.T) {
	if !icmpAvailable() {
		t.Skip("沙箱没有 ping 命令，ICMP 真机待验")
	}
	ms, reason := icmpDelay("127.0.0.1", 5*time.Second)
	if ms < 0 {
		t.Skipf("沙箱 ping 127.0.0.1 不通（%s），ICMP 真机待验", reason)
	}
	// 走 delayNode 的 icmp 档：方法标 ICMP
	app := &App{
		proxyMaps: []interface{}{map[string]interface{}{"name": "n1", "type": "vless", "server": "127.0.0.1", "port": 443}},
	}
	app.state.DelayMethod = "icmp"
	r := app.delayNode("n1", &delayBatch{})
	if r.MS < 0 || r.Method != "ICMP" {
		t.Fatalf("icmp 档 ping 本地应通并标 ICMP，得到 %+v", r)
	}
}

// TestDelayICMPTimeout：ping 不可达地址应明确失败，不编数、不回落。
func TestDelayICMPTimeout(t *testing.T) {
	if !icmpAvailable() {
		t.Skip("沙箱没有 ping 命令，ICMP 真机待验")
	}
	ms, reason := icmpDelay("192.0.2.1", time.Second)
	if ms != -1 || !strings.Contains(reason, "ICMP") {
		t.Fatalf("ping 不可达地址应失败并写清 ICMP 原因，得到 %d/%q", ms, reason)
	}
}

// TestDelayNodeICMPNotInAuto：自动模式不走 ICMP——TCP 通时用 TCP，
// 即使节点是 Hy2（跳过 TCP）也走 CONNECT，绝不走 ICMP。
func TestDelayNodeICMPNotInAuto(t *testing.T) {
	ln, port := startTestTCPListener(t)
	defer ln.Close()
	var hits int32
	srv := countingCtlServer(t, map[string]int{"n1": 123}, &hits)
	defer srv.Close()
	app := &App{
		ctlPort: mustPort(t, srv.URL), secret: "test", running: true,
		proxyMaps: []interface{}{map[string]interface{}{"name": "n1", "type": "hysteria2", "server": "127.0.0.1", "port": port}},
	}
	app.state.DelayURL = srv.URL
	r := app.delayNode("n1", &delayBatch{}) // 默认自动
	if r.Method == "ICMP" {
		t.Fatalf("自动模式绝不能走 ICMP，得到 %+v", r)
	}
	if r.Method != "CONNECT" || r.MS != 123 {
		t.Fatalf("Hy2 自动应走 CONNECT，得到 %+v", r)
	}
}
