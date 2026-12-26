package main

import (
	"encoding/base64"
	"encoding/json"
	"io"
	"log"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestMain(m *testing.M) {
	// 解析器跳过节点时会记日志；测试进程不走 main()，logger 还是 nil，先指到丢弃处。
	logger = log.New(io.Discard, "", 0)
	os.Exit(m.Run())
}

// ================= 音效（sound.go） =================

type fakeSoundPlayer struct {
	mu        sync.Mutex
	mutedFlag bool
	playErr   error
	calls     chan []byte
}

func (f *fakeSoundPlayer) play(mp3 []byte) error {
	f.mu.Lock()
	err := f.playErr
	f.mu.Unlock()
	if f.calls != nil {
		f.calls <- mp3
	}
	return err
}

func (f *fakeSoundPlayer) muted() bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.mutedFlag
}

func (f *fakeSoundPlayer) setMuted(v bool) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.mutedFlag = v
}

func (f *fakeSoundPlayer) setPlayErr(err error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.playErr = err
}

func TestSoundShouldPlay(t *testing.T) {
	if !soundShouldPlay(false, false) {
		t.Error("开关开着、没静音时应播")
	}
	if soundShouldPlay(true, false) {
		t.Error("音效开关关了不应播")
	}
	if soundShouldPlay(false, true) {
		t.Error("系统静音时不应播")
	}
	if soundShouldPlay(true, true) {
		t.Error("开关关了且静音时不应播")
	}
}

func TestSoundDataFor(t *testing.T) {
	if len(soundOnMP3) == 0 || len(soundOffMP3) == 0 {
		t.Fatal("内嵌的音效是空的")
	}
	if string(soundDataFor(true)) == string(soundDataFor(false)) {
		t.Error("开音和关音应是不同音频")
	}
	// 内嵌音频与源文件一致（只打进去，不改内容）
	on, _ := os.ReadFile("sounds/toggle_on.mp3")
	off, _ := os.ReadFile("sounds/toggle_off.mp3")
	if string(soundDataFor(true)) != string(on) {
		t.Error("开音与源文件不一致")
	}
	if string(soundDataFor(false)) != string(off) {
		t.Error("关音与源文件不一致")
	}
}

func TestPlayToggleSound(t *testing.T) {
	old := soundPlayerImpl
	defer func() { soundPlayerImpl = old }()

	// 开播开音、关播关音
	fake := &fakeSoundPlayer{calls: make(chan []byte, 2)}
	soundPlayerImpl = fake
	a := &App{}
	a.playToggleSound(true)
	select {
	case got := <-fake.calls:
		if string(got) != string(soundOnMP3) {
			t.Error("开代理应播开音")
		}
	case <-time.After(2 * time.Second):
		t.Error("开代理没播音")
	}
	a.playToggleSound(false)
	select {
	case got := <-fake.calls:
		if string(got) != string(soundOffMP3) {
			t.Error("关代理应播关音")
		}
	case <-time.After(2 * time.Second):
		t.Error("关代理没播音")
	}

	// 音效开关关了不播
	a.state.SoundOff = true
	a.playToggleSound(true)
	select {
	case <-fake.calls:
		t.Error("音效开关关了还播了")
	case <-time.After(200 * time.Millisecond):
	}
	a.state.SoundOff = false

	// 系统静音不播
	fake.setMuted(true)
	a.playToggleSound(true)
	select {
	case <-fake.calls:
		t.Error("系统静音还播了")
	case <-time.After(200 * time.Millisecond):
	}
	fake.setMuted(false)

	// 播失败（解码失败等）不影响开关：不抛异常、不卡住
	fake.setPlayErr(errTestSoundFail)
	done := make(chan struct{})
	go func() {
		a.playToggleSound(true)
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Error("播失败时 playToggleSound 卡住了")
	}
	// 失败的播放也不应调到 fake 的 calls（play 被调了但返回错误——calls 照样会收到，
	// 这里只确认 playToggleSound 本身返回了，不验证内部调用）
}

var errTestSoundFail = &testSoundError{}

type testSoundError struct{}

func (e *testSoundError) Error() string { return "测试用播放失败" }

// ================= 分流规则（routing_rules.go） =================

func TestRulesFor(t *testing.T) {
	full := rulesFor("rule", true, true)
	if len(full) != 5 || full[1] != "GEOSITE,category-ads-all,REJECT" {
		t.Errorf("懒人规则+广告开应是完整规则（广告第二条），得 %v", full)
	}
	if full[0] != "GEOSITE,PRIVATE,DIRECT" || full[2] != "GEOSITE,CN,DIRECT" || full[3] != "GEOIP,CN,DIRECT,no-resolve" || full[4] != "MATCH,"+groupName {
		t.Errorf("懒人规则顺序不对：%v", full)
	}
	noAds := rulesFor("rule", true, false)
	if len(noAds) != 4 {
		t.Errorf("懒人规则+广告关应是 4 条，得 %v", noAds)
	}
	for _, r := range noAds {
		if strings.Contains(r, "ADS") {
			t.Errorf("广告关了还有拦截规则：%v", noAds)
		}
	}
	if got := rulesFor("rule", false, true); len(got) != 1 || got[0] != "MATCH,"+groupName {
		t.Errorf("Geo 缺失应退回保底规则，得 %v", got)
	}
	if got := rulesFor("global", true, true); len(got) != 1 {
		t.Errorf("全局代理应是保底规则，得 %v", got)
	}
	if got := rulesFor("direct", true, true); len(got) != 1 {
		t.Errorf("全局直连应是保底规则，得 %v", got)
	}
	if got := rulesFor("badmode", true, true); len(got) != 5 {
		t.Errorf("非法模式应回落懒人规则，得 %v", got)
	}
	if normalizeMode("") != "rule" || normalizeMode("global") != "global" {
		t.Error("normalizeMode 回落不对")
	}
	if modeLabel("rule") != "懒人规则" || modeLabel("global") != "全局代理" || modeLabel("direct") != "全局直连" {
		t.Error("modeLabel 不对")
	}
	if !strings.Contains(modeDescribe("rule"), "广告拦截") {
		t.Error("懒人规则说明应提到广告拦截")
	}
}

// ================= 协议筛选（protocol_filter.go） =================

func TestProtoLabelFor(t *testing.T) {
	cases := map[string]string{
		"vless": "VLESS", "hysteria2": "Hy2", "ss": "SS", "shadowsocks": "SS",
		"trojan": "Trojan", "tuic": "TUIC", "socks5": "SOCKS5", "socks": "SOCKS5",
		"http": "HTTP", "vmess": "VMess", "": "其他", "trusttunnel": "TT", "anytls": "AnyTLS",
	}
	for in, want := range cases {
		if got := protoLabelFor(in); got != want {
			t.Errorf("protoLabelFor(%q)=%q，应为 %q", in, got, want)
		}
	}
}

func TestProxyTypes(t *testing.T) {
	// 节点名 → 协议徽章文案（界面在节点卡片上画徽章用；胶囊撤掉后这份数据还在用）。
	proxies := []interface{}{
		map[string]interface{}{"name": "A", "type": "vless"},
		map[string]interface{}{"name": "B", "type": "hysteria2"},
		map[string]interface{}{"name": "C", "type": "vmess"},
		map[string]interface{}{"name": "", "type": "ss"},
		"不是 map",
	}
	got := proxyTypes(proxies)
	if got["A"] != "VLESS" || got["B"] != "Hy2" || got["C"] != "VMess" {
		t.Errorf("proxyTypes=%v，徽章文案不对", got)
	}
	if len(got) != 3 {
		t.Errorf("proxyTypes 应只有 3 条（空名/非 map 跳过），得 %v", got)
	}
}

// ================= 协议解析（TT/VMess/AnyTLS，v2.3.1） =================

func TestParseYAMLTrustTunnel(t *testing.T) {
	// 按真 TT 订阅的格式（server/port/username/password/sni/udp）
	yamlData := []byte(`proxies:
  - name: "新加坡 TT"
    type: trusttunnel
    server: tt-singapore.example.com
    port: 9443
    username: tt-test
    password: testpass123
    sni: tt-singapore.example.com
    udp: true
  - name: "Hax TT"
    type: trusttunnel
    server: tt-hax.example.com
    port: 8443
    username: tt-test2
    password: testpass456
    sni: tt-hax.example.com
    udp: true
`)
	proxies, names, err := parseYAMLProxies(yamlData)
	if err != nil {
		t.Fatalf("TT 订阅解析失败: %v", err)
	}
	if len(names) != 2 || names[0] != "新加坡 TT" || names[1] != "Hax TT" {
		t.Fatalf("TT 节点名不对：%v", names)
	}
	m := proxies[0].(map[string]interface{})
	if m["type"] != "trusttunnel" || m["server"] != "tt-singapore.example.com" ||
		m["username"] != "tt-test" || m["password"] != "testpass123" ||
		m["sni"] != "tt-singapore.example.com" || m["udp"] != true {
		t.Errorf("TT 节点字段透传不对：%v", m)
	}
	if p, err := toInt(m["port"]); err != nil || p != 9443 {
		t.Errorf("TT 端口不对：%v", m["port"])
	}
	// 缺密码的 TT 节点跳过；全缺时整体报错
	bad := []byte(`proxies:
  - name: "坏 TT"
    type: trusttunnel
    server: tt-bad.example.com
    port: 9443
    username: tt-test
`)
	if _, _, err := parseYAMLProxies(bad); err == nil {
		t.Error("缺 password 的 TT 节点应被跳过、整体报错")
	}
}

func TestParseYAMLVMess(t *testing.T) {
	yamlData := []byte(`proxies:
  - name: "VMess TCP"
    type: vmess
    server: vmess.example.com
    port: 443
    uuid: 353f644d-de84-4402-a4e5-b761aaef3a25
    alterId: 0
    cipher: auto
  - name: "VMess WS"
    type: vmess
    server: vmess-ws.example.com
    port: 443
    uuid: 353f644d-de84-4402-a4e5-b761aaef3a25
    alterId: 0
    cipher: auto
    tls: true
    servername: vmess-ws.example.com
    network: ws
    ws-opts:
      path: /ws
      headers:
        Host: vmess-ws.example.com
  - name: "VMess gRPC"
    type: vmess
    server: vmess-grpc.example.com
    port: 443
    uuid: 353f644d-de84-4402-a4e5-b761aaef3a25
    alterId: 0
    cipher: auto
    tls: true
    network: grpc
    grpc-opts:
      grpc-service-name: vmess-grpc
`)
	proxies, names, err := parseYAMLProxies(yamlData)
	if err != nil {
		t.Fatalf("VMess 订阅解析失败: %v", err)
	}
	if len(names) != 3 {
		t.Fatalf("VMess 应有 3 个节点，得 %v", names)
	}
	ws := proxies[1].(map[string]interface{})
	if ws["network"] != "ws" {
		t.Errorf("WS 节点 network 不对：%v", ws)
	}
	if _, ok := ws["ws-opts"]; !ok {
		t.Errorf("WS 节点 ws-opts 丢了：%v", ws)
	}
	grpc := proxies[2].(map[string]interface{})
	if grpc["network"] != "grpc" {
		t.Errorf("gRPC 节点 network 不对：%v", grpc)
	}
	if _, ok := grpc["grpc-opts"]; !ok {
		t.Errorf("gRPC 节点 grpc-opts 丢了：%v", grpc)
	}
	// 缺 uuid 的 VMess 节点跳过；id 当 uuid 的认过来
	mixed := []byte(`proxies:
  - name: "坏 VMess"
    type: vmess
    server: vmess-bad.example.com
    port: 443
  - name: "id 当 uuid"
    type: vmess
    server: vmess-id.example.com
    port: 443
    id: 353f644d-de84-4402-a4e5-b761aaef3a25
`)
	proxies, names, err = parseYAMLProxies(mixed)
	if err != nil {
		t.Fatalf("混着坏节点的 VMess 订阅应只留好的，得错 %v", err)
	}
	if len(names) != 1 || names[0] != "id 当 uuid" {
		t.Fatalf("应只留 id 当 uuid 的节点，得 %v", names)
	}
	if proxies[0].(map[string]interface{})["uuid"] != "353f644d-de84-4402-a4e5-b761aaef3a25" {
		t.Errorf("id 没转成 uuid：%v", proxies[0])
	}
}

func TestParseYAMLAnyTLS(t *testing.T) {
	yamlData := []byte(`proxies:
  - name: "AnyTLS 节点"
    type: anytls
    server: anytls.example.com
    port: 443
    password: anytls-pass
    sni: anytls.example.com
    alpn: [h2, http/1.1]
    skip-cert-verify: false
`)
	proxies, names, err := parseYAMLProxies(yamlData)
	if err != nil {
		t.Fatalf("AnyTLS 订阅解析失败: %v", err)
	}
	if len(names) != 1 {
		t.Fatalf("AnyTLS 应有 1 个节点，得 %v", names)
	}
	m := proxies[0].(map[string]interface{})
	if m["type"] != "anytls" || m["password"] != "anytls-pass" || m["sni"] != "anytls.example.com" {
		t.Errorf("AnyTLS 节点字段透传不对：%v", m)
	}
	if _, ok := m["alpn"]; !ok {
		t.Errorf("AnyTLS alpn 丢了：%v", m)
	}
	bad := []byte(`proxies:
  - name: "坏 AnyTLS"
    type: anytls
    server: anytls-bad.example.com
    port: 443
`)
	if _, _, err := parseYAMLProxies(bad); err == nil {
		t.Error("缺 password 的 AnyTLS 节点应被跳过、整体报错")
	}
}

func TestParseAnytlsURI(t *testing.T) {
	m, err := parseProxyURI("anytls://pass123@any.example.com:443?sni=sni.example.com&alpn=h2,http/1.1&insecure=1#我的节点")
	if err != nil {
		t.Fatalf("anytls 链接解析失败: %v", err)
	}
	if m["type"] != "anytls" || m["server"] != "any.example.com" || m["password"] != "pass123" || m["name"] != "我的节点" {
		t.Errorf("anytls 链接字段不对：%v", m)
	}
	if m["sni"] != "sni.example.com" || m["skip-cert-verify"] != true {
		t.Errorf("anytls sni/insecure 不对：%v", m)
	}
	if alpn, ok := m["alpn"].([]string); !ok || len(alpn) != 2 || alpn[0] != "h2" {
		t.Errorf("anytls alpn 不对：%v", m["alpn"])
	}
	// 密码放在 userinfo 用户名位置的也认
	m2, err := parseProxyURI("anytls://onlypass@any2.example.com:8443#节点2")
	if err != nil || m2["password"] != "onlypass" {
		t.Errorf("密码在用户名位置的 anytls 链接不对：%v/%v", m2, err)
	}
	if _, err := parseProxyURI("anytls://any3.example.com:443#节点3"); err == nil {
		t.Error("缺密码的 anytls 链接应报错")
	}
}

func TestParseVmessURI(t *testing.T) {
	mk := func(net, path string) string {
		v := map[string]interface{}{
			"ps": "VMess 链接", "add": "vmess.example.com", "port": 443,
			"id": "353f644d-de84-4402-a4e5-b761aaef3a25", "aid": 0, "scy": "auto",
			"net": net, "host": "vmess.example.com", "path": path, "tls": "tls",
			"sni": "vmess.example.com", "alpn": "h2,http/1.1",
		}
		b, _ := json.Marshal(v)
		return "vmess://" + base64.RawURLEncoding.EncodeToString(b)
	}
	m, err := parseProxyURI(mk("ws", "/ws"))
	if err != nil {
		t.Fatalf("vmess ws 链接解析失败: %v", err)
	}
	if m["type"] != "vmess" || m["uuid"] != "353f644d-de84-4402-a4e5-b761aaef3a25" || m["network"] != "ws" {
		t.Errorf("vmess ws 链接字段不对：%v", m)
	}
	if _, ok := m["ws-opts"]; !ok {
		t.Errorf("vmess ws-opts 丢了：%v", m)
	}
	m, err = parseProxyURI(mk("grpc", "vmess-grpc"))
	if err != nil {
		t.Fatalf("vmess grpc 链接解析失败: %v", err)
	}
	if m["network"] != "grpc" {
		t.Errorf("vmess grpc network 不对：%v", m)
	}
	if _, ok := m["grpc-opts"]; !ok {
		t.Errorf("vmess grpc-opts 丢了：%v", m)
	}
	// url.Parse 在测试里也要能用（parseAnytlsURI 的入参类型）
	if _, err := url.Parse("anytls://pass123@any.example.com:443"); err != nil {
		t.Errorf("url.Parse 不该失败：%v", err)
	}
}

func TestDefaultSelectedNode(t *testing.T) {
	if got, err := defaultSelectedNode("B", []string{"A", "B"}); err != nil || got != "B" {
		t.Errorf("当前选中在列表里应留着，得 %q/%v", got, err)
	}
	if got, err := defaultSelectedNode("", []string{"A", "B"}); err != nil || got != "A" {
		t.Errorf("没选中应取第一个，得 %q/%v", got, err)
	}
	if got, err := defaultSelectedNode("旧节点", []string{"A", "B"}); err != nil || got != "A" {
		t.Errorf("旧选中不在列表里应取第一个，得 %q/%v", got, err)
	}
	if _, err := defaultSelectedNode("", nil); err == nil || !strings.Contains(err.Error(), "这个订阅里没有可用的节点") {
		t.Errorf("空节点应报“这个订阅里没有可用的节点”，得 %v", err)
	}
}

// ================= 稳定性记录（B1）与断线切备（A1） =================

func TestAvailability7d(t *testing.T) {
	now := time.Now()
	today := now.Format("2006-01-02")
	yesterday := now.AddDate(0, 0, -1).Format("2006-01-02")
	old := now.AddDate(0, 0, -8).Format("2006-01-02")
	days := map[string]stabilityDay{
		today:     {OK: 6, Fail: 1},
		yesterday: {OK: 3, Fail: 0},
		old:       {OK: 100, Fail: 0}, // 窗口外，不算
	}
	rate, has := availability7d(days, now)
	if !has || rate < 0.899 || rate > 0.901 {
		t.Errorf("近 7 天可用率应为 0.9（9 次里通 9？不，(6+3)/(6+1+3)=0.9），得 %v/%v", rate, has)
	}
	if _, has := availability7d(nil, now); has {
		t.Error("没数据时应 has=false")
	}
	if _, has := availability7d(map[string]stabilityDay{old: {OK: 5}}, now); has {
		t.Error("只有 7 天外的数据时应 has=false")
	}
}

func TestRecordStability(t *testing.T) {
	a := &App{dataDir: t.TempDir()}
	a.recordStability("节点A", 120)
	a.recordStability("节点A", -1)
	a.recordStability("节点A", 100)
	rate, has := a.stability7d("节点A")
	if !has || rate < 0.66 || rate > 0.67 {
		t.Errorf("节点A 可用率应约 0.667，得 %v/%v", rate, has)
	}
	if _, has := a.stability7d("没测过的节点"); has {
		t.Error("没测过的节点不应显示可用率")
	}
	// 策略组不记
	a.recordStability(autoGroupName, 50)
	if _, has := a.stability7d(autoGroupName); has {
		t.Error("策略组不应记稳定性")
	}
}

func TestPickBestNodeForTest(t *testing.T) {
	delays := map[string]int{"A": 100, "B": 50, "C": -1}
	if got := pickBestNodeForTest(delays, []string{"A", "B", "C"}, "X", "A"); got != "B" {
		t.Errorf("应挑延迟最低的非手动节点 B，得 %q", got)
	}
	if got := pickBestNodeForTest(delays, []string{"A", "B"}, "X", "B"); got != "A" {
		t.Errorf("手动节点 B 最后才考虑，应挑 A，得 %q", got)
	}
	if got := pickBestNodeForTest(map[string]int{"A": -1, "B": 50}, []string{"A", "B"}, "X", "B"); got != "B" {
		t.Errorf("只有手动节点能用时应切回它，得 %q", got)
	}
	if got := pickBestNodeForTest(map[string]int{"A": -1, "B": -1}, []string{"A", "B"}, "X", "B"); got != "" {
		t.Errorf("都不通时不应切，得 %q", got)
	}
	if got := pickBestNodeForTest(delays, []string{"A", "B"}, "B", "A"); got != "A" {
		t.Errorf("当前节点要排除在外，得 %q", got)
	}
}

// ================= 订阅提醒（A2）与订阅失败提醒（B5） =================

func TestSubAlertCheck(t *testing.T) {
	now := time.Now().Unix()
	// 到期 2 天后 → 提醒；5 天后 → 不提醒；已到期 → 提醒
	if ok, _ := subAlertCheck(&subUserInfo{Expire: now + 2*86400}, now); !ok {
		t.Error("2 天后到期应提醒")
	}
	if ok, _ := subAlertCheck(&subUserInfo{Expire: now + 5*86400}, now); ok {
		t.Error("5 天后到期不应提醒")
	}
	if ok, _ := subAlertCheck(&subUserInfo{Expire: now - 100}, now); !ok {
		t.Error("已到期应提醒")
	}
	// 流量：总量 100GB，用了 95GB → 剩 5% 提醒；用了 50GB → 不提醒
	if _, low := subAlertCheck(&subUserInfo{Total: 100 << 30, Upload: 95 << 30}, now); !low {
		t.Error("剩余 5% 应提醒")
	}
	if _, low := subAlertCheck(&subUserInfo{Total: 100 << 30, Upload: 50 << 30}, now); low {
		t.Error("剩余 50% 不应提醒")
	}
	// 没有 userinfo / 没有总量 → 不提醒
	if e, l := subAlertCheck(nil, now); e || l {
		t.Error("没有 userinfo 不应提醒")
	}
	if _, low := subAlertCheck(&subUserInfo{Expire: 0, Total: 0}, now); low {
		t.Error("没有总量不应报流量提醒")
	}
}

func TestSubFailShort(t *testing.T) {
	if got := subFailShort("订阅地址返回 HTTP 401"); got != "账号验证失败（401）" {
		t.Errorf("401 缩写不对：%q", got)
	}
	if got := subFailShort("订阅地址返回 HTTP 404"); got != "订阅地址不存在（404）" {
		t.Errorf("404 缩写不对：%q", got)
	}
	if got := subFailShort("拉取超时 timeout"); got != "拉取超时" {
		t.Errorf("超时缩写不对：%q", got)
	}
	if got := subFailShort("订阅里没有可用的节点（跳过 2 个）"); got != "订阅里没有可用节点" {
		t.Errorf("空节点缩写不对：%q", got)
	}
	long := strings.Repeat("x", 100)
	if got := subFailShort(long); len([]rune(got)) != 41 {
		t.Errorf("长原因应截到 40 字 + …，得 %q", got)
	}
}

func TestSubFailNotifyDue(t *testing.T) {
	if !subFailNotifyDue(nil, "https://x/sub", "2026-12-21") {
		t.Error("没记过应报")
	}
	m := map[string]string{"https://x/sub": "2026-12-21"}
	if subFailNotifyDue(m, "https://x/sub", "2026-12-21") {
		t.Error("同一天同一订阅不应重复报")
	}
	if !subFailNotifyDue(m, "https://x/sub", "2026-12-22") {
		t.Error("第二天应再报")
	}
}

// ================= 按节点流量（A3） =================

func TestNodeOfChains(t *testing.T) {
	known := map[string]bool{"节点A": true, "节点B": true}
	if got := nodeOfChains([]string{"节点选择", "节点A"}, known); got != "节点A" {
		t.Errorf("应取最后一个已知节点，得 %q", got)
	}
	if got := nodeOfChains([]string{"DIRECT"}, known); got != "" {
		t.Errorf("直连不应归到节点，得 %q", got)
	}
	if got := nodeOfChains([]string{"自动选择", "节点B"}, known); got != "节点B" {
		t.Errorf("策略组名要跳过、取后面的节点，得 %q", got)
	}
	if got := nodeOfChains(nil, known); got != "" {
		t.Errorf("空 chains 得 %q", got)
	}
}

func TestAccumulateNodeTraffic(t *testing.T) {
	seen := map[string]nodeConnSeen{}
	// 第一轮：两个新连接
	deltas, seen := accumulateNodeTraffic(seen, []nodeConnSnap{
		{ID: "c1", Node: "节点A", Up: 100, Down: 1000},
		{ID: "c2", Node: "节点B", Up: 50, Down: 500},
	})
	if deltas["节点A"].Down != 1000 || deltas["节点B"].Up != 50 {
		t.Errorf("新连接增量不对：%v", deltas)
	}
	// 第二轮：c1 涨了，c2 没了（关闭），c3 新来
	deltas, seen = accumulateNodeTraffic(seen, []nodeConnSnap{
		{ID: "c1", Node: "节点A", Up: 150, Down: 1500},
		{ID: "c3", Node: "节点A", Up: 10, Down: 20},
	})
	if deltas["节点A"].Up != 60 || deltas["节点A"].Down != 520 {
		t.Errorf("增量应为 c1 的 50/500 + c3 的 10/20，得 %v", deltas["节点A"])
	}
	if _, ok := seen["c2"]; ok {
		t.Error("已关闭的连接应从 seen 里清掉")
	}
	// 第三轮：空快照（连接全关），增量为空
	deltas, _ = accumulateNodeTraffic(seen, nil)
	if len(deltas) != 0 {
		t.Errorf("空快照不应有增量，得 %v", deltas)
	}
}

// ================= 分应用分流（B2）与游戏加速（B4） =================

func TestAppRouteRule(t *testing.T) {
	if got := appRouteRule(AppRoute{App: `C:\Program Files\X\chrome.exe`, Node: "云悠"}); got != `PROCESS-PATH,C:\Program Files\X\chrome.exe,云悠` {
		t.Errorf("全路径应用应用 PROCESS-PATH，得 %q", got)
	}
	if got := appRouteRule(AppRoute{App: "chrome.exe", Node: "云悠"}); got != "PROCESS-NAME,chrome.exe,云悠" {
		t.Errorf("进程名应用 PROCESS-NAME，得 %q", got)
	}
}

func TestValidAppRoute(t *testing.T) {
	known := map[string]bool{"云悠": true}
	if err := validAppRoute(AppRoute{App: "", Node: "云悠"}, known); err == nil {
		t.Error("应用为空应报错")
	}
	if err := validAppRoute(AppRoute{App: "chrome.exe", Node: "没有的节点"}, known); err == nil {
		t.Error("节点不在订阅里应报错")
	}
	if err := validAppRoute(AppRoute{App: "chrome.exe", Node: "云悠"}, known); err != nil {
		t.Errorf("合法的分流不应报错：%v", err)
	}
}

func TestPickFastestNode(t *testing.T) {
	if got := pickFastestNode(map[string]int{"A": 100, "B": 50, "C": -1}, []string{"A", "B", "C"}); got != "B" {
		t.Errorf("应挑延迟最低的 B，得 %q", got)
	}
	if got := pickFastestNode(map[string]int{"A": -1, "B": -1}, []string{"A", "B"}); got != "" {
		t.Errorf("都不通时应返回空，得 %q", got)
	}
	if got := pickFastestNode(nil, []string{"A"}); got != "" {
		t.Errorf("没数据时应返回空，得 %q", got)
	}
}

// ================= 配置备份（B3） =================

func TestBackupRoundTrip(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir}
	a.state = AppState{
		Mode: "rule",
		Subscriptions: []SubEntry{
			{Name: "测试订阅", URL: "https://user:s3cretpass@example.com:9443/sub.yaml"},
		},
		Favorites:   []string{"节点A"},
		CustomRules: []CustomRule{{Kind: "site", Value: "example.com", Action: "DIRECT"}},
		AppRoutes:   []AppRoute{{App: "chrome.exe", Node: "节点A"}},
	}
	data, err := a.exportBackupBytes()
	if err != nil {
		t.Fatalf("导出备份失败: %v", err)
	}
	// 订阅链接的账号密码不能明文躺在文件里
	if strings.Contains(string(data), "s3cretpass") {
		t.Error("备份文件里出现了明文密码")
	}
	if strings.Contains(string(data), "user:s3cretpass") {
		t.Error("备份文件里出现了明文账号密码")
	}
	key, err := a.backupKey()
	if err != nil {
		t.Fatalf("读备份密钥失败: %v", err)
	}
	payload, err := decodeBackupFile(data, key)
	if err != nil {
		t.Fatalf("解开备份失败: %v", err)
	}
	if payload.Settings.Mode != "rule" || len(payload.Subscriptions) != 1 ||
		payload.Subscriptions[0].URL != "https://user:s3cretpass@example.com:9443/sub.yaml" {
		t.Errorf("备份内容不对：%+v", payload)
	}
	if len(payload.Favorites) != 1 || payload.Favorites[0] != "节点A" {
		t.Errorf("收藏节点没恢复：%v", payload.Favorites)
	}
	// 篡改密文 → 校验失败
	var f backupFile
	if err := json.Unmarshal(data, &f); err != nil {
		t.Fatalf("备份文件解析失败: %v", err)
	}
	raw, _ := base64.StdEncoding.DecodeString(f.Data)
	raw[10] ^= 0xFF
	f.Data = base64.StdEncoding.EncodeToString(raw)
	bad, _ := json.Marshal(f)
	if _, err := decodeBackupFile(bad, key); err == nil {
		t.Error("篡改过的备份应校验失败")
	}
	// 坏 JSON / 错格式 → 报错
	if _, err := decodeBackupFile([]byte("{不是 json"), key); err == nil {
		t.Error("坏 JSON 应报错")
	}
	if _, err := decodeBackupFile([]byte(`{"format":"别的东西","version":1}`), key); err == nil {
		t.Error("格式不对的备份应报错")
	}
}

// ================= 内存优化（A6）：地理库按需加载 =================

func TestRemoveGeoData(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir}
	coreDir := a.coreWorkDir()
	if err := os.MkdirAll(coreDir, 0755); err != nil {
		t.Fatalf("建核心目录失败: %v", err)
	}
	for _, name := range []string{"geosite.dat", "geoip.metadb"} {
		if err := os.WriteFile(filepath.Join(coreDir, name), []byte("x"), 0644); err != nil {
			t.Fatalf("写假地理库失败: %v", err)
		}
	}
	a.removeGeoData()
	for _, name := range []string{"geosite.dat", "geoip.metadb"} {
		if _, err := os.Stat(filepath.Join(coreDir, name)); !os.IsNotExist(err) {
			t.Errorf("全局模式下 %s 应被删掉", name)
		}
	}
	// 再删一次也不报错（文件已不在）
	a.removeGeoData()
}

// ================= 流量日历（B6） =================

func TestPruneTraffic(t *testing.T) {
	a := &App{dataDir: t.TempDir()}
	old := time.Now().AddDate(0, 0, -100).Format("2006-01-02")
	recent := time.Now().AddDate(0, 0, -10).Format("2006-01-02")
	a.trafficDays = map[string]trafficDay{
		old:    {Up: 1, Down: 2},
		recent: {Up: 3, Down: 4},
	}
	a.trafficMu.Lock()
	a.pruneTraffic()
	a.trafficMu.Unlock()
	if _, ok := a.trafficDays[old]; ok {
		t.Error("90 天外的数据应被清掉")
	}
	if _, ok := a.trafficDays[recent]; !ok {
		t.Error("90 天内的数据应留着")
	}
}

// ================= 订阅展示（subdisplay.go） =================

func TestSubDisplayName(t *testing.T) {
	if got := subDisplayName("旧名字", "https://user:pass@sanjose.jian.loc.cc:9443/abc"); got != "圣何塞订阅" {
		t.Errorf("圣何塞订阅名不对：%q", got)
	}
	if got := subDisplayName("旧名字", "https://example.com/sub"); got != "旧名字" {
		t.Errorf("不认的 host 应沿用存下来的名字：%q", got)
	}
	if got := subDisplayName("", "https://example.com/sub"); got != "订阅" {
		t.Errorf("没名字应回落“订阅”：%q", got)
	}
}

func TestSubMaskURL(t *testing.T) {
	masked := subMaskURL("https://user:secretpass@sanjose.jian.loc.cc:9443/abc?x=1")
	if strings.Contains(masked, "secretpass") || strings.Contains(masked, "user:") {
		t.Errorf("打码后还留着账号密码：%q", masked)
	}
	if !strings.Contains(masked, "sanjose.jian.loc.cc:9443/abc") || !strings.Contains(masked, "****@") {
		t.Errorf("打码格式不对：%q", masked)
	}
	plain := "https://example.com/sub"
	if got := subMaskURL(plain); got != plain {
		t.Errorf("本来就没账号密码的应原样返回：%q", got)
	}
}

func TestParseSubUserInfo(t *testing.T) {
	info := parseSubUserInfo("upload=100; download=200; total=107374182400; expire=1798761600")
	if info == nil || info.Upload != 100 || info.Download != 200 || info.Total != 107374182400 || info.Expire != 1798761600 {
		t.Errorf("userinfo 解析不对：%+v", info)
	}
	if parseSubUserInfo("") != nil || parseSubUserInfo("foo=bar") != nil {
		t.Error("空头/无有效键应返回 nil")
	}
}

func TestSubBuildLine(t *testing.T) {
	now := int64(1796000000)
	info := &subUserInfo{Upload: 10 << 30, Download: 20 << 30, Total: 100 << 30, Expire: 1798761600}
	line := subBuildLine(4, info, now-3600, now)
	if !strings.Contains(line, "4 个节点") || !strings.Contains(line, "剩余 70GB") || !strings.Contains(line, "到期 2027-") || !strings.Contains(line, "1 小时前更新") {
		t.Errorf("订阅行拼得不对：%q", line)
	}
	// 服务器没给流量头时不带剩余/到期那段
	line2 := subBuildLine(10, nil, now-120, now)
	if strings.Contains(line2, "剩余") || strings.Contains(line2, "到期") || !strings.Contains(line2, "10 个节点") || !strings.Contains(line2, "2 分钟前更新") {
		t.Errorf("没流量头的订阅行不对：%q", line2)
	}
	// 没更新过时不带更新时间
	line3 := subBuildLine(3, nil, 0, now)
	if strings.Contains(line3, "更新") {
		t.Errorf("没更新过不应带更新时间：%q", line3)
	}
	if got := formatGB(642 << 30); got != "642GB" {
		t.Errorf("formatGB(642GB)=%q", got)
	}
	if got := formatGB(5 << 30); got != "5GB" {
		t.Errorf("formatGB(5GB)=%q", got)
	}
	if got := formatGB((5 << 30) + (512 << 20)); got != "5.5GB" {
		t.Errorf("formatGB(5.5GB)=%q", got)
	}
}

// ================= 朋友事件（friend_events.go） =================

func TestFriendEventsURL(t *testing.T) {
	u := friendEventsURL("https://user:pass@sanjose.jian.loc.cc:9443/abc123")
	if u != "https://user:pass@sanjose.jian.loc.cc:9443/friend-events.json" {
		t.Errorf("事件地址推导不对：%q", u)
	}
	if got := friendEventsURL("https://user:pass@yunyoo.jian.loc.cc:9443/abc"); got != "" {
		t.Errorf("非圣何塞订阅应返回空，得 %q", got)
	}
	if got := friendEventsURL("http://user:pass@sanjose.jian.loc.cc:9443/abc"); got != "" {
		t.Errorf("http 订阅应返回空，得 %q", got)
	}
	if got := findSanJoseSub([]string{"https://a.com/x", "https://u:p@sanjose.jian.loc.cc:9443/s"}); got != "https://u:p@sanjose.jian.loc.cc:9443/s" {
		t.Errorf("findSanJoseSub 不对：%q", got)
	}
	if got := findSanJoseSub([]string{"https://a.com/x"}); got != "" {
		t.Errorf("没有圣何塞订阅应返回空，得 %q", got)
	}
}

func TestParseFriendEvents(t *testing.T) {
	body := `{"events": [
		{"id": "e1", "ts": "2026-12-21T05:30:00Z", "ts_epoch": 1796000000, "server": "sanjose", "type": "friend_online", "ip": "27.17.91.152", "geo": {"country": "中国", "regionName": "湖北", "city": "武汉", "isp": "电信"}},
		{"id": "e2", "server": "sanjose", "type": "new_ip", "ip": "1.2.3.4"},
		{"server": "sanjose", "type": "friend_online"},
		{"id": "e3", "ts": "2026-12-21T05:31:00Z", "server": "sanjose", "type": "friend_offline", "ip": "27.17.91.152"}
	]}`
	events, err := parseFriendEvents([]byte(body))
	if err != nil {
		t.Fatalf("解析失败：%v", err)
	}
	if len(events) != 3 {
		t.Fatalf("应解析出 3 条（没 id 的跳过），得 %d", len(events))
	}
	e1 := events[0]
	if e1.ID != "e1" || e1.TsEpoch != 1796000000 || e1.Geo == nil || e1.Geo.City != "武汉" || e1.Geo.ISP != "电信" {
		t.Errorf("e1 解析不对：%+v", e1)
	}
	if events[1].Geo != nil {
		t.Error("没 geo 的事件 Geo 应为 nil")
	}
	// ts_epoch 缺了用 ts 兜底
	if events[2].TsEpoch == 0 {
		t.Error("e3 的 ts 应转成 epoch")
	}
	if _, err := parseFriendEvents([]byte(`not json`)); err == nil {
		t.Error("坏 JSON 应返回错误")
	}
	if evs, err := parseFriendEvents([]byte(`{"events": []}`)); err != nil || len(evs) != 0 {
		t.Errorf("空 events 应返回空列表：%v %v", evs, err)
	}
}

func TestFriendFilterAndPrune(t *testing.T) {
	events := []friendEvent{{ID: "a"}, {ID: "b"}, {ID: "c"}}
	seen := map[string]bool{"a": true}
	fresh := filterNewFriendEvents(events, seen)
	if len(fresh) != 2 || fresh[0].ID != "b" {
		t.Errorf("filterNew 不对：%v", fresh)
	}
	// 批次为空时去重状态原样保留
	kept := pruneFriendSeenIDs(seen, map[string]bool{})
	if !kept["a"] {
		t.Error("空批次不应清掉去重状态")
	}
	// 新批次只留还在批次里的 id
	kept = pruneFriendSeenIDs(map[string]bool{"a": true, "old": true}, map[string]bool{"a": true, "b": true})
	if !kept["a"] || !kept["b"] || kept["old"] {
		t.Errorf("prune 不对：%v", kept)
	}
}

func TestFriendDescribe(t *testing.T) {
	e := friendEvent{Server: "sanjose", Type: "friend_online", IP: "27.17.91.152", Geo: &friendGeo{Country: "中国", Region: "湖北", City: "武汉", ISP: "电信"}}
	d := friendDescribe(e)
	if d != "圣何塞 · 朋友上线 · 27.17.91.152 · 中国 湖北 武汉 电信" {
		t.Errorf("描述不对：%q", d)
	}
	if friendTypeText("new_ip") != "陌生 IP 连上" || friendTypeText("weird") != "有人用节点" {
		t.Error("typeText 不对")
	}
	if friendGeoText(nil) != "归属地未知" || friendGeoText(&friendGeo{}) != "归属地未知" {
		t.Error("geoText 空值处理不对")
	}
	if parseFriendISOTime("2026-12-21T05:30:00Z") == 0 || parseFriendISOTime("乱填") != 0 {
		t.Error("parseFriendISOTime 不对")
	}
}

// ================= 应用更新下载源（appupdate.go） =================

func TestAppUpdateDownloadSources(t *testing.T) {
	t.Setenv("JCCLASH_APP_REPO", "")
	t.Setenv("JCCLASH_APP_PAGES", "")
	t.Setenv("JCCLASH_APP_VERCEL", "")
	srcs := appUpdateDownloadSources("v2.3.7")
	if len(srcs) != 3 {
		t.Fatalf("应有 3 个下载源，得 %d", len(srcs))
	}
	// v2.3.7（2026-12-22 用户定）：GitHub Pages → GitHub Releases → Vercel；
	// jsDelivr 对 exe 返回 403、自己域名边缘缓存坏，均已从 exe 源移除。
	// v2.3.6 的回落逻辑不动：任一源失败都记原因换下一个源，全部失败才取消。
	if srcs[0].Name != "GitHub Pages" || srcs[1].Name != "GitHub" || srcs[2].Name != "Vercel" {
		t.Errorf("下载源顺序应是 GitHub Pages → GitHub → Vercel，得 %v", srcs)
	}
	if !strings.Contains(srcs[0].AssetURL, "https://chendiedie95.github.io/jcgo-downloads/JCClash.exe") {
		t.Errorf("GitHub Pages 地址不对：%q", srcs[0].AssetURL)
	}
	if !strings.Contains(srcs[1].AssetURL, "github.com/chendiedie95/jc-clash/releases/download/v2.3.7/JCClash.exe") {
		t.Errorf("GitHub 地址不对：%q", srcs[1].AssetURL)
	}
	if !strings.Contains(srcs[2].AssetURL, "https://jcgo-downloads.vercel.app/JCClash.exe") {
		t.Errorf("Vercel 地址不对：%q", srcs[2].AssetURL)
	}
	// exe 与 .sha256 成对取自同一源、配对校验
	for _, s := range srcs {
		if !strings.HasSuffix(s.ShaURL, "JCClash.exe.sha256") {
			t.Errorf("源 %s 的 .sha256 地址不对：%q", s.Name, s.ShaURL)
		}
		if !strings.HasPrefix(s.ShaURL, strings.TrimSuffix(s.AssetURL, "JCClash.exe")) {
			t.Errorf("源 %s 的 exe 与 .sha256 不在同一处：%q vs %q", s.Name, s.AssetURL, s.ShaURL)
		}
	}
	// 已移除的源一个都不许出现：自己域名、jsDelivr
	for _, s := range srcs {
		if strings.Contains(s.AssetURL, "jian.loc.cc") || strings.Contains(s.ShaURL, "jian.loc.cc") {
			t.Errorf("自己域名已从 exe 更新源移除，源 %s 不应含 jian.loc.cc：%q", s.Name, s.AssetURL)
		}
		if strings.Contains(s.AssetURL, "jsdelivr") || strings.Contains(s.ShaURL, "jsdelivr") {
			t.Errorf("jsDelivr 已从 exe 更新源移除，源 %s 不应含 jsdelivr：%q", s.Name, s.AssetURL)
		}
	}
	// tag 是变量、不是写死的版本号：换 tag，GitHub 这一路的地址跟着变
	srcs = appUpdateDownloadSources("v9.9.9")
	if !strings.Contains(srcs[1].AssetURL, "/releases/download/v9.9.9/JCClash.exe") {
		t.Errorf("tag 应拼进 GitHub 地址：%q", srcs[1].AssetURL)
	}
	// Pages/Vercel 地址可用环境变量覆盖（测试用）
	t.Setenv("JCCLASH_APP_PAGES", "http://127.0.0.1:18092")
	t.Setenv("JCCLASH_APP_VERCEL", "http://127.0.0.1:18093")
	srcs = appUpdateDownloadSources("v9.9.9")
	if !strings.HasPrefix(srcs[0].AssetURL, "http://127.0.0.1:18092/") {
		t.Errorf("JCCLASH_APP_PAGES 应覆盖 Pages 地址：%q", srcs[0].AssetURL)
	}
	if !strings.HasPrefix(srcs[2].AssetURL, "http://127.0.0.1:18093/") {
		t.Errorf("JCCLASH_APP_VERCEL 应覆盖 Vercel 地址：%q", srcs[2].AssetURL)
	}
	// 测试指向模拟服务器时只用 GitHub 这一路
	t.Setenv("JCCLASH_APP_REPO", "http://127.0.0.1:18091")
	srcs = appUpdateDownloadSources("v9.9.9")
	if len(srcs) != 1 || srcs[0].Name != "GitHub" || !strings.HasPrefix(srcs[0].AssetURL, "http://127.0.0.1:18091/") {
		t.Errorf("模拟服务器模式应只用 GitHub 源，得 %v", srcs)
	}
}
