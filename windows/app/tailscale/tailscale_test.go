package tailscale

import (
	"context"
	"errors"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
)

func TestValidate(t *testing.T) {
	if err := (Config{}).Validate(); err != nil {
		t.Fatalf("空配置应合法：%v", err)
	}
	if err := (Config{Hostname: "jcgo-win_1"}).Validate(); err == nil {
		t.Fatal("主机名含下划线应报错")
	}
	if err := (Config{Hostname: "jcgo-win.1"}).Validate(); err != nil {
		t.Fatalf("主机名里的点应合法：%v", err)
	}
	if err := (Config{ControlURL: "login.example.com"}).Validate(); err == nil {
		t.Fatal("control 地址没写 scheme 应报错")
	}
	if err := (Config{ControlURL: "https://headscale.example.com"}).Validate(); err != nil {
		t.Fatalf("https control 地址应合法：%v", err)
	}
	if err := (Config{AuthKey: "tskey-auth-abc def"}).Validate(); err == nil {
		t.Fatal("auth key 含空格应报错（多半复制多了空白）")
	}
}

// TestStartWithoutKeyOrState：没 key、没旧状态时 Start 必须立刻报
// ErrAuthKeyRequired，绝不能挂起等浏览器授权、绝不能假装连上。
// 这个测试不碰网络。
func TestStartWithoutKeyOrState(t *testing.T) {
	dir := t.TempDir()
	n := New(Config{Dir: dir, Hostname: "jcgo-test"})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	start := time.Now()
	err := n.Start(ctx)
	if !errors.Is(err, ErrAuthKeyRequired) {
		t.Fatalf("应报 ErrAuthKeyRequired，得到 %v", err)
	}
	if time.Since(start) > 5*time.Second {
		t.Fatalf("没 key 时 Start 应立刻失败，不应挂起等待，耗时 %v", time.Since(start))
	}
	// 没启动时状态必须是“未启动”、Connected 必须是 false。
	st := n.Status(ctx)
	if st.Connected {
		t.Fatal("没启动时 Connected 必须为 false")
	}
	if st.State != "未启动" {
		t.Fatalf("没启动时状态应为“未启动”，得到 %q", st.State)
	}
	if err := n.SetExitNode(ctx, "some-node", false); !errors.Is(err, ErrNotStarted) {
		t.Fatalf("没启动时设出口节点应报 ErrNotStarted，得到 %v", err)
	}
	if err := n.Logout(ctx); !errors.Is(err, ErrNotStarted) {
		t.Fatalf("没启动时登出应报 ErrNotStarted，得到 %v", err)
	}
	if _, err := n.Ping(ctx, "some-node"); !errors.Is(err, ErrNotStarted) {
		t.Fatalf("没启动时 ping 应报 ErrNotStarted，得到 %v", err)
	}
	if _, err := n.LookupIP(ctx, "some-node"); !errors.Is(err, ErrNotStarted) {
		t.Fatalf("没启动时 DNS 查询应报 ErrNotStarted，得到 %v", err)
	}
}

// TestStartWithFakeKeyDoesNotLeak：给一个假 key 启动，必然失败
// （沙箱连不上 control 或 key 无效），但失败的日志里绝不能出现 key 本身。
func TestStartWithFakeKeyDoesNotLeak(t *testing.T) {
	dir := t.TempDir()
	const fakeKey = "tskey-auth-FAKEKEY-DO-NOT-USE-1234567890"
	n := New(Config{Dir: dir, Hostname: "jcgo-test", AuthKey: fakeKey})
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	err := n.Start(ctx)
	if err == nil {
		n.Close()
		t.Fatal("假 key 启动应失败，却成功了")
	}
	t.Logf("假 key 启动失败（预期内）：%v", err)
	if strings.Contains(n.LogText(), fakeKey) {
		t.Fatal("日志里出现了 auth key 明文！必须脱敏")
	}
	if strings.Contains(err.Error(), fakeKey) {
		t.Fatal("错误信息里出现了 auth key 明文！必须脱敏")
	}
	n.Close()
}

// TestFromIPNStatus：状态映射——只有 Running + 有 IP 才算已连接。
func TestFromIPNStatus(t *testing.T) {
	running := &ipnstate.Status{
		BackendState: "Running",
		TailscaleIPs: nil, // Running 但还没拿到 IP：不算连上
	}
	if got := fromIPNStatus(running); got.Connected || got.State != "启动中" {
		t.Fatalf("Running 但没 IP 时应为“启动中”且未连接，得到 %+v", got)
	}
	ip := netip.MustParseAddr("100.64.0.1")
	peerIP := netip.MustParseAddr("100.64.0.2")
	connected := &ipnstate.Status{
		BackendState: "Running",
		TailscaleIPs: []netip.Addr{ip},
		Self:         &ipnstate.PeerStatus{HostName: "jcgo-windows", DNSName: "jcgo-windows.tail123.ts.net."},
		CurrentTailnet: &ipnstate.TailnetStatus{Name: "test.tail123.ts.net", MagicDNSSuffix: "tail123.ts.net"},
		ExitNodeStatus: &ipnstate.ExitNodeStatus{
			ID:           tailcfg.StableNodeID("node1"),
			Online:       true,
			TailscaleIPs: []netip.Prefix{netip.PrefixFrom(ip, 32)},
		},
		Peer: map[key.NodePublic]*ipnstate.PeerStatus{
			key.NodePublic{}: {
				ID: tailcfg.StableNodeID("node2"), HostName: "phone",
				DNSName: "phone.tail123.ts.net.", TailscaleIPs: []netip.Addr{peerIP}, Online: true,
			},
		},
	}
	got := fromIPNStatus(connected)
	if !got.Connected || got.State != "已连接" {
		t.Fatalf("Running + 有 IP 时应为已连接，得到 %+v", got)
	}
	if got.SelfIP != "100.64.0.1" || got.Hostname != "jcgo-windows" {
		t.Fatalf("自身信息映射不对：%+v", got)
	}
	if got.Tailnet != "test.tail123.ts.net" || got.DNSSuffix != "tail123.ts.net" {
		t.Fatalf("tailnet 信息映射不对：%+v", got)
	}
	if got.ExitNode != "100.64.0.1" || !got.ExitNodeOnline {
		t.Fatalf("出口节点映射不对：%+v", got)
	}
	if len(got.Peers) != 1 || got.Peers[0].Name != "phone" || got.Peers[0].DNSName != "phone.tail123.ts.net" || !got.Peers[0].Online {
		t.Fatalf("peers 映射不对：%+v", got.Peers)
	}
	for _, backend := range []string{"NeedsLogin", "NeedsMachineAuth"} {
		s := fromIPNStatus(&ipnstate.Status{BackendState: backend})
		if s.Connected || s.State != "需要登录" {
			t.Fatalf("后端状态 %s 应映射为“需要登录”且未连接，得到 %+v", backend, s)
		}
	}
	for _, tc := range []struct {
		backend string
		want    string
	}{
		{"Starting", "启动中"},
		{"Stopped", "已停止"},
		{"NoState", "未启动"},
	} {
		s := fromIPNStatus(&ipnstate.Status{BackendState: tc.backend})
		if s.Connected || s.State != tc.want {
			t.Fatalf("后端状态 %s 应映射为 %q，得到 %+v", tc.backend, tc.want, s)
		}
	}
}

// TestHasLoginState：状态文件存在才算有旧登录状态。
func TestHasLoginState(t *testing.T) {
	dir := t.TempDir()
	if HasLoginState(dir) {
		t.Fatal("空目录不应有登录状态")
	}
	if err := os.WriteFile(filepath.Join(dir, "tailscaled.state"), []byte("x"), 0o600); err != nil {
		t.Fatalf("写假状态文件失败：%v", err)
	}
	if !HasLoginState(dir) {
		t.Fatal("写了状态文件后应判定有登录状态")
	}
	empty := t.TempDir()
	if err := os.WriteFile(filepath.Join(empty, "tailscaled.state"), []byte{}, 0o600); err != nil {
		t.Fatalf("写空状态文件失败：%v", err)
	}
	if HasLoginState(empty) {
		t.Fatal("空状态文件不应算有登录状态")
	}
}
