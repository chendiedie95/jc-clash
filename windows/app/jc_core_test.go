// jc_core_test.go：自研核 Windows 同进程形态测试（2b 第 4 步）。
// 只用占位节点参数（结构合法、指向本机回环，永不拨真实服务器）：
// Start 只起 SOCKS5 监听 + 校验节点结构，不做 REALITY 握手。
// 真节点端到端在 jc-core 侧的 live 测试里验（api/live_step4_test.go）。
package main

import (
	"context"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	"miniclash/coreapi"
)

// placeholderNodeMap 结构合法的占位 VLESS+Reality 节点 map，
// 经 nodesFromProxyMaps（App 侧 §5.4 转换）进 JcCore。
func placeholderNodeMap(name string) map[string]interface{} {
	return map[string]interface{}{
		"type": "vless", "name": name, "server": "127.0.0.1", "port": 443,
		"uuid": "00000000-0000-0000-0000-000000000000", "tls": true,
		"servername": "example.com", "fingerprint": "chrome",
		"flow": "xtls-r-vision", "network": "tcp",
		// 32 个零字节的 RawURLEncoding（43 个 'A'）；short-id "00"。
		"reality-opts": map[string]interface{}{
			"public-key": strings.Repeat("A", 43), "short-id": "00",
		},
	}
}

func placeholderJcConfig(names ...string) coreapi.CoreConfig {
	maps := make([]interface{}, 0, len(names))
	for _, n := range names {
		maps = append(maps, placeholderNodeMap(n))
	}
	nodes := nodesFromProxyMaps(maps)
	return coreapi.CoreConfig{Nodes: nodes, SelectedNode: names[0], Mode: coreapi.ModeRule}
}

func TestJcCoreImplementsCore(t *testing.T) {
	jc := NewJcCore()
	if jc.Name() != "jc-core" {
		t.Fatalf("name = %q", jc.Name())
	}
	if jc.Version() == "" {
		t.Fatalf("version empty")
	}
	caps := jc.Capabilities()
	wantProtos := []string{"vless", "trojan", "ss", "vmess", "tuic", "anytls", "hysteria2", "trusttunnel"}
	if !caps.OutboundOnly || len(caps.Protocols) != len(wantProtos) {
		t.Fatalf("capabilities = %+v", caps)
	}
	for i, p := range wantProtos {
		if caps.Protocols[i] != p {
			t.Fatalf("capabilities = %+v", caps)
		}
	}
	if !caps.Traffic || !caps.Logs || !caps.SeamlessSwitch {
		t.Fatalf("capabilities = %+v, want traffic/logs/seamless", caps)
	}
	if jc.State() != coreapi.StateIdle {
		t.Fatalf("initial state = %q", jc.State())
	}
	if jc.SocksAddr() != "" {
		t.Fatalf("socks addr before start = %q", jc.SocksAddr())
	}
	if err := jc.Verify(context.Background()); err != nil {
		t.Fatalf("verify: %v", err)
	}
}

func TestJcCoreLifecycleLoopback(t *testing.T) {
	ctx := context.Background()
	jc := NewJcCore()
	cfg := placeholderJcConfig("占位节点", "占位节点二")
	if err := jc.Start(ctx, cfg); err != nil {
		t.Fatalf("start: %v", err)
	}
	if jc.State() != coreapi.StateRunning {
		t.Fatalf("state after start = %q", jc.State())
	}
	addr := jc.SocksAddr()
	if !strings.HasPrefix(addr, "127.0.0.1:") {
		t.Fatalf("socks addr = %q, want 127.0.0.1:PORT", addr)
	}
	if err := jc.Start(ctx, cfg); err == nil || !strings.Contains(err.Error(), "already running") {
		t.Fatalf("second start err = %v, want already running", err)
	}
	// 流量快照：启动后为零，但结构完整。
	snap, err := jc.Traffic(ctx)
	if err != nil {
		t.Fatalf("traffic: %v", err)
	}
	if snap.UpTotal != 0 || snap.DownTotal != 0 {
		t.Fatalf("traffic after start = %+v, want zeros", snap)
	}
	// 日志：至少有 target switched 一条。
	logs, err := jc.Logs(ctx, 10, "")
	if err != nil {
		t.Fatalf("logs: %v", err)
	}
	if len(logs) == 0 {
		t.Fatalf("logs empty after start")
	}
	// 节点端点。
	server, port, proto, err := jc.NodeEndpoint(ctx, "占位节点")
	if err != nil || server != "127.0.0.1" || port != 443 || proto != "vless" {
		t.Fatalf("endpoint = %q:%d %q err=%v", server, port, proto, err)
	}
	if _, _, _, err := jc.NodeEndpoint(ctx, "不存在"); err == nil {
		t.Fatalf("endpoint unknown node: want error")
	}
	// 同节点切换成功；切不存在的节点失败；切不适用节点报 not eligible。
	if err := jc.SelectNode(ctx, "占位节点二"); err != nil {
		t.Fatalf("select second node: %v", err)
	}
	if err := jc.SelectNode(ctx, "不存在"); err == nil {
		t.Fatalf("select unknown node: want error")
	}
	// TestDelay 走占位节点：拨号被拒，但必须返回结构完整的失败结果
	//（ms=-1、reason 非空），而不是挂起。
	res, _ := jc.TestDelay(ctx, "占位节点二", "https://www.microsoft.com/", 5*time.Second)
	if res.Ms != -1 || res.Reason == "" {
		t.Fatalf("testdelay = %+v, want ms=-1 with reason", res)
	}
	// 停机幂等。
	if err := jc.Stop(ctx); err != nil {
		t.Fatalf("stop: %v", err)
	}
	if err := jc.Stop(ctx); err != nil {
		t.Fatalf("second stop: %v", err)
	}
	if jc.State() != coreapi.StateIdle {
		t.Fatalf("state after stop = %q", jc.State())
	}
	if jc.SocksAddr() != "" {
		t.Fatalf("socks addr after stop = %q", jc.SocksAddr())
	}
}

func TestJcCoreStartRejectsIneligible(t *testing.T) {
	ctx := context.Background()
	jc := NewJcCore()
	// vmess alterId=1：本核只支持 alterId=0 的 AEAD，alterId>0 明确拒
	// （ErrNodeNotEligible）。注意：光给一个合法 UUID 的 vmess 节点
	// 不再能当“不适用”例子——2.5d 起合规 vmess 已支持。
	cfg := coreapi.CoreConfig{
		Nodes: []coreapi.Node{{Type: "vmess", Name: "n", Server: "127.0.0.1", Port: 443,
			UUID: "00000000-0000-0000-0000-000000000000", AlterID: 1}},
		SelectedNode: "n",
		Mode:         coreapi.ModeRule,
	}
	if err := jc.Start(ctx, cfg); err == nil || !strings.Contains(err.Error(), "not eligible") {
		t.Fatalf("start ineligible node err = %v, want not eligible", err)
	}
	if jc.State() != coreapi.StateIdle {
		t.Fatalf("state after failed start = %q", jc.State())
	}
}

// TestJcCoreSocksRefusesWithoutServer SOCKS5 入口接受连接、
// 出站拨号失败时回明确的失败应答（而不是挂起或接受后静默断开）。
func TestJcCoreSocksRefusesWithoutServer(t *testing.T) {
	ctx := context.Background()
	jc := NewJcCore()
	if err := jc.Start(ctx, placeholderJcConfig("占位节点")); err != nil {
		t.Fatalf("start: %v", err)
	}
	defer jc.Stop(ctx)
	start := time.Now()
	conn, err := net.DialTimeout("tcp", jc.SocksAddr(), 5*time.Second)
	if err != nil {
		t.Fatalf("dial socks entry: %v", err)
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(10 * time.Second))
	if _, err := conn.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		t.Fatalf("greeting write: %v", err)
	}
	rep := make([]byte, 2)
	if _, err := io.ReadFull(conn, rep); err != nil {
		t.Fatalf("greeting read: %v", err)
	}
	if rep[0] != 0x05 || rep[1] != 0x00 {
		t.Fatalf("greeting reply = %v", rep)
	}
	// CONNECT 到 127.0.0.1:1：出站须先与占位节点做 REALITY 握手，
	// 节点不在，拨号被拒——入口应在秒级回失败码。
	req := []byte{0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, 0, 1}
	if _, err := conn.Write(req); err != nil {
		t.Fatalf("connect write: %v", err)
	}
	hdr := make([]byte, 4)
	if _, err := io.ReadFull(conn, hdr); err != nil {
		t.Fatalf("connect reply: %v", err)
	}
	if hdr[1] == 0x00 {
		t.Fatalf("connect reply code = 0x00, want failure (no server)")
	}
	if d := time.Since(start); d > 10*time.Second {
		t.Fatalf("socks failure took %s, want fast failure", d.Round(time.Millisecond))
	}
	t.Logf("socks connect refused in %s with code 0x%02x", time.Since(start).Round(time.Millisecond), hdr[1])
}
