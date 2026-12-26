package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// extractTestCore：把内嵌的核心二进制解压到测试 App 的核心目录，
// 让 writeCoreConfig 里的 mihomo -t 真跑起来（而不是缺二进制退回保底规则）。
func extractTestCore(t *testing.T, a *App) {
	t.Helper()
	defer setTestApp(t, a)()
	if err := extractCore(); err != nil {
		t.Fatalf("解压测试核心失败: %v", err)
	}
}

func TestValidRuleItem(t *testing.T) {
	known := map[string]bool{"节点A": true, "节点选择": true, "自动选择": true, "GLOBAL": true}
	sets := map[string]bool{"ads-reject": true}
	valid := []RuleItem{
		{Type: "DOMAIN", Value: "example.com", Action: "DIRECT", Enabled: true},
		{Type: "DOMAIN-SUFFIX", Value: "example.com", Action: "PROXY", Enabled: true},
		{Type: "DOMAIN-SUFFIX", Value: "*.example.com", Action: "REJECT", Enabled: true},
		{Type: "DOMAIN-KEYWORD", Value: "ads", Action: "REJECT", Enabled: true},
		{Type: "IP-CIDR", Value: "203.0.113.0/24", Action: "DIRECT", Enabled: true},
		{Type: "IP-CIDR6", Value: "2001:db8::/32", Action: "PROXY", Enabled: true},
		{Type: "GEOIP", Value: "CN", Action: "DIRECT", Enabled: true},
		{Type: "GEOIP", Value: "private", Action: "DIRECT", Enabled: true},
		{Type: "GEOSITE", Value: "category-ads-all", Action: "REJECT", Enabled: true},
		{Type: "USER-AGENT", Value: ".*Chrome.*", Action: "PROXY", Enabled: true},
		{Type: "URL-REGEX", Value: `^https?://.*\.google\.com/.*`, Action: "PROXY", Enabled: true},
		{Type: "PROCESS-NAME", Value: "chrome.exe", Action: "DIRECT", Enabled: true},
		{Type: "PROCESS-NAME", Value: "Some App.exe", Action: "DIRECT", Enabled: true},
		{Type: "RULE-SET", Value: "ads-reject", Action: "REJECT", Enabled: true},
		{Type: "DOMAIN-SUFFIX", Value: "example.com", Action: "节点A", Enabled: true},
	}
	for _, it := range valid {
		if err := validRuleItem(it, known, sets); err != nil {
			t.Errorf("应合法 %+v，却报错：%v", it, err)
		}
	}
	invalid := []RuleItem{
		{Type: "DOMAIN", Value: "not a domain", Action: "DIRECT"},
		{Type: "DOMAIN", Value: "localhost", Action: "DIRECT"},       // 没点，不是域名
		{Type: "DOMAIN-SUFFIX", Value: "", Action: "DIRECT"},
		{Type: "DOMAIN-SUFFIX", Value: "a,b.com", Action: "DIRECT"}, // 逗号写不进规则行
		{Type: "IP-CIDR", Value: "2001:db8::/32", Action: "DIRECT"}, // v6 不能进 IP-CIDR
		{Type: "IP-CIDR6", Value: "10.0.0.0/8", Action: "DIRECT"},   // v4 不能进 IP-CIDR6
		{Type: "IP-CIDR", Value: "10.0.0.0", Action: "DIRECT"},      // 没掩码
		{Type: "GEOIP", Value: "CHN", Action: "DIRECT"},             // 不是两位码
		{Type: "GEOIP", Value: "C!", Action: "DIRECT"},
		{Type: "GEOSITE", Value: "category ads", Action: "REJECT"}, // 空格
		{Type: "URL-REGEX", Value: "([", Action: "PROXY"},          // 正则不合法
		{Type: "USER-AGENT", Value: "a,b", Action: "PROXY"},         // 逗号
		{Type: "RULE-SET", Value: "no-such-set", Action: "REJECT"},  // 没订阅这个集
		{Type: "DOMAIN", Value: "example.com", Action: "不存在的节点"},
		{Type: "DOMAIN", Value: "example.com", Action: ""},
		{Type: "UNKNOWN", Value: "example.com", Action: "DIRECT"},
	}
	for _, it := range invalid {
		if err := validRuleItem(it, known, sets); err == nil {
			t.Errorf("应非法 %+v，却通过了", it)
		}
	}
}

// TestRuleItemLine：生成顺序与内容（直连 + 拒绝 + 节点名目标 + PROXY 翻组名）。
func TestRuleItemLine(t *testing.T) {
	known := map[string]bool{"节点A": true, "节点选择": true}
	sets := map[string]bool{"ads-reject": true}
	items := []RuleItem{
		{Type: "DOMAIN-SUFFIX", Value: "example.com", Action: "DIRECT", Enabled: true},
		{Type: "IP-CIDR", Value: "203.0.113.0/24", Action: "REJECT", Enabled: true},
		{Type: "DOMAIN", Value: "a.com", Action: "PROXY", Enabled: true},
		{Type: "DOMAIN", Value: "b.com", Action: "节点A", Enabled: true},
		{Type: "RULE-SET", Value: "ads-reject", Action: "REJECT", Enabled: true},
		{Type: "DOMAIN", Value: "off.com", Action: "DIRECT", Enabled: false}, // 关了不写
		{Type: "DOMAIN", Value: "bad value", Action: "DIRECT", Enabled: true}, // 坏的跳过
	}
	lines := ruleItemsToLines(items, known, sets)
	want := []string{
		"DOMAIN-SUFFIX,example.com,DIRECT",
		"IP-CIDR,203.0.113.0/24,REJECT,no-resolve",
		"DOMAIN,a.com,节点选择",
		"DOMAIN,b.com,节点A",
		"RULE-SET,ads-reject,REJECT",
	}
	if len(lines) != len(want) {
		t.Fatalf("规则行数不对：%v", lines)
	}
	for i, w := range want {
		if lines[i] != w {
			t.Errorf("第 %d 行应为 %q，实际 %q", i, w, lines[i])
		}
	}
}

// TestRulesTextRoundTrip：导出 → 导入往返一致（停用状态也保留）。
func TestRulesTextRoundTrip(t *testing.T) {
	known := map[string]bool{"节点A": true, "节点选择": true}
	items := []RuleItem{
		{Type: "DOMAIN-SUFFIX", Value: "example.com", Action: "DIRECT", Enabled: true},
		{Type: "IP-CIDR", Value: "10.0.0.0/8", Action: "REJECT", Enabled: true},
		{Type: "PROCESS-NAME", Value: "chrome.exe", Action: "PROXY", Enabled: false},
		{Type: "GEOIP", Value: "CN", Action: "DIRECT", Enabled: true},
		{Type: "URL-REGEX", Value: `^https?://.*`, Action: "节点A", Enabled: true},
	}
	text := exportRulesText(items)
	back, added, skipped, _ := parseRulesText(text, known, nil)
	if added != len(items) || skipped != 0 {
		t.Fatalf("往返应全进：added=%d skipped=%d，文本：\n%s", added, skipped, text)
	}
	for i, it := range items {
		got := normalizeRuleItem(back[i])
		want := normalizeRuleItem(it)
		if got != want {
			t.Errorf("第 %d 条往返不一致：want %+v got %+v", i, want, got)
		}
	}
	// 导出里停用的那行应带 # 前缀
	if !strings.Contains(text, "# PROCESS-NAME,chrome.exe,PROXY") {
		t.Errorf("停用的规则导出时应加 #：\n%s", text)
	}
}

// TestParseRulesTextSkipsBad：坏行跳过并计数，好行照进。
func TestParseRulesTextSkipsBad(t *testing.T) {
	known := map[string]bool{"节点选择": true}
	text := `# 注释行
DOMAIN-SUFFIX,example.com,DIRECT
坏行没有逗号
DOMAIN,not a domain,DIRECT
IP-CIDR,10.0.0.0/8,REJECT
DOMAIN-SUFFIX,example.com,DIRECT
// 另一条注释
DOMAIN-KEYWORD,ads,REJECT
`
	items, added, skipped, notes := parseRulesText(text, known, nil)
	if added != 3 {
		t.Fatalf("应导入 3 条，实际 %d：%v", added, items)
	}
	if skipped != 3 { // 坏行 + 坏域名 + 重复
		t.Fatalf("应跳过 3 行，实际 %d（%v）", skipped, notes)
	}
	if items[0].Type != "DOMAIN-SUFFIX" || items[0].Value != "example.com" {
		t.Errorf("第一条不对：%+v", items[0])
	}
}

// TestMigrateLegacyCustomRules：旧 CustomRules 迁移，老数据不丢。
func TestMigrateLegacyCustomRules(t *testing.T) {
	old := []CustomRule{
		{Kind: "site", Value: "*.example.com", Action: "DIRECT"},
		{Kind: "app", Value: "chrome.exe", Action: "PROXY"},
		{Kind: "site", Value: "bad value", Action: "DIRECT"}, // 坏的丢掉
		{Kind: "other", Value: "x.com", Action: "DIRECT"},    // 未知类型丢掉
	}
	got := migrateCustomRules(old)
	if len(got) != 2 {
		t.Fatalf("应迁移 2 条，实际 %+v", got)
	}
	if got[0].Type != "DOMAIN-SUFFIX" || got[0].Value != "example.com" || got[0].Action != "DIRECT" || !got[0].Enabled {
		t.Errorf("第一条迁移不对：%+v", got[0])
	}
	if got[1].Type != "PROCESS-NAME" || got[1].Value != "chrome.exe" {
		t.Errorf("第二条迁移不对：%+v", got[1])
	}
	// 空列表不迁移、不出错
	if got := migrateCustomRules(nil); len(got) != 0 {
		t.Errorf("空输入应返回空，实际 %v", got)
	}
}

// TestCountRuleSetEntries：规则集内容解析（yaml payload / 纯文本 / 各 behavior）。
func TestCountRuleSetEntries(t *testing.T) {
	yamlAds := `payload:
  - DOMAIN-SUFFIX,example.com
  - DOMAIN,login.example.net
  - DOMAIN-SUFFIX,foo.com
`
	n, format, err := countRuleSetEntries([]byte(yamlAds), "classical")
	if err != nil || n != 3 || format != "yaml" {
		t.Fatalf("classical yaml 应数出 3 条 yaml，实际 n=%d format=%q err=%v", n, format, err)
	}
	textDomains := "# 注释\n+.example.com\nexample.org\n\nbad value with space\n"
	n, format, err = countRuleSetEntries([]byte(textDomains), "domain")
	if err != nil || n != 2 || format != "text" {
		t.Fatalf("domain 文本应数出 2 条 text，实际 n=%d format=%q err=%v", n, format, err)
	}
	textCIDR := "10.0.0.0/8\n2001:db8::/32\nnot-an-ip\n"
	n, format, err = countRuleSetEntries([]byte(textCIDR), "ipcidr")
	if err != nil || n != 2 || format != "text" {
		t.Fatalf("ipcidr 文本应数出 2 条，实际 n=%d format=%q err=%v", n, format, err)
	}
	// 空内容 / 全是坏行 → 报错（不覆盖旧缓存）
	if _, _, err := countRuleSetEntries([]byte(""), "domain"); err == nil {
		t.Error("空内容应报错")
	}
	if _, _, err := countRuleSetEntries([]byte("not a domain\nno dots here\n"), "domain"); err == nil {
		t.Error("全是坏行应报错")
	}
	// behavior 不符：domain 列表里全是 CIDR
	if _, _, err := countRuleSetEntries([]byte("10.0.0.0/8\n"), "domain"); err == nil {
		t.Error("domain 行为收到 CIDR 应报错")
	}
}

// TestRuleSetPresets：内置预设 URL 与 behavior 齐全、名字合法。
func TestRuleSetPresets(t *testing.T) {
	if len(ruleSetPresets) == 0 {
		t.Fatal("内置预设不能为空")
	}
	seen := map[string]bool{}
	for _, p := range ruleSetPresets {
		if err := validRuleSetSub(p, seen); err != nil {
			t.Errorf("预设 %q 不合法：%v", p.Name, err)
		}
		seen[p.Name] = true
		if p.Desc == "" {
			t.Errorf("预设 %q 缺少说明", p.Name)
		}
	}
}

// TestWriteCoreConfigRulesOrder：直连 + 拒绝规则在生成的 YAML 里顺序与内容正确，
// 且落在分应用/按网站选节点之后、内置规则之前。
func TestWriteCoreConfigRulesOrder(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir}
	if err := os.MkdirAll(a.coreWorkDir(), 0755); err != nil {
		t.Fatalf("建核心目录失败: %v", err)
	}
	a.state = AppState{
		Mode: "direct", // 直连模式：不碰地理库，单测只验规则生成（mihomo -t 真校验）
		RuleItems: []RuleItem{
			{Type: "DOMAIN-SUFFIX", Value: "example.com", Action: "DIRECT", Enabled: true},
			{Type: "DOMAIN", Value: "blocked.com", Action: "REJECT", Enabled: true},
			{Type: "DOMAIN", Value: "off.com", Action: "DIRECT", Enabled: false},
		},
	}
	extractTestCore(t, a)
	proxies := []interface{}{map[string]interface{}{"name": "节点A", "type": "socks5", "server": "127.0.0.1", "port": 1080}}
	if err := a.writeCoreConfig(proxies, []string{"节点A"}); err != nil {
		t.Fatalf("writeCoreConfig 失败: %v", err)
	}
	data, err := os.ReadFile(filepath.Join(a.coreWorkDir(), "config.yaml"))
	if err != nil {
		t.Fatalf("读 config.yaml 失败: %v", err)
	}
	yamlText := string(data)
	direct := strings.Index(yamlText, "DOMAIN-SUFFIX,example.com,DIRECT")
	reject := strings.Index(yamlText, "DOMAIN,blocked.com,REJECT")
	match := strings.Index(yamlText, "MATCH,")
	if direct < 0 {
		t.Fatalf("生成的配置里没有直连规则：\n%s", yamlText)
	}
	if reject < 0 {
		t.Fatalf("生成的配置里没有拒绝规则：\n%s", yamlText)
	}
	if match < 0 {
		t.Fatalf("生成的配置里没有兜底 MATCH：\n%s", yamlText)
	}
	if !(direct < reject && reject < match) {
		t.Errorf("规则顺序不对：直连(%d) 应在拒绝(%d) 之前、拒绝在兜底(%d) 之前", direct, reject, match)
	}
	if strings.Contains(yamlText, "off.com") {
		t.Error("关掉的规则不应写进配置")
	}
}

// TestWriteCoreConfigRuleProviders：已下载的规则集写进 rule-providers，
// RULE-SET 行引用它；没下载好的不写。
func TestWriteCoreConfigRuleProviders(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir}
	if err := os.MkdirAll(a.ruleSetDir(), 0755); err != nil {
		t.Fatalf("建规则集目录失败: %v", err)
	}
	// 只给 ads-reject 写缓存文件，other-set 没下载
	if err := os.WriteFile(a.ruleSetPath("ads-reject"), []byte("payload:\n  - '+.example.com'\n"), 0644); err != nil {
		t.Fatalf("写假缓存失败: %v", err)
	}
	a.state = AppState{
		Mode: "rule", // 懒人规则：rule-providers 只在这个模式下写进配置
		RuleSets: []RuleSetSub{
			{Name: "ads-reject", URL: "https://example.com/reject.yaml", Behavior: "classical", Format: "yaml"},
			{Name: "other-set", URL: "https://example.com/other.txt", Behavior: "domain"},
		},
		RuleItems: []RuleItem{
			{Type: "RULE-SET", Value: "ads-reject", Action: "REJECT", Enabled: true},
			{Type: "RULE-SET", Value: "other-set", Action: "REJECT", Enabled: true},
		},
	}
	extractTestCore(t, a)
	proxies := []interface{}{map[string]interface{}{"name": "节点A", "type": "socks5", "server": "127.0.0.1", "port": 1080}}
	if err := a.writeCoreConfig(proxies, []string{"节点A"}); err != nil {
		t.Fatalf("writeCoreConfig 失败: %v", err)
	}
	data, err := os.ReadFile(filepath.Join(a.coreWorkDir(), "config.yaml"))
	if err != nil {
		t.Fatalf("读 config.yaml 失败: %v", err)
	}
	yamlText := string(data)
	if !strings.Contains(yamlText, "RULE-SET,ads-reject,REJECT") {
		t.Fatalf("应有 RULE-SET,ads-reject,REJECT：\n%s", yamlText)
	}
	if strings.Contains(yamlText, "other-set") {
		t.Errorf("没下载好的订阅不应出现在配置里：\n%s", yamlText)
	}
	if !strings.Contains(yamlText, "rule-providers:") || !strings.Contains(yamlText, "ads-reject:") {
		t.Errorf("应有 rule-providers.ads-reject：\n%s", yamlText)
	}
	if !strings.Contains(yamlText, "interval: 86400") {
		t.Errorf("rule-provider 应每天更新（interval 86400）：\n%s", yamlText)
	}
}

// TestRulesMove：上移/下移换算（move 接口的 To 是最终位置）。
func TestRulesMoveAPI(t *testing.T) {
	a := &App{dataDir: t.TempDir(), state: AppState{RuleItems: []RuleItem{
		{Type: "DOMAIN", Value: "a.com", Action: "DIRECT", Enabled: true},
		{Type: "DOMAIN", Value: "b.com", Action: "DIRECT", Enabled: true},
		{Type: "DOMAIN", Value: "c.com", Action: "DIRECT", Enabled: true},
		{Type: "DOMAIN", Value: "d.com", Action: "DIRECT", Enabled: true},
	}}}
	defer setTestApp(t, a)()
	// 把 a.com 移到第 3 位（最终位置 2）
	rec := postJSON(t, apiRules, "/api/rules", `{"action":"move","index":0,"to":2}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("move 应 ok：%s", rec.Body.String())
	}
	if a.state.RuleItems[2].Value != "a.com" {
		t.Fatalf("a.com 应在第 3 位，实际 %+v", a.state.RuleItems)
	}
	// 把 d.com 移到首位
	rec = postJSON(t, apiRules, "/api/rules", `{"action":"move","index":3,"to":0}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("move 应 ok：%s", rec.Body.String())
	}
	if a.state.RuleItems[0].Value != "d.com" {
		t.Fatalf("d.com 应在首位，实际 %+v", a.state.RuleItems)
	}
}

// TestRulesAPIAddDeleteToggle：增删开关走 /api/rules，非法规则被拦。
func TestRulesAPIAddDeleteToggle(t *testing.T) {
	a := &App{dataDir: t.TempDir(), state: AppState{}}
	defer setTestApp(t, a)()
	rec := postJSON(t, apiRules, "/api/rules", `{"action":"add","rule":{"type":"DOMAIN-SUFFIX","value":"example.com","action":"DIRECT"}}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatalf("add 应 ok：%s", rec.Body.String())
	}
	if len(a.state.RuleItems) != 1 || !a.state.RuleItems[0].Enabled {
		t.Fatalf("加完应有 1 条启用规则：%+v", a.state.RuleItems)
	}
	// 非法规则被拦
	rec = postJSON(t, apiRules, "/api/rules", `{"action":"add","rule":{"type":"DOMAIN","value":"bad value","action":"DIRECT"}}`)
	if strings.Contains(rec.Body.String(), `"ok":true`) {
		t.Fatal("坏规则应被拒绝")
	}
	// 开关
	rec = postJSON(t, apiRules, "/api/rules", `{"action":"toggle","index":0}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) || a.state.RuleItems[0].Enabled {
		t.Fatalf("toggle 应关掉规则：%s / %+v", rec.Body.String(), a.state.RuleItems)
	}
	// 删除
	rec = postJSON(t, apiRules, "/api/rules", `{"action":"delete","index":0}`)
	if !strings.Contains(rec.Body.String(), `"ok":true`) || len(a.state.RuleItems) != 0 {
		t.Fatalf("delete 应清空：%s / %+v", rec.Body.String(), a.state.RuleItems)
	}
}

// TestExplainRulePathItems：规则路径可视化认新结构（域名命中、IP 命中、未命中注明高级规则）。
func TestExplainRulePathItems(t *testing.T) {
	items := []RuleItem{
		{Type: "DOMAIN-SUFFIX", Value: "example.com", Action: "DIRECT", Enabled: true},
		{Type: "IP-CIDR", Value: "203.0.113.0/24", Action: "REJECT", Enabled: true},
		{Type: "GEOSITE", Value: "category-ads-all", Action: "REJECT", Enabled: true},
	}
	steps := explainRulePathItems("www.example.com", nil, items, "节点A", false)
	if steps[len(steps)-1].Result != "DIRECT" {
		t.Fatalf("www.example.com 应命中直连，实际 %+v", steps)
	}
	steps = explainRulePathItems("203.0.113.5", nil, items, "节点A", false)
	if steps[len(steps)-1].Result != "REJECT" {
		t.Fatalf("203.0.113.5 应命中拒绝，实际 %+v", steps)
	}
	steps = explainRulePathItems("other.org", nil, items, "节点A", false)
	joined := ""
	for _, s := range steps {
		joined += s.Rule + "|"
	}
	if !strings.Contains(joined, "核心内匹配") {
		t.Errorf("未命中时应注明有高级规则在核心内匹配：%s", joined)
	}
}
