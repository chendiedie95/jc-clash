// jc_core_combo_test.go：自研核组合适配器测试（2b 第 5 步）。
//
// 只用占位节点参数（结构合法、指向本机回环，永不拨真实服务器）：
// 引擎 Start 只起 SOCKS5 监听 + 校验节点结构，不做 REALITY 握手；
// 前端用假实现（不 exec mihomo 二进制）；真节点端到端在 jc-core 侧
// 的 live 测试里验。
package main

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"miniclash/coreapi"
)

// fakeCore：组合适配器的假前端（Core 接口 + Proxies），
// 只记录调用、不碰进程与网络。
type fakeCore struct {
	startCalled  bool
	stopCalled   bool
	selectCalled []string
	setModeCalls []coreapi.Mode
	order        []string
	delayMs      int
	traffic      coreapi.TrafficSnapshot
	logs         []coreapi.LogEvent
	validateErr  error
}

func (f *fakeCore) Name() string    { return "mihomo" }
func (f *fakeCore) Version() string { return "v1.19.35" }
func (f *fakeCore) Capabilities() coreapi.Capabilities {
	return coreapi.Capabilities{OutboundOnly: false, Protocols: []string{"vless", "vmess"}, SeamlessSwitch: true, DelayViaCore: true, Traffic: true, Connections: true, Logs: true, HotSetMode: true}
}
func (f *fakeCore) Verify(ctx context.Context) error { return nil }
func (f *fakeCore) State() coreapi.State             { return coreapi.StateRunning }
func (f *fakeCore) Start(ctx context.Context, cfg coreapi.CoreConfig) error {
	f.startCalled = true
	f.order = append(f.order, "front-start")
	return nil
}
func (f *fakeCore) Stop(ctx context.Context) error {
	f.stopCalled = true
	f.order = append(f.order, "front-stop")
	return nil
}
func (f *fakeCore) ApplyConfig(ctx context.Context, cfg coreapi.CoreConfig) error { return nil }
func (f *fakeCore) Validate(ctx context.Context, cfg coreapi.CoreConfig) error {
	return f.validateErr
}
func (f *fakeCore) SelectNode(ctx context.Context, name string) error {
	f.selectCalled = append(f.selectCalled, name)
	return nil
}
func (f *fakeCore) SetMode(ctx context.Context, mode coreapi.Mode) error {
	f.setModeCalls = append(f.setModeCalls, mode)
	return nil
}
func (f *fakeCore) TestDelay(ctx context.Context, nodeName, testURL string, timeout time.Duration) (coreapi.DelayResult, error) {
	return coreapi.DelayResult{Ms: f.delayMs, Method: coreapi.DelayMethodConnect}, nil
}
func (f *fakeCore) NodeEndpoint(ctx context.Context, nodeName string) (string, int, string, error) {
	return "127.0.0.1", 443, "vless", nil
}
func (f *fakeCore) Traffic(ctx context.Context) (coreapi.TrafficSnapshot, error) {
	return f.traffic, nil
}
func (f *fakeCore) Connections(ctx context.Context) ([]coreapi.Connection, error) {
	return []coreapi.Connection{}, nil
}
func (f *fakeCore) Logs(ctx context.Context, n int, level string) ([]coreapi.LogEvent, error) {
	return f.logs, nil
}
func (f *fakeCore) Proxies(ctx context.Context) ([]string, string, error) {
	return []string{"a", "b"}, "a", nil
}

func TestReplaceSelectedWithSocks5(t *testing.T) {
	proxies := []interface{}{
		placeholderNodeMap("a"),
		placeholderNodeMap("b"),
		map[string]interface{}{"type": "vmess", "name": "c", "server": "127.0.0.1", "port": 443},
	}
	out := replaceSelectedWithSocks5(proxies, "b", 18080)
	if len(out) != 3 {
		t.Fatalf("len = %d", len(out))
	}
	got, ok := out[1].(map[string]interface{})
	if !ok || got["type"] != "socks5" || got["server"] != "127.0.0.1" || got["port"] != 18080 || got["name"] != "b" {
		t.Fatalf("replaced = %v", out[1])
	}
	for _, k := range []string{"uuid", "password", "reality-opts", "servername", "fingerprint"} {
		if _, has := got[k]; has {
			t.Fatalf("socks5 条目里不该有 %q: %v", k, got)
		}
	}
	// 其他节点不动，输入不改动。
	if m, _ := out[0].(map[string]interface{}); m["type"] != "vless" {
		t.Fatalf("节点 a 被改了: %v", out[0])
	}
	if m, _ := proxies[1].(map[string]interface{}); m["type"] != "vless" {
		t.Fatalf("输入被改动了")
	}
	// 没命中 / 端口非法时原样返回。
	if got := replaceSelectedWithSocks5(proxies, "不存在", 18080); got[1].(map[string]interface{})["type"] != "vless" {
		t.Fatalf("没命中时不该替换")
	}
	if got := replaceSelectedWithSocks5(proxies, "b", 0); got[1].(map[string]interface{})["type"] != "vless" {
		t.Fatalf("端口非法时不该替换")
	}
}

func TestReplaceSelectedInConfigYAML(t *testing.T) {
	yamlText := "mixed-port: 7890\nmode: rule\nproxies:\n" +
		"  - {type: vless, name: a, server: 127.0.0.1, port: 443, uuid: 00000000-0000-0000-0000-000000000000, tls: true}\n" +
		"  - {type: vmess, name: c, server: 127.0.0.1, port: 443}\n" +
		"proxy-groups:\n  - {name: PROXY, type: select, proxies: [a, c]}\n" +
		"rules:\n  - MATCH,PROXY\n"
	replaced, err := replaceSelectedInConfigYAML([]byte(yamlText), "a", 18080)
	if err != nil {
		t.Fatalf("replace: %v", err)
	}
	if err := checkSocks5Entry(replaced, "a", 18080); err != nil {
		t.Fatalf("check: %v\n%s", err, replaced)
	}
	// 敏感字段不进配置文件；其他顶层键与节点不动。
	if strings.Contains(string(replaced), "00000000-0000-0000-0000-000000000000") {
		t.Fatalf("替换后的配置里还有 uuid:\n%s", replaced)
	}
	if !strings.Contains(string(replaced), "mixed-port: 7890") || !strings.Contains(string(replaced), "MATCH,PROXY") {
		t.Fatalf("其他顶层键丢了:\n%s", replaced)
	}
	if !strings.Contains(string(replaced), "vmess") {
		t.Fatalf("其他节点丢了:\n%s", replaced)
	}
	// 端口不对时检查失败。
	if err := checkSocks5Entry(replaced, "a", 18081); err == nil {
		t.Fatalf("端口不对时检查该失败")
	}
	// 坏 YAML 返回错误，不写坏配置。
	if _, err := replaceSelectedInConfigYAML([]byte("proxies: [\n"), "a", 18080); err == nil {
		t.Fatalf("坏 YAML 该返回错误")
	}
}

func testComboApp(t *testing.T) *App {
	t.Helper()
	dir := t.TempDir()
	a := &App{dataDir: dir}
	a.state.CoreChoice = CoreChoiceJcCore
	a.state.SelectedNode = "a"
	a.state.Mode = "global"
	a.mixPort = 7890
	a.ctlPort = 9090
	a.secret = "test-secret"
	maps := []interface{}{placeholderNodeMap("a"), placeholderNodeMap("b")}
	a.proxyMaps = maps
	a.proxies = []string{"a", "b"}
	if err := os.MkdirAll(a.coreWorkDir(), 0755); err != nil {
		t.Fatalf("mkdir core: %v", err)
	}
	// 磁盘上的原生配置（组合启动时要把它重写成 socks5 条目）。
	native := "mixed-port: 7890\nmode: global\n" +
		"external-controller: 127.0.0.1:9090\n" +
		"proxies:\n" +
		"  - {type: vless, name: a, server: 127.0.0.1, port: 443, uuid: 00000000-0000-0000-0000-000000000000, tls: true, servername: example.com, flow: xtls-r-vision, reality-opts: {public-key: " + strings.Repeat("A", 43) + ", short-id: '00'}}\n" +
		"  - {type: vless, name: b, server: 127.0.0.1, port: 443, uuid: 00000000-0000-0000-0000-000000000000, tls: true, servername: example.com, flow: xtls-r-vision, reality-opts: {public-key: " + strings.Repeat("A", 43) + ", short-id: '00'}}\n" +
		"proxy-groups:\n  - {name: 节点选择, type: select, proxies: [a, b]}\n" +
		"rules:\n  - MATCH,节点选择\n"
	if err := os.WriteFile(filepath.Join(a.coreWorkDir(), "config.yaml"), []byte(native), 0600); err != nil {
		t.Fatalf("write config: %v", err)
	}
	return a
}

func TestActiveCoreFactory(t *testing.T) {
	a := testComboApp(t)
	if _, ok := a.activeCoreLocked().(*JcCoreCombo); !ok {
		t.Fatalf("自研核 + 适用节点该返回组合适配器，实际 %T", a.activeCoreLocked())
	}
	// 选中节点不适用 → 默认核心。
	a.state.SelectedNode = "c"
	a.proxyMaps = append(a.proxyMaps, map[string]interface{}{"type": "vmess", "name": "c", "server": "127.0.0.1", "port": 443})
	if _, ok := a.activeCoreLocked().(*MihomoCore); !ok {
		t.Fatalf("不适用节点该回落默认核心，实际 %T", a.activeCoreLocked())
	}
	// 选中“自动选择” → 默认核心。
	a.state.SelectedNode = autoGroupName
	if _, ok := a.activeCoreLocked().(*MihomoCore); !ok {
		t.Fatalf("自动选择该回落默认核心，实际 %T", a.activeCoreLocked())
	}
	// 选择是默认核心 → 默认核心。
	a.state.SelectedNode = "a"
	a.state.CoreChoice = CoreChoiceMihomo
	if _, ok := a.activeCoreLocked().(*MihomoCore); !ok {
		t.Fatalf("默认核心选择该返回默认核心，实际 %T", a.activeCoreLocked())
	}
}

func TestJcCoreComboStartStop(t *testing.T) {
	a := testComboApp(t)
	front := &fakeCore{
		delayMs: 123,
		traffic: coreapi.TrafficSnapshot{UpTotal: 10, DownTotal: 20},
		logs:    []coreapi.LogEvent{{At: time.Now(), Level: "info", Message: "front log"}},
	}
	combo := &JcCoreCombo{app: a, engine: NewJcCore(), front: front}
	cfg := placeholderJcConfig("a", "b")
	ctx := context.Background()
	if err := combo.Start(ctx, cfg); err != nil {
		t.Fatalf("Start: %v", err)
	}
	if combo.engine.State() != coreapi.StateRunning {
		t.Fatalf("引擎没在跑")
	}
	addr := combo.engine.SocksAddr()
	if addr == "" {
		t.Fatalf("SOCKS 入口地址为空")
	}
	if !front.startCalled {
		t.Fatalf("前端没启动")
	}
	if a.jcSocksPort <= 0 {
		t.Fatalf("jcSocksPort 没记下来")
	}
	// 磁盘配置已重写：选中节点是 socks5 条目，端口与入口一致；
	// 该条目里无 uuid（其他原生节点保留自己的参数，只换选中那一条）。
	data, err := os.ReadFile(filepath.Join(a.coreWorkDir(), "config.yaml"))
	if err != nil {
		t.Fatalf("read config: %v", err)
	}
	if err := checkSocks5Entry(data, "a", a.jcSocksPort); err != nil {
		t.Fatalf("磁盘配置检查失败: %v\n%s", err, data)
	}
	if n := strings.Count(string(data), "00000000-0000-0000-0000-000000000000"); n != 1 {
		t.Fatalf("磁盘配置里 uuid 该只剩另一节点的一份，实际 %d 份:\n%s", n, data)
	}
	// SelectNode：只切引擎目标，不调前端（前端的 PROXY 组恒定为 socks5 条目）。
	if err := combo.SelectNode(ctx, "b"); err != nil {
		t.Fatalf("SelectNode b: %v", err)
	}
	if len(front.selectCalled) != 0 {
		t.Fatalf("组合切节点不该调前端 SelectNode，实际 %v", front.selectCalled)
	}
	// “自动选择”与不适用节点 → ErrNodeNotEligible。
	if err := combo.SelectNode(ctx, autoGroupName); !errors.Is(err, coreapi.ErrNodeNotEligible) {
		t.Fatalf("自动选择该报 ErrNodeNotEligible，实际 %v", err)
	}
	if err := combo.SelectNode(ctx, "不存在"); err == nil {
		t.Fatalf("不存在的节点该报错")
	}
	// 测速/流量/日志走前端（+ 引擎日志合并）。
	res, err := combo.TestDelay(ctx, "b", "https://example.com/generate_204", 8*time.Second)
	if err != nil || res.Ms != 123 {
		t.Fatalf("TestDelay = %+v, %v", res, err)
	}
	snap, err := combo.Traffic(ctx)
	if err != nil || snap.UpTotal != 10 || snap.DownTotal != 20 {
		t.Fatalf("Traffic = %+v, %v", snap, err)
	}
	logs, err := combo.Logs(ctx, 0, "")
	if err != nil || len(logs) == 0 {
		t.Fatalf("Logs = %v, %v", logs, err)
	}
	foundFront := false
	for _, l := range logs {
		if l.Message == "front log" {
			foundFront = true
		}
	}
	if !foundFront {
		t.Fatalf("合并日志里没有前端日志: %v", logs)
	}
	// Stop：先停前端、再停引擎。
	if err := combo.Stop(ctx); err != nil {
		t.Fatalf("Stop: %v", err)
	}
	if !front.stopCalled || combo.engine.State() != coreapi.StateIdle {
		t.Fatalf("停不干净：front.stop=%v engine.state=%v", front.stopCalled, combo.engine.State())
	}
	if len(front.order) < 2 || front.order[0] != "front-start" || front.order[1] != "front-stop" {
		t.Fatalf("前端启停顺序不对: %v", front.order)
	}
	if combo.engine.SocksAddr() != "" || a.jcSocksPort != 0 {
		t.Fatalf("停了以后入口地址/端口该清零")
	}
	// Stop 幂等。
	if err := combo.Stop(ctx); err != nil {
		t.Fatalf("重复 Stop 该幂等，实际 %v", err)
	}
}

func TestJcCoreComboStartIneligible(t *testing.T) {
	a := testComboApp(t)
	front := &fakeCore{}
	combo := &JcCoreCombo{app: a, engine: NewJcCore(), front: front}
	// 选中 snell 节点：引擎守卫拒绝，前端不启动、引擎不跑。
	// 注意：vmess 不能再当“不适用”例子——2.5d 起 vmess AEAD（alterId=0）
	// 已支持，合规的 vmess 节点现在是 eligible；hysteria2 /
	// trusttunnel 也已于 2026-12-26 接入，空凭证的 Hy2 节点报的是
	// ErrInvalidConfig（结构错误）而不是 ErrNodeNotEligible；
	// 用 snell（本核不支持的类型）当反例。
	maps := []interface{}{
		map[string]interface{}{"type": "snell", "name": "c", "server": "127.0.0.1", "port": 443},
	}
	cfg := coreapi.CoreConfig{Nodes: nodesFromProxyMaps(maps), SelectedNode: "c", Mode: coreapi.ModeRule}
	if err := combo.Start(context.Background(), cfg); !errors.Is(err, coreapi.ErrNodeNotEligible) {
		t.Fatalf("不适用节点启动该报 ErrNodeNotEligible，实际 %v", err)
	}
	if front.startCalled {
		t.Fatalf("引擎拒绝后前端不该启动")
	}
	if combo.engine.State() == coreapi.StateRunning {
		t.Fatalf("引擎不该在跑")
	}
}

func TestWriteCoreConfigSocks5(t *testing.T) {
	a := testComboApp(t)
	a.jcSocksPort = 18080
	// writeCoreConfig 走全局模式（不碰地理库、不调 mihomo -t 的完整规则校验；
	// 即使校验环境缺二进制也会退回保底规则，不影响 socks5 替换的断言）。
	if err := a.writeCoreConfig(a.proxyMaps, a.proxies); err != nil {
		t.Fatalf("writeCoreConfig: %v", err)
	}
	data, err := os.ReadFile(filepath.Join(a.coreWorkDir(), "config.yaml"))
	if err != nil {
		t.Fatalf("read config: %v", err)
	}
	if err := checkSocks5Entry(data, "a", 18080); err != nil {
		t.Fatalf("重写配置检查失败: %v\n%s", err, data)
	}
	// 选中条目里无 uuid；另一节点保留原生条目（uuid 剩一份）。
	if n := strings.Count(string(data), "00000000-0000-0000-0000-000000000000"); n != 1 {
		t.Fatalf("重写配置里 uuid 该只剩另一节点的一份，实际 %d 份:\n%s", n, data)
	}
	// 停了（端口为 0）再写 → 原生条目回来。
	a.jcSocksPort = 0
	if err := a.writeCoreConfig(a.proxyMaps, a.proxies); err != nil {
		t.Fatalf("writeCoreConfig: %v", err)
	}
	data, _ = os.ReadFile(filepath.Join(a.coreWorkDir(), "config.yaml"))
	if !strings.Contains(string(data), "00000000-0000-0000-0000-000000000000") {
		t.Fatalf("停了以后该写回原生条目:\n%s", data)
	}
}
