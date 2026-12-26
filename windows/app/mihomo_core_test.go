// mihomo_core_test.go：MihomoCore 适配器单测（2b 步骤 ②）。
// 用 httptest 模拟核心控制器，不启动真核心；Start/Stop 的真机路径由 e2e 覆盖。
package main

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"miniclash/coreapi"
)

// mockCtlServerFull：模拟核心控制器（/version、/proxies、/configs、/delay）。
// seen 记下收到的 PUT/PATCH 请求路径与 body，供断言。
func mockCtlServerFull(t *testing.T, delayMap map[string]int) (*httptest.Server, int, *[]string) {
	t.Helper()
	seen := &[]string{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case r.URL.Path == "/version":
			fmt.Fprint(w, `{"version":"v1.19.35"}`)
		case r.URL.Path == "/proxies" && r.Method == http.MethodGet:
			fmt.Fprint(w, `{"proxies":{"节点选择":{"all":["节点A","节点B"],"now":"节点A","type":"Selector"},"GLOBAL":{"all":["节点A","节点B"],"now":"节点A","type":"Selector"}}}`)
		case strings.HasPrefix(r.URL.Path, "/proxies/") && strings.HasSuffix(r.URL.Path, "/delay"):
			name, _ := url.PathUnescape(strings.TrimSuffix(strings.TrimPrefix(r.URL.Path, "/proxies/"), "/delay"))
			if d, ok := delayMap[name]; ok && d >= 0 {
				fmt.Fprintf(w, `{"delay":%d}`, d)
				return
			}
			w.WriteHeader(408)
			fmt.Fprint(w, `{"message":"timeout"}`)
		case strings.HasPrefix(r.URL.Path, "/proxies/") && r.Method == http.MethodPut:
			*seen = append(*seen, r.Method+" "+r.URL.Path)
			w.WriteHeader(204)
		case r.URL.Path == "/configs" && r.Method == http.MethodPatch:
			*seen = append(*seen, r.Method+" "+r.URL.Path)
			w.WriteHeader(204)
		default:
			w.WriteHeader(404)
		}
	}))
	u, err := url.Parse(srv.URL)
	if err != nil {
		t.Fatalf("解析 mock 地址失败: %v", err)
	}
	port := 0
	fmt.Sscanf(u.Port(), "%d", &port)
	return srv, port, seen
}

func testAppWithCtl(t *testing.T, port int) *App {
	t.Helper()
	return &App{ctlPort: port, secret: "test"}
}

func TestMihomoCoreImplementsCore(t *testing.T) {
	var _ coreapi.Core = (*MihomoCore)(nil)
	a := &App{}
	if a.core() == nil {
		t.Fatal("core() 不应返回 nil")
	}
	if a.core() != a.core() {
		t.Fatal("core() 两次调用应返回同一实例")
	}
}

func TestMihomoCoreIdentity(t *testing.T) {
	c := (&App{}).core()
	if c.Name() != "mihomo" {
		t.Errorf("Name 应为 mihomo，得到 %q", c.Name())
	}
	if c.Version() != currentCoreVersion {
		t.Errorf("Version 应为 %q，得到 %q", currentCoreVersion, c.Version())
	}
	caps := c.Capabilities()
	if caps.OutboundOnly {
		t.Error("mihomo 不是纯出站引擎，OutboundOnly 应为 false")
	}
	if !caps.SeamlessSwitch || !caps.DelayViaCore || !caps.Traffic || !caps.Connections || !caps.Logs || !caps.HotSetMode {
		t.Errorf("Windows mihomo 能力自述不对：%+v", caps)
	}
}

func TestMihomoCoreState(t *testing.T) {
	a := &App{}
	if got := a.core().State(); got != coreapi.StateIdle {
		t.Errorf("未启动应为 idle，得到 %q", got)
	}
	a.running = true
	if got := a.core().State(); got != coreapi.StateRunning {
		t.Errorf("running=true 应为 running，得到 %q", got)
	}
}

func TestMihomoCoreSelectNode(t *testing.T) {
	srv, port, seen := mockCtlServerFull(t, nil)
	defer srv.Close()
	a := testAppWithCtl(t, port)
	if err := a.core().SelectNode(context.Background(), "节点B"); err != nil {
		t.Fatalf("SelectNode 失败：%v", err)
	}
	// 手动组和全局组各 PUT 一次（原 ctlSelect 的行为）
	if len(*seen) != 2 {
		t.Fatalf("应 PUT 两组，实际收到：%v", *seen)
	}
	joined := strings.Join(*seen, " ")
	if !strings.Contains(joined, "/proxies/GLOBAL") {
		t.Errorf("应 PUT GLOBAL 组，实际：%v", *seen)
	}
}

func TestMihomoCoreSetMode(t *testing.T) {
	srv, port, seen := mockCtlServerFull(t, nil)
	defer srv.Close()
	a := testAppWithCtl(t, port)
	if err := a.core().SetMode(context.Background(), coreapi.ModeGlobal); err != nil {
		t.Fatalf("SetMode 失败：%v", err)
	}
	if len(*seen) != 1 || (*seen)[0] != "PATCH /configs" {
		t.Fatalf("应 PATCH /configs 一次，实际：%v", *seen)
	}
}

func TestMihomoCoreProxies(t *testing.T) {
	srv, port, _ := mockCtlServerFull(t, nil)
	defer srv.Close()
	a := testAppWithCtl(t, port)
	all, now, err := a.core().Proxies(context.Background())
	if err != nil {
		t.Fatalf("Proxies 失败：%v", err)
	}
	if len(all) != 2 || now != "节点A" {
		t.Fatalf("应返回 all=[节点A 节点B] now=节点A，得到 %v/%q", all, now)
	}
}

func TestMihomoCoreTestDelay(t *testing.T) {
	srv, port, _ := mockCtlServerFull(t, map[string]int{"n-ok": 123, "n-timeout": -1})
	defer srv.Close()
	a := testAppWithCtl(t, port)
	ctx := context.Background()

	res, err := a.core().TestDelay(ctx, "n-ok", srv.URL, 8*time.Second)
	if err != nil || res.Ms != 123 || res.Reason != "" {
		t.Fatalf("成功应返回 123/空原因，得到 %+v/%v", res, err)
	}
	res, err = a.core().TestDelay(ctx, "n-timeout", srv.URL, 8*time.Second)
	if err == nil || res.Ms != -1 || res.Reason != "节点拉测速地址超时" {
		t.Fatalf("408 应返回 -1/节点拉测速地址超时，得到 %+v/%v", res, err)
	}

	dead := &App{ctlPort: 9, secret: "test"}
	res, err = dead.core().TestDelay(ctx, "n-ok", srv.URL, 8*time.Second)
	if res.Ms != -1 || res.Reason != "控制器连不上" {
		t.Fatalf("控制器挂了应报控制器连不上，得到 %+v/%v", res, err)
	}
}

func TestMihomoCoreNodeEndpoint(t *testing.T) {
	a := &App{proxyMaps: []interface{}{
		map[string]interface{}{"name": "节点A", "type": "vless", "server": "example.com", "port": 443},
		map[string]interface{}{"name": "节点B", "type": "hysteria2", "server": "example.org", "port": "20000-50000"},
	}}
	server, port, proto, err := a.core().NodeEndpoint(context.Background(), "节点A")
	if err != nil || server != "example.com" || port != 443 || proto != "vless" {
		t.Fatalf("节点A 应返回 example.com:443/vless，得到 %s:%d/%s/%v", server, port, proto, err)
	}
	// Hy2 跳跃端口不是单个端口，取不到地址应报错（与 proxyAddrOf 一致）
	if _, _, _, err := a.core().NodeEndpoint(context.Background(), "节点B"); err == nil {
		t.Fatal("跳跃端口节点应报错")
	}
	if _, _, _, err := a.core().NodeEndpoint(context.Background(), "不存在"); err == nil {
		t.Fatal("不存在的节点应报错")
	}
}

func TestMihomoCoreTraffic(t *testing.T) {
	a := &App{trafficUp: 100, trafficDn: 200, speedUp: 10, speedDn: 20}
	snap, err := a.core().Traffic(context.Background())
	if err != nil {
		t.Fatalf("Traffic 失败：%v", err)
	}
	if snap.UpTotal != 100 || snap.DownTotal != 200 || snap.UpSpeed != 10 || snap.DownSpeed != 20 {
		t.Fatalf("快照不对：%+v", snap)
	}
}

func TestMihomoCoreConnections(t *testing.T) {
	a := &App{connList: []connEntry{
		{ID: "c1", Host: "example.com", Rule: "PROXY", Chains: "节点选择 → 节点A", Upload: 7, Download: 8, UpSpeed: 1, DownSpeed: 2, Duration: 30, Network: "tcp"},
	}}
	conns, err := a.core().Connections(context.Background())
	if err != nil {
		t.Fatalf("Connections 失败：%v", err)
	}
	if len(conns) != 1 {
		t.Fatalf("应返回 1 条连接，得到 %d", len(conns))
	}
	c := conns[0]
	if c.Host != "example.com" || len(c.Chains) != 2 || c.Chains[1] != "节点A" || c.Upload != 7 || c.Download != 8 {
		t.Fatalf("连接转换不对：%+v", c)
	}
	if c.StartedAt.IsZero() || time.Since(c.StartedAt) < 29*time.Second || time.Since(c.StartedAt) > 31*time.Second {
		t.Fatalf("StartedAt 应由 duration 反推约 30 秒前，得到 %v", c.StartedAt)
	}
}

func TestMihomoCoreLogs(t *testing.T) {
	dir := t.TempDir()
	_ = os.MkdirAll(filepath.Join(dir, "core"), 0755)
	logPath := filepath.Join(dir, "core", "core.log")
	content := "time=\"2026-12-22T11:00:00+08:00\" level=info msg=\"启动\"\n" +
		"time=\"2026-12-22T11:00:01+08:00\" level=warning msg=\"注意\"\n" +
		"time=\"2026-12-22T11:00:02+08:00\" level=error msg=\"出错\"\n"
	if err := os.WriteFile(logPath, []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
	a := &App{dataDir: dir}
	events, err := a.core().Logs(context.Background(), 0, "")
	if err != nil || len(events) != 3 {
		t.Fatalf("应读到 3 行日志，得到 %d/%v", len(events), err)
	}
	if events[0].Level != "info" || events[2].Level != "error" {
		t.Fatalf("级别解析不对：%+v", events)
	}
	if events[0].At.IsZero() {
		t.Fatal("日志时间应解析出来")
	}
	warns, err := a.core().Logs(context.Background(), 0, "warning")
	if err != nil || len(warns) != 1 || warns[0].Level != "warning" {
		t.Fatalf("按 warning 过滤应剩 1 行，得到 %d/%v", len(warns), err)
	}
	// 没有日志文件时报不支持，不编日志
	a2 := &App{dataDir: t.TempDir()}
	if _, err := a2.core().Logs(context.Background(), 0, ""); err != coreapi.ErrNotSupported {
		t.Fatalf("无日志文件应报 ErrNotSupported，得到 %v", err)
	}
}

func TestNodeFromMap(t *testing.T) {
	m := map[string]interface{}{
		"type": "vless", "name": "节点A", "server": "example.com", "port": 443,
		"uuid": "u", "tls": true, "servername": "example.com",
		"flow": "xtls-r-vision", "network": "tcp",
		"reality-opts": map[string]interface{}{"public-key": "pk", "short-id": "sid"},
	}
	n := nodeFromMap(m)
	if !coreapi.IsVlessReality(n) {
		t.Fatalf("VLESS+Reality 节点应判定适用：%+v", n)
	}
	if n.RealityPublicKey != "pk" || n.RealityShortID != "sid" || n.Port != 443 || n.Flow != "xtls-r-vision" {
		t.Fatalf("字段转换不对：%+v", n)
	}
	// 缺 short-id → 不适用
	m2 := map[string]interface{}{
		"type": "vless", "name": "节点B", "server": "example.com", "port": 443,
		"uuid": "u", "tls": true,
		"reality-opts": map[string]interface{}{"public-key": "pk"},
	}
	if coreapi.IsVlessReality(nodeFromMap(m2)) {
		t.Fatal("缺 short-id 应判定不适用")
	}
}

func TestParseBandwidth(t *testing.T) {
	cases := []struct {
		in   interface{}
		want int64
	}{
		{"100 Mbps", 12500000},  // 100 兆比特 = 12.5 MB/s
		{"100Mbps", 12500000},   // 无空格也认
		{"1.5 Gbps", 187500000}, // 小数也认
		{"10 MB/s", 10000000},   // 字节单位
		{"10 MB", 10000000},
		{"1024", 1024}, // 裸数字 = 字节/秒
		{"1 KiB", 1024},
		{"1 MiB", 1048576},
		{"1 Kbps", 125},
		{"1 kbps", 125},
		{"200 Mbps", 25000000},
		{int64(12345), 12345}, // 数字直取
		{12500000, 12500000},
		{float64(12500000), 12500000},
		{"", 0},
		{"abc", 0},
		{"100 XB/s", 0},      // 未知单位 → 0（缺字段）
		{"-5 Mbps", -625000}, // 负数原样返回，校验层拒掉
		{nil, 0},
	}
	for _, tc := range cases {
		if got := parseBandwidth(tc.in); got != tc.want {
			t.Errorf("parseBandwidth(%v) = %d, want %d", tc.in, got, tc.want)
		}
	}
}

func TestNodeFromMapHy2Bandwidth(t *testing.T) {
	m := map[string]interface{}{
		"type": "hysteria2", "name": "hy2", "server": "example.com", "port": 443,
		"password": "auth", "sni": "www.microsoft.com", "skip-cert-verify": true,
		"obfs": "salamander", "obfs-password": "psk-1234",
		"ports": "20000-50000", "hop-interval": "60s",
		"up": "100 Mbps", "down": "200 Mbps",
	}
	n := nodeFromMap(m)
	if n.UpBandwidthBps != 12500000 || n.DownBandwidthBps != 25000000 {
		t.Fatalf("Hy2 带宽 = %d/%d, want 12500000/25000000: %+v", n.UpBandwidthBps, n.DownBandwidthBps, n)
	}
	if n.HopPorts != "20000-50000" || n.HopIntervalSeconds != 60 {
		t.Fatalf("Hy2 跳跃字段丢了：%+v", n)
	}
	// 不填 up/down：带宽 0（不限），节点仍合法。
	m2 := map[string]interface{}{
		"type": "hysteria2", "name": "hy2b", "server": "example.com", "port": 443,
		"password": "auth",
	}
	n2 := nodeFromMap(m2)
	if n2.UpBandwidthBps != 0 || n2.DownBandwidthBps != 0 {
		t.Fatalf("缺带宽应为 0/0，得到 %d/%d", n2.UpBandwidthBps, n2.DownBandwidthBps)
	}
}

func TestNodeFromMapTTClientRandom(t *testing.T) {
	m := map[string]interface{}{
		"type": "trusttunnel", "name": "tt", "server": "example.com", "port": 443,
		"username": "u", "password": "p", "sni": "tt.example.test",
		"alpn": []interface{}{"h2"}, "client-random-auth-key": "00112233445566778899aabbccddeeff",
	}
	n := nodeFromMap(m)
	if n.ClientRandomAuthKey != "00112233445566778899aabbccddeeff" {
		t.Fatalf("client_random key = %q, want 00112233445566778899aabbccddeeff: %+v", n.ClientRandomAuthKey, n)
	}
	// snake_case 键也认。
	m2 := map[string]interface{}{
		"type": "trusttunnel", "name": "tt2", "server": "example.com", "port": 443,
		"username": "u", "password": "p", "sni": "tt.example.test",
		"client_random_auth_key": "aabbcc",
	}
	if n2 := nodeFromMap(m2); n2.ClientRandomAuthKey != "aabbcc" {
		t.Fatalf("snake_case key = %q, want aabbcc: %+v", n2.ClientRandomAuthKey, n2)
	}
	// 不填：空。
	m3 := map[string]interface{}{
		"type": "trusttunnel", "name": "tt3", "server": "example.com", "port": 443,
		"username": "u", "password": "p", "sni": "tt.example.test",
	}
	if n3 := nodeFromMap(m3); n3.ClientRandomAuthKey != "" {
		t.Fatalf("缺 key 应为空，得到 %q", n3.ClientRandomAuthKey)
	}
}
