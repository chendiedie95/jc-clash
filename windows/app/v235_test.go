// v235_test.go：v2.3.5 追加 32 项的单测（每项至少一条；-race 跑）。
package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"
)

func setTestApp(t *testing.T, a *App) func() {
	t.Helper()
	old := app
	app = a
	return func() { app = old }
}

func postJSON(t *testing.T, h http.HandlerFunc, path, body string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, path, strings.NewReader(body))
	req.RemoteAddr = "127.0.0.1:12345"
	rec := httptest.NewRecorder()
	h(rec, req)
	return rec
}

func getJSON(t *testing.T, h http.HandlerFunc, path string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodGet, path, nil)
	req.RemoteAddr = "127.0.0.1:12345"
	rec := httptest.NewRecorder()
	h(rec, req)
	return rec
}

func decodeOK(t *testing.T, rec *httptest.ResponseRecorder) map[string]interface{} {
	t.Helper()
	var v map[string]interface{}
	if err := json.Unmarshal(rec.Body.Bytes(), &v); err != nil {
		t.Fatalf("响应不是 JSON: %v（%s）", err, rec.Body.String())
	}
	return v
}

// A① MCP：默认关闭时拒绝；开了只认本机
func TestMCPDisabled(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{MCPEnabled: false}})()
	rec := getJSON(t, apiMCP, "/api/mcp/status")
	if !strings.Contains(rec.Body.String(), "MCP 接口未开启") {
		t.Fatalf("MCP 关着时应拒绝，实际：%s", rec.Body.String())
	}
}

func TestMCPStatusLoopbackOnly(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{MCPEnabled: true}, proxies: []string{"节点A"}, delayCache: map[string]delayCacheEntry{}})()
	rec := getJSON(t, apiMCP, "/api/mcp/status")
	v := decodeOK(t, rec)
	if v["ok"] != true || v["version"] != "v"+appVersion {
		t.Fatalf("MCP 开着时本机应能查状态：%s", rec.Body.String())
	}
	// 非本机地址应拒绝
	req := httptest.NewRequest(http.MethodGet, "/api/mcp/status", nil)
	req.RemoteAddr = "192.168.1.5:12345"
	rec2 := httptest.NewRecorder()
	apiMCP(rec2, req)
	if strings.Contains(rec2.Body.String(), `"ok":true`) {
		t.Fatal("非本机地址应被 MCP 拒绝")
	}
}

func TestMCPSelectBadNode(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{MCPEnabled: true}})()
	rec := postJSON(t, apiMCP, "/api/mcp/select", `{"node":""}`)
	if strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatal("空节点应拒绝")
	}
}

// A② 按网站选节点：校验与规则行
func TestSiteNodeRule(t *testing.T) {
	known := map[string]bool{"节点A": true}
	if err := validSiteNodeRule(SiteNodeRule{Domain: "example.com", Node: "节点A"}, known); err != nil {
		t.Fatalf("合法规则应通过: %v", err)
	}
	if err := validSiteNodeRule(SiteNodeRule{Domain: "http://example.com/x", Node: "节点A"}, known); err == nil {
		t.Fatal("带协议的域名应拒绝")
	}
	if err := validSiteNodeRule(SiteNodeRule{Domain: "example.com", Node: "没有的节点"}, known); err == nil {
		t.Fatal("不在订阅里的节点应拒绝")
	}
	if got := siteNodeRuleLine(SiteNodeRule{Domain: "example.com", Node: "节点A"}); got != "DOMAIN-SUFFIX,example.com,节点A" {
		t.Fatalf("规则行不对：%s", got)
	}
}

// A② 按真实传输速度切：跑出过流量的加权，没跑过的只看延迟
func TestPickByThroughput(t *testing.T) {
	delays := map[string]int{"A": 100, "B": 120, "C": 80}
	byts := map[string]int64{"A": 2 << 30, "B": 0, "C": 0}
	if got := pickByThroughput(delays, byts, []string{"A", "B", "C"}); got != "A" {
		t.Fatalf("A 跑出 2GB 应加权胜出，实际 %s", got)
	}
	if got := pickByThroughput(delays, map[string]int64{}, []string{"A", "B", "C"}); got != "C" {
		t.Fatalf("都没跑过量时应选延迟最低的 C，实际 %s", got)
	}
	if got := pickByThroughput(map[string]int{"A": -1, "B": -1}, map[string]int64{}, []string{"A", "B"}); got != "" {
		t.Fatalf("全不通应返回空，实际 %s", got)
	}
}

// A③ 超时才重测一次
func TestShouldRetryDelay(t *testing.T) {
	if !shouldRetryDelay(delayResult{MS: -1, Reason: "TCP 连接超时"}) {
		t.Fatal("超时失败应重测")
	}
	if shouldRetryDelay(delayResult{MS: -1, Reason: "控制器连不上"}) {
		t.Fatal("控制器连不上不应重测")
	}
	if shouldRetryDelay(delayResult{MS: 123}) {
		t.Fatal("成功不应重测")
	}
}

// A④ 主域名识别
func TestMainDomain(t *testing.T) {
	cases := map[string]string{
		"www.google.com.hk":    "google.com.hk",
		"sub.example.co.uk":    "example.co.uk",
		"a.b.example.com:443":  "example.com",
		"example.com":          "example.com",
		"1.2.3.4:8080":         "1.2.3.4",
		"mail.qq.com":          "qq.com",
		"www.example.com.cn":   "example.com.cn",
		"deep.sub.example.co.jp": "example.co.jp",
	}
	for in, want := range cases {
		if got := mainDomain(in); got != want {
			t.Fatalf("mainDomain(%q)=%q，应为 %q", in, got, want)
		}
	}
}

// A⑤ 订阅二维码：当前订阅生成 PNG
func TestQRSubscription(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{SubscriptionURL: "https://example.com/sub"}})()
	rec := getJSON(t, apiQRSubscription, "/api/qr-subscription")
	if rec.Code != http.StatusOK || !bytes.HasPrefix(rec.Body.Bytes(), []byte{0x89, 0x50, 0x4E, 0x47}) {
		t.Fatalf("应返回 PNG 二维码，实际状态 %d，前 8 字节 %x", rec.Code, rec.Body.Bytes()[:8])
	}
}

// A⑥ 带宽测试：代理没开时明确报错，不编数字
func TestBandwidthNotRunning(t *testing.T) {
	a := &App{}
	if _, err := a.runBandwidthTest(); err == nil || !strings.Contains(err.Error(), "代理未开启") {
		t.Fatalf("代理没开时带宽测试应明确报错，实际 %v", err)
	}
}

// A⑦ 流量阈值
func TestShouldSwitchByTraffic(t *testing.T) {
	if !shouldSwitchByTraffic(600<<20, 500, true) {
		t.Fatal("600MB 超过 500MB 阈值应切")
	}
	if shouldSwitchByTraffic(400<<20, 500, true) {
		t.Fatal("400MB 没到阈值不应切")
	}
	if shouldSwitchByTraffic(600<<20, 500, false) {
		t.Fatal("功能关了不应切")
	}
	if shouldSwitchByTraffic(600<<20, 0, true) {
		t.Fatal("阈值 0 = 关闭，不应切")
	}
}

// A⑧ 每节点 DNS：非法 DNS 拒绝，合法保存
func TestNodeDNSAPI(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{}})()
	rec := postJSON(t, apiNodeDNS, "/api/node-dns", `{"node":"节点A","servers":["8.8.8.8"]}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("合法 DNS 应保存：%s", rec.Body.String())
	}
	rec = postJSON(t, apiNodeDNS, "/api/node-dns", `{"node":"节点A","servers":["不是IP"]}`)
	if strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatal("非法 DNS 应拒绝")
	}
	rec = getJSON(t, apiNodeDNS, "/api/node-dns")
	if !strings.Contains(rec.Body.String(), "8.8.8.8") {
		t.Fatalf("GET 应回显已保存的 DNS：%s", rec.Body.String())
	}
}

// A⑩ Jump List：托盘快捷项在；COM 实现已写（jumplist_windows.go），
// 沙箱是 Linux 所以 GET 应如实标“仅 Windows”，不许假装在 Linux 上做出来了；
// 任务表三项与开始菜单快捷方式一致。
func TestJumpListAPI(t *testing.T) {
	rec := getJSON(t, apiJumpList, "/api/jumplist")
	v := decodeOK(t, rec)
	if v["ok"] != true {
		t.Fatalf("jumplist 接口应 ok：%s", rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), "切换到最快节点") {
		t.Fatal("托盘快捷项里应有“切换到最快节点”")
	}
	if strings.Contains(rec.Body.String(), "未实现") {
		t.Fatal("Jump List COM 已实现，不许再写“未实现”")
	}
	if runtime.GOOS != "windows" {
		if !strings.Contains(rec.Body.String(), "仅 Windows") {
			t.Fatalf("Linux 下应如实标仅 Windows：%s", rec.Body.String())
		}
		if v["jumplist_ready"] != false {
			t.Fatal("Linux 下 jumplist_ready 应为 false")
		}
	}
	tasks, ok := v["tasks"].([]interface{})
	if !ok || len(tasks) != 3 {
		t.Fatalf("任务表应有 3 项：%s", rec.Body.String())
	}
}

// B① 泄漏检查：代理没开时明确说，不编结果
func TestLeakCheckNotRunning(t *testing.T) {
	a := &App{}
	res := a.runLeakCheck()
	if res.OK || !strings.Contains(res.Detail, "代理未开启") {
		t.Fatalf("代理没开时泄漏检查应明确说没开：%+v", res)
	}
}

// v2.8.0：双目标双轮确认——连续两轮“双目标都失败”才切备
// （单目标 3 次 → 双目标 2 轮；任一目标通了就算活，误切更少）
func TestFailoverNeedRounds(t *testing.T) {
	if failoverNeedRounds != 2 {
		t.Fatalf("failoverNeedRounds 应为 2（双轮确认），实际 %d", failoverNeedRounds)
	}
}

// B③ 按站点智能选节点：不同网站走不同节点（规则路径验证）
func TestSiteSmartSelect(t *testing.T) {
	site := []SiteNodeRule{{Domain: "youtube.com", Node: "节点B"}, {Domain: "google.com", Node: "节点A"}}
	steps := explainRulePath("www.youtube.com", site, nil, "节点A", true)
	if steps[len(steps)-1].Result != "节点B" {
		t.Fatalf("youtube 应走节点B，实际 %+v", steps)
	}
	steps = explainRulePath("www.google.com", site, nil, "节点A", true)
	if steps[len(steps)-1].Result != "节点A" {
		t.Fatalf("google 应走节点A，实际 %+v", steps)
	}
}

// B④ 场景预设
func TestApplyPreset(t *testing.T) {
	st := AppState{}
	if err := applyPreset(&st, "抗封锁"); err != nil {
		t.Fatalf("抗封锁预设应通过: %v", err)
	}
	if !st.WebRTCBlock || st.DNSMode != "doh" || len(st.DNSServers) == 0 {
		t.Fatalf("抗封锁应开 WebRTC 拦截 + DoH：%+v", st)
	}
	if err := applyPreset(&st, "游戏低延迟"); err != nil {
		t.Fatalf("游戏预设应通过: %v", err)
	}
	if !st.GameMode || !st.AutoSpeedSwitch {
		t.Fatalf("游戏预设应开游戏加速 + 自动切最快：%+v", st)
	}
	if err := applyPreset(&st, "均衡"); err != nil {
		t.Fatalf("均衡预设应通过: %v", err)
	}
	if st.GameMode || st.WebRTCBlock {
		t.Fatalf("均衡预设应关掉游戏加速与 WebRTC 拦截：%+v", st)
	}
	if err := applyPreset(&st, "没有这个预设"); err == nil {
		t.Fatal("不存在的预设应报错")
	}
}

// B⑤ 链式代理
func TestValidateChain(t *testing.T) {
	known := map[string]bool{"A": true, "B": true, "C": true}
	if err := validateChain(ProxyChain{Name: "链", Nodes: []string{"A", "B", "C"}}, known); err != nil {
		t.Fatalf("3 节点链应合法: %v", err)
	}
	if err := validateChain(ProxyChain{Name: "链", Nodes: []string{"A"}}, known); err == nil {
		t.Fatal("1 个节点不成链，应拒绝")
	}
	if err := validateChain(ProxyChain{Name: "链", Nodes: []string{"A", "B", "B"}}, known); err == nil {
		t.Fatal("链里节点重复应拒绝")
	}
	if err := validateChain(ProxyChain{Name: "链", Nodes: []string{"A", "没有的"}}, known); err == nil {
		t.Fatal("链里有不存在的节点应拒绝")
	}
	nodes := make([]string, 9)
	for i := range nodes {
		nodes[i] = "A"
	}
	if err := validateChain(ProxyChain{Name: "链", Nodes: nodes}, known); err == nil {
		t.Fatal("9 个节点超上限应拒绝")
	}
}

func TestChainLatency(t *testing.T) {
	c := ProxyChain{Nodes: []string{"A", "B"}}
	if got := chainLatency(c, map[string]int{"A": 80, "B": 120}); got != 200 {
		t.Fatalf("链延迟应为各段之和 200，实际 %d", got)
	}
	if got := chainLatency(c, map[string]int{"A": 80, "B": -1}); got != -1 {
		t.Fatalf("有节点测不到应返回 -1，实际 %d", got)
	}
}

func TestApplyChainToProxies(t *testing.T) {
	proxies := []interface{}{
		map[string]interface{}{"name": "A", "type": "vless"},
		map[string]interface{}{"name": "B", "type": "vless"},
		map[string]interface{}{"name": "C", "type": "hysteria2"},
	}
	out := applyChainToProxies(proxies, ProxyChain{Name: "链", Nodes: []string{"A", "B", "C"}})
	mB := out[1].(map[string]interface{})
	if mB["dialer-proxy"] != "A" {
		t.Fatalf("B 应经 A 出，实际 %+v", mB)
	}
	mC := out[2].(map[string]interface{})
	if mC["dialer-proxy"] != "B" {
		t.Fatalf("C 应经 B 出，实际 %+v", mC)
	}
	mA := out[0].(map[string]interface{})
	if _, ok := mA["dialer-proxy"]; ok {
		t.Fatal("入口 A 不应有 dialer-proxy")
	}
	// 原列表不动（只改副本）
	if _, ok := proxies[1].(map[string]interface{})["dialer-proxy"]; ok {
		t.Fatal("applyChainToProxies 不应改原列表")
	}
}

// B⑥ WebRTC 防泄漏规则与时区对照
func TestWebRTCBlockRules(t *testing.T) {
	rules := webrtcBlockRules()
	if len(rules) == 0 {
		t.Fatal("WebRTC 拦截规则不应为空")
	}
	for _, r := range rules {
		if !strings.HasSuffix(r, ",REJECT") {
			t.Fatalf("拦截规则应以 REJECT 结尾：%s", r)
		}
	}
	if tz, ok := egressTZLang["JP"]; !ok || tz[0] != "Asia/Tokyo" {
		t.Fatalf("日本出口时区应对上 Asia/Tokyo：%v", tz)
	}
}

// B⑦ 规则路径可视化
func TestExplainRulePath(t *testing.T) {
	steps := explainRulePath("192.168.1.5", nil, nil, "节点A", true)
	if steps[len(steps)-1].Result != "DIRECT" {
		t.Fatalf("局域网 IP 应直连：%+v", steps)
	}
	steps = explainRulePath("www.example.cn", nil, nil, "节点A", true)
	if steps[len(steps)-1].Result != "DIRECT" {
		t.Fatalf(".cn 域名应直连：%+v", steps)
	}
	steps = explainRulePath("ads.example.com", nil, nil, "节点A", true)
	if steps[len(steps)-1].Result != "REJECT" {
		t.Fatalf("广告域名应拦截：%+v", steps)
	}
	steps = explainRulePath("www.example.com", nil, []CustomRule{{Kind: "site", Value: "example.com", Action: "DIRECT"}}, "节点A", true)
	if steps[len(steps)-1].Result != "DIRECT" {
		t.Fatalf("自定义直连规则应命中：%+v", steps)
	}
	steps = explainRulePath("www.example.com", nil, nil, "节点A", true)
	if steps[len(steps)-1].Result != "节点A" {
		t.Fatalf("无规则命中应兜底走当前节点：%+v", steps)
	}
}

// B⑨ 测速结果持久化 30 天
func TestRecordDelayHistory(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir}
	a.recordDelayHistory("节点A", delayResult{MS: 88, Method: "TCP"})
	a.recordDelayHistory("节点A", delayResult{MS: -1, Method: "TCP"}) // 失败的不记
	a.delayHistoryMu.Lock()
	list := a.delayHistory["节点A"]
	a.delayHistoryMu.Unlock()
	if len(list) != 1 || list[0].MS != 88 {
		t.Fatalf("应只记一条成功记录：%+v", list)
	}
	// 31 天前的旧记录应被清理
	a.delayHistoryMu.Lock()
	a.delayHistory["节点A"] = append(a.delayHistory["节点A"], delayHistoryEntry{MS: 999, Method: "TCP", At: time.Now().AddDate(0, 0, -31).Unix()})
	a.delayHistoryMu.Unlock()
	a.recordDelayHistory("节点A", delayResult{MS: 90, Method: "TCP"})
	a.delayHistoryMu.Lock()
	list = a.delayHistory["节点A"]
	a.delayHistoryMu.Unlock()
	for _, e := range list {
		if e.MS == 999 {
			t.Fatal("31 天前的记录应被清理")
		}
	}
	// 落盘再读回来
	a2 := &App{dataDir: dir}
	a2.loadDelayHistory()
	a2.delayHistoryMu.Lock()
	got := a2.delayHistory["节点A"]
	a2.delayHistoryMu.Unlock()
	if len(got) != 2 {
		t.Fatalf("落盘后应读回 2 条，实际 %+v", got)
	}
}

// 自定义规则动作 PROXY 必须翻译成策略组名（回归测试：v2.3.5 e2e 里
// b.com→PROXY 写进配置后 mihomo -t 报 proxy [PROXY] not found，5 次写配置
// 全退回保底规则，WebRTC 规则也被拖没了）。
func TestCustomRuleLineProxy(t *testing.T) {
	if got := customRuleLine(CustomRule{Kind: "site", Value: "b.com", Action: "PROXY"}); got != "DOMAIN-SUFFIX,b.com,节点选择" {
		t.Fatalf("PROXY 应翻译成策略组名，实际 %q", got)
	}
	if got := customRuleLine(CustomRule{Kind: "app", Value: "notepad.exe", Action: "PROXY"}); got != "PROCESS-NAME,notepad.exe,节点选择" {
		t.Fatalf("程序规则 PROXY 也应翻译，实际 %q", got)
	}
	if got := customRuleLine(CustomRule{Kind: "site", Value: "a.com", Action: "DIRECT"}); got != "DOMAIN-SUFFIX,a.com,DIRECT" {
		t.Fatalf("DIRECT 不应动，实际 %q", got)
	}
	if got := customRuleLine(CustomRule{Kind: "site", Value: "x.com", Action: "REJECT"}); got != "DOMAIN-SUFFIX,x.com,REJECT" {
		t.Fatalf("REJECT 不应动，实际 %q", got)
	}
}

// 并发记测速历史：回归测试——v2.3.5 e2e 里 saveDelayHistory 在锁外 Marshal，
// 多 goroutine 并发测速时 map 边迭代边被改，整个 App panic 退出。
// 20 个 goroutine 各记 50 条，跑完文件必须能正常解析、条数正确。
func TestRecordDelayHistoryConcurrent(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir}
	var wg sync.WaitGroup
	for g := 0; g < 20; g++ {
		wg.Add(1)
		go func(g int) {
			defer wg.Done()
			for i := 0; i < 50; i++ {
				a.recordDelayHistory(fmt.Sprintf("节点%d", g%4), delayResult{MS: i, Method: "TCP"})
			}
		}(g)
	}
	wg.Wait()
	data, err := os.ReadFile(a.delayHistoryPath())
	if err != nil {
		t.Fatalf("读 delay-history.json 失败: %v", err)
	}
	var m map[string][]delayHistoryEntry
	if err := json.Unmarshal(data, &m); err != nil {
		t.Fatalf("落盘文件解析失败: %v", err)
	}
	total := 0
	for _, list := range m {
		total += len(list)
	}
	// 每节点上限 200 条：4 个节点 × 200 = 800（1000 条里超出的被截掉是设计如此）
	if total != 800 {
		t.Fatalf("应记 800 条（4 节点×200 上限），实际 %d 条", total)
	}
}

// B⑩ 网络指纹：两次一致；SSID 测试开关
func TestNetFingerprint(t *testing.T) {
	fp1 := netFingerprint()
	fp2 := netFingerprint()
	if fp1 == "" || fp1 != fp2 {
		t.Fatalf("网络指纹应非空且稳定：%q vs %q", fp1, fp2)
	}
	t.Setenv("JCCLASH_FAKE_SSID", "测试WiFi")
	if got := currentSSID(); got != "测试WiFi" {
		t.Fatalf("测试 SSID 应返回测试WiFi，实际 %q", got)
	}
}

// B⑪ 订阅差异
func TestDiffNodeLists(t *testing.T) {
	d := diffNodeLists([]string{"A", "B", "C"}, []string{"B", "C", "D"})
	if len(d.Added) != 1 || d.Added[0] != "D" {
		t.Fatalf("新增应为 D：%+v", d)
	}
	if len(d.Removed) != 1 || d.Removed[0] != "A" {
		t.Fatalf("删除应为 A：%+v", d)
	}
	if d.Kept != 2 {
		t.Fatalf("保留应为 2，实际 %d", d.Kept)
	}
}

// B⑫ 故障转移排序：优先级 → 协议不同 → 延迟；手动选的最后
func TestRankFailoverCandidates(t *testing.T) {
	protoOf := func(n string) string {
		if n == "A" || n == "B" {
			return "vless"
		}
		return "hysteria2"
	}
	delays := map[string]int{"A": 50, "B": 60, "C": 200}
	// 协议不同优先：C 是 Hy2，比同协议的 B 优先（即使 C 更慢）
	if got := rankFailoverCandidates(delays, []string{"A", "B", "C"}, "A", "", protoOf, nil); got != "C" {
		t.Fatalf("协议级故障转移应优先不同协议的 C，实际 %s", got)
	}
	// 用户拖的优先级胜过协议
	if got := rankFailoverCandidates(delays, []string{"A", "B", "C"}, "A", "", protoOf, []string{"B", "C"}); got != "B" {
		t.Fatalf("拖拽优先级应胜过协议，实际 %s", got)
	}
	// 手动选的节点最后（即使最快）
	if got := rankFailoverCandidates(delays, []string{"A", "B", "C"}, "A", "B", protoOf, nil); got != "C" {
		t.Fatalf("手动节点 B 应最后考虑，实际 %s", got)
	}
	// 全不通返回空
	if got := rankFailoverCandidates(map[string]int{"B": -1}, []string{"B"}, "A", "", protoOf, nil); got != "" {
		t.Fatalf("全不通应返回空，实际 %s", got)
	}
}

func TestNodeNotesAPI(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{}})()
	rec := postJSON(t, apiNodeNotes, "/api/node-notes", `{"node":"节点A","note":"主力"}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("备注应保存：%s", rec.Body.String())
	}
	rec = getJSON(t, apiNodeNotes, "/api/node-notes")
	if !strings.Contains(rec.Body.String(), "主力") {
		t.Fatalf("GET 应回显备注：%s", rec.Body.String())
	}
}

// B⑬ 地球经纬度
func TestNodeLatLon(t *testing.T) {
	lat, lon, label := nodeLatLon("美国·圣何塞 VLESS")
	if label == "" || lat < 30 || lat > 45 || lon > -110 {
		t.Fatalf("圣何塞定位不对：%v %v %q", lat, lon, label)
	}
	if _, _, label := nodeLatLon("一串谁也不认识的名字"); label != "" {
		t.Fatal("猜不到地区的节点标签应为空，不编位置")
	}
}

func TestGlobeAPI(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{SelectedNode: "新加坡 VLESS"}, proxies: []string{"新加坡 VLESS", "美国·圣何塞 VLESS"}})()
	rec := getJSON(t, apiGlobe, "/api/globe")
	v := decodeOK(t, rec)
	nodes, _ := v["nodes"].([]interface{})
	if len(nodes) != 2 {
		t.Fatalf("地球接口应返回 2 个节点：%s", rec.Body.String())
	}
}

// B⑭ 游戏启动提示
func TestGameWatchAPI(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{GameWatchEnabled: false}})()
	rec := getJSON(t, apiGameWatch, "/api/game-watch")
	if !strings.Contains(rec.Body.String(), "GenshinImpact.exe") {
		t.Fatalf("默认游戏列表应含原神：%s", rec.Body.String())
	}
	rec = postJSON(t, apiGameWatch, "/api/game-watch", `{"action":"dismiss"}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("dismiss 应 ok：%s", rec.Body.String())
	}
}

// C① 订阅合并/过滤
func TestFilterProxyMaps(t *testing.T) {
	proxies := []interface{}{
		map[string]interface{}{"name": "美国·圣何塞 VLESS", "type": "vless"},
		map[string]interface{}{"name": "日本 Hy2", "type": "hysteria2"},
		map[string]interface{}{"name": "新加坡 VLESS", "type": "vless"},
	}
	got := filterProxyMaps(proxies, subMergeFilter{Protocols: []string{"vless"}})
	if len(got) != 2 {
		t.Fatalf("只留 vless 应剩 2 个，实际 %d", len(got))
	}
	got = filterProxyMaps(proxies, subMergeFilter{Regions: []string{"日本"}})
	if len(got) != 1 {
		t.Fatalf("只留日本应剩 1 个，实际 %d", len(got))
	}
	got = filterProxyMaps(proxies, subMergeFilter{Exclude: "圣何塞"})
	if len(got) != 2 {
		t.Fatalf("排除圣何塞应剩 2 个，实际 %d", len(got))
	}
}

func TestMergeProxyLists(t *testing.T) {
	l1 := []interface{}{map[string]interface{}{"name": "A", "type": "vless"}}
	l2 := []interface{}{map[string]interface{}{"name": "A", "type": "vless"}, map[string]interface{}{"name": "B", "type": "vless"}}
	merged, names := mergeProxyLists([][]interface{}{l1, l2}, "")
	if len(merged) != 2 || len(names) != 2 {
		t.Fatalf("同名去重后应剩 2 个：%v", names)
	}
	merged, names = mergeProxyLists([][]interface{}{l1}, "前缀-")
	if names[0] != "前缀-A" {
		t.Fatalf("改名前缀应生效：%v", names)
	}
	_ = merged
}

// C② 协议级故障转移试算
func TestProtoFailoverAPI(t *testing.T) {
	a := &App{
		state:   AppState{SelectedNode: "节点A"},
		proxies: []string{"节点A", "节点B", "节点C"},
		proxyMaps: []interface{}{
			map[string]interface{}{"name": "节点A", "type": "vless"},
			map[string]interface{}{"name": "节点B", "type": "vless"},
			map[string]interface{}{"name": "节点C", "type": "hysteria2"},
		},
	}
	defer setTestApp(t, a)()
	rec := getJSON(t, apiProtoFailover, "/api/proto-failover?node=节点A")
	v := decodeOK(t, rec)
	if v["target"] != "节点C" || v["different_proto"] != true {
		t.Fatalf("VLESS 不通应试 Hy2 节点C：%s", rec.Body.String())
	}
}

// C③ 内存数字公开
func TestPerf2API(t *testing.T) {
	defer setTestApp(t, &App{startupMs: 142})()
	rec := getJSON(t, apiPerf2, "/api/perf2")
	v := decodeOK(t, rec)
	if v["ok"] != true {
		t.Fatalf("perf2 应 ok：%s", rec.Body.String())
	}
	if _, ok := v["ui_mb"]; !ok {
		t.Fatal("perf2 应含界面内存 ui_mb")
	}
	if _, ok := v["core_mb"]; !ok {
		t.Fatal("perf2 应含核心内存 core_mb")
	}
	if !strings.Contains(rec.Body.String(), "100MB") {
		t.Fatal("perf2 应写明 100MB 目标对照")
	}
}

// C④ 双模式
func TestProxyModeAPI(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{}})()
	rec := postJSON(t, apiProxyMode, "/api/proxy-mode", `{"mode":"bogus"}`)
	if strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatal("非法模式应拒绝")
	}
	rec = postJSON(t, apiProxyMode, "/api/proxy-mode", `{"mode":"sysproxy"}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("系统代理模式应 ok：%s", rec.Body.String())
	}
	rec = getJSON(t, apiProxyMode, "/api/proxy-mode")
	if !strings.Contains(rec.Body.String(), "sysproxy") {
		t.Fatalf("GET 应回显 sysproxy：%s", rec.Body.String())
	}
}

// C⑤ 本地网络卡
func TestLocalNet(t *testing.T) {
	info := localNet()
	if info.Interfaces == nil {
		t.Fatal("本地网络信息不应为 nil")
	}
	// 沙箱下 SSID 读不到，应明确不可用，不编一个
	if info.SSIDAvail {
		t.Fatal("沙箱下 SSID 应不可用")
	}
}

// C⑥ 日志面板：筛选与导出
func TestLogsAPI(t *testing.T) {
	dir := t.TempDir()
	defer setTestApp(t, &App{dataDir: dir})()
	_ = os.WriteFile(filepath.Join(dir, "app.log"), []byte("2026-12-21 正常启动\n2026-12-21 更新失败：网络超时\n2026-12-21 收到退出信号\n"), 0600)
	rec := getJSON(t, apiLogs, "/api/logs?q=失败")
	v := decodeOK(t, rec)
	lines, _ := v["lines"].([]interface{})
	if len(lines) != 1 {
		t.Fatalf("按关键词“失败”筛选应剩 1 行，实际 %+v", lines)
	}
	rec = getJSON(t, apiLogs, "/api/logs?level=error")
	lines, _ = decodeOK(t, rec)["lines"].([]interface{})
	if len(lines) != 1 {
		t.Fatalf("error 级筛选应剩 1 行，实际 %+v", lines)
	}
}

// C⑦ Bento 布局归一化
func TestNormalizeBentoLayout(t *testing.T) {
	in := []BentoCard{{ID: "speed", Visible: true, Wide: true, Order: 5}, {ID: "speed", Visible: true, Order: 1}, {ID: "不存在的卡", Visible: true, Order: 0}}
	out := normalizeBentoLayout(in)
	if len(out) != len(defaultBentoLayout) {
		t.Fatalf("归一化后应补齐默认卡片，实际 %d 张", len(out))
	}
	seen := map[string]bool{}
	for i, c := range out {
		if seen[c.ID] {
			t.Fatalf("卡片 %s 重复了", c.ID)
		}
		seen[c.ID] = true
		if c.Order != i {
			t.Fatalf("Order 应重排为 0..n-1，实际 %d", c.Order)
		}
	}
	if out[0].ID != "switch" {
		t.Fatalf("switch 卡 Order 0 应排第一，实际 %s", out[0].ID)
	}
	for _, c := range out {
		if c.ID == "speed" && !c.Wide {
			t.Fatal("speed 卡的 Wide 应保留")
		}
	}
}

// C⑧ 节点地图 + 规则拖拽排序
func TestNodeMapAPI(t *testing.T) {
	a := &App{
		state:   AppState{ProxyGroups: []ProxyGroup{{Name: "游戏组", Type: "select", Proxies: []string{"节点A"}}}},
		proxies: []string{"节点A", "节点B"},
	}
	defer setTestApp(t, a)()
	rec := getJSON(t, apiNodeMap, "/api/nodemap")
	if !strings.Contains(rec.Body.String(), "游戏组") || !strings.Contains(rec.Body.String(), "节点选择") {
		t.Fatalf("节点地图应含自定义组与内置组：%s", rec.Body.String())
	}
	// 把节点B拖到游戏组
	rec = postJSON(t, apiNodeMap, "/api/nodemap", `{"node":"节点B","group":"游戏组"}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("拖节点进组应 ok：%s", rec.Body.String())
	}
	found := false
	for _, p := range a.state.ProxyGroups[0].Proxies {
		if p == "节点B" {
			found = true
		}
	}
	if !found {
		t.Fatal("节点B 应已进游戏组")
	}
}

func TestRulesOrderAPI(t *testing.T) {
	a := &App{dataDir: t.TempDir(), state: AppState{RuleItems: []RuleItem{
		{Type: "DOMAIN", Value: "a.com", Action: "DIRECT", Enabled: true},
		{Type: "DOMAIN", Value: "b.com", Action: "PROXY", Enabled: true},
	}}}
	defer setTestApp(t, a)()
	rec := postJSON(t, apiRulesOrder, "/api/rules-order", `{"order":[1,0]}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("规则重排应 ok：%s", rec.Body.String())
	}
	if a.state.RuleItems[0].Value != "b.com" {
		t.Fatalf("重排后第一条应为 b.com，实际 %+v", a.state.RuleItems)
	}
	rec = postJSON(t, apiRulesOrder, "/api/rules-order", `{"order":[0,0]}`)
	if strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatal("重复下标应拒绝")
	}
}

// D① 规则数据源 + lite
func TestGeoFilesFor(t *testing.T) {
	if got := geoFilesFor("meta", false); len(got) != 2 || got[1] != "geoip.metadb" {
		t.Fatalf("meta 默认应下 geosite.dat + geoip.metadb：%v", got)
	}
	if got := geoFilesFor("loyalsoldier", false); len(got) != 2 || got[1] != "geoip.dat" {
		t.Fatalf("loyalsoldier 应下 geosite.dat + geoip.dat：%v", got)
	}
	if got := geoFilesFor("meta", true); len(got) != 1 || got[0] != "geoip.dat" {
		t.Fatalf("lite 只下 geoip.dat：%v", got)
	}
	if geoSourceBase("loyalsoldier") != loyalsoldierBase {
		t.Fatal("loyalsoldier 源地址不对")
	}
	if geoSourceBase("meta") != geodataReleaseBase {
		t.Fatal("meta 源地址不对")
	}
	rules := liteRules(true)
	joined := strings.Join(rules, "\n")
	if strings.Contains(joined, "GEOSITE") && !strings.Contains(joined, "GEOSITE,PRIVATE") {
		t.Fatal("lite 规则不应含 GEOSITE 分类规则（PRIVATE 除外）")
	}
	if !strings.Contains(joined, "GEOIP,CN,DIRECT") {
		t.Fatal("lite 规则应保留 GEOIP CN 直连")
	}
}

// D② iCloud：没装就明确报未安装；局域网同步状态接口
func TestICloudDirEnv(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("JCCLASH_ICLOUD_DIR", dir)
	if got := icloudDir(); got != dir {
		t.Fatalf("环境变量指定的 iCloud 目录应返回，实际 %q", got)
	}
}

func TestCloudSyncV2LANStatus(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{LANSyncEnabled: false}})()
	rec := postJSON(t, apiCloudSyncV2, "/api/cloudsync2", `{"action":"lan-status"}`)
	v := decodeOK(t, rec)
	if v["ok"] != true || v["port"] != float64(18084) {
		t.Fatalf("局域网同步状态应 ok 且端口 18084：%s", rec.Body.String())
	}
	rec = postJSON(t, apiCloudSyncV2, "/api/cloudsync2", `{"action":"icloud-status"}`)
	if !strings.Contains(rec.Body.String(), "installed") {
		t.Fatalf("iCloud 状态应返回 installed 字段：%s", rec.Body.String())
	}
	// 没装 iCloud 时 push 应明确报错，不假装同步了
	t.Setenv("JCCLASH_ICLOUD_DIR", "")
	rec = postJSON(t, apiCloudSyncV2, "/api/cloudsync2", `{"action":"icloud-push","password":"1234"}`)
	if strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatal("没装 iCloud 时 push 不应成功")
	}
}

// 设置回显：v2.3.5 新设置能保存能读回
func TestSettingsV235(t *testing.T) {
	a := &App{dataDir: t.TempDir(), state: AppState{}}
	defer setTestApp(t, a)()
	rec := postJSON(t, apiSettings, "/api/settings", `{"mcp_enabled":true,"traffic_switch_enabled":true,"traffic_switch_mb":500,"node_dns_on_switch":true}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("v2.3.5 设置应保存：%s", rec.Body.String())
	}
	rec = getJSON(t, apiSettings, "/api/settings")
	v := decodeOK(t, rec)
	if v["mcp_enabled"] != true || v["traffic_switch_mb"] != float64(500) {
		t.Fatalf("v2.3.5 设置应回显：%s", rec.Body.String())
	}
	rec = postJSON(t, apiSettings, "/api/settings", `{"traffic_switch_mb":-5}`)
	if strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatal("非法流量阈值应拒绝")
	}
}

// 订阅差异接口：没更新过时 has_diff=false
func TestSubDiffEmpty(t *testing.T) {
	defer setTestApp(t, &App{})()
	rec := getJSON(t, apiSubDiff, "/api/sub-diff")
	if !strings.Contains(rec.Body.String(), `"has_diff":false`) {
		t.Fatalf("没更新过应 has_diff=false：%s", rec.Body.String())
	}
}

// 测速历史接口：空时返回空表
func TestDelayHistoryEmpty(t *testing.T) {
	defer setTestApp(t, &App{})()
	rec := getJSON(t, apiDelayHistory, "/api/delay-history")
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("测速历史接口应 ok：%s", rec.Body.String())
	}
}
