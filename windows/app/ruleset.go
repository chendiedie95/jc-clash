// ruleset.go：小火箭式规则支持（v2.3.8，见任务“规则支持”）。
//
// 结构化规则（RuleItem）+ 规则集订阅（RuleSetSub，mihomo rule-providers）。
// 兼容旧版：AppState.CustomRules（Kind app/site）在加载时迁移成 RuleItem，
// 老数据不丢；/api/custom-rules 仍可用（按新模型读写）。
package main

import (
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// ================= 规则模型 =================

// 规则类型（小火箭/Clash 通用写法）。
const (
	ruleTypeDomain       = "DOMAIN"
	ruleTypeDomainSuffix = "DOMAIN-SUFFIX"
	ruleTypeDomainKey    = "DOMAIN-KEYWORD"
	ruleTypeIPCIDR       = "IP-CIDR"
	ruleTypeIPCIDR6      = "IP-CIDR6"
	ruleTypeGEOIP        = "GEOIP"
	ruleTypeGEOSITE      = "GEOSITE"
	ruleTypeUserAgent    = "USER-AGENT"
	ruleTypeURLRegex     = "URL-REGEX"
	ruleTypeProcessName  = "PROCESS-NAME"
	ruleTypeRuleSet      = "RULE-SET"
)

var ruleTypes = map[string]bool{
	ruleTypeDomain: true, ruleTypeDomainSuffix: true, ruleTypeDomainKey: true,
	ruleTypeIPCIDR: true, ruleTypeIPCIDR6: true, ruleTypeGEOIP: true,
	ruleTypeGEOSITE: true, ruleTypeUserAgent: true, ruleTypeURLRegex: true,
	ruleTypeProcessName: true, ruleTypeRuleSet: true,
}

// RuleItem 一条结构化规则：类型 + 匹配值 + 策略 + 单独开关；顺序即优先级。
type RuleItem struct {
	Type    string `json:"type"`    // 见 ruleTypes
	Value   string `json:"value"`   // 域名 / CIDR / 国家码 / 分类 / 正则 / 进程名 / 规则集名
	Action  string `json:"action"`  // DIRECT / PROXY / REJECT / 具体节点名 / 策略组名
	Enabled bool   `json:"enabled"` // 关了不写进配置
}

// RuleSetSub 一条规则集订阅（远程规则列表，走 mihomo rule-providers）。
type RuleSetSub struct {
	Name      string `json:"name"`                 // 订阅名，也是 provider 名与 RULE-SET 引用名
	URL       string `json:"url"`                  // 远程列表地址
	Behavior  string `json:"behavior"`             // domain / ipcidr / classical
	Format    string `json:"format,omitempty"`     // yaml / text（按下载内容自动识别）
	UpdatedAt int64  `json:"updated_at"`           // 上次更新成功的时间戳
	Count     int    `json:"count"`                // 上次更新时数到的有效条目数
	Error     string `json:"error,omitempty"`      // 上次更新失败的原因（失败时保留旧缓存）
	Desc      string `json:"desc,omitempty"`       // 展示用说明（预设自带）
}

// ruleSetPresets 内置常用订阅备选（URL 均已核实可下载，2026-12-27 沙箱实测）：
// Loyalsoldier 三个纯文本域名列表（behavior domain，format text），
// blackmatrix7 去广告 yaml（behavior classical，format yaml）。
var ruleSetPresets = []RuleSetSub{
	{Name: "ads-reject", URL: "https://raw.githubusercontent.com/Loyalsoldier/v2ray-rules-dat/release/reject-list.txt", Behavior: "domain", Desc: "去广告（Loyalsoldier 拦截列表，约 4.5MB）"},
	{Name: "proxy-domains", URL: "https://raw.githubusercontent.com/Loyalsoldier/v2ray-rules-dat/release/proxy-list.txt", Behavior: "domain", Desc: "代理域名（Loyalsoldier 需代理列表）"},
	{Name: "direct-domains", URL: "https://raw.githubusercontent.com/Loyalsoldier/v2ray-rules-dat/release/direct-list.txt", Behavior: "domain", Desc: "直连域名（Loyalsoldier 直连列表）"},
	{Name: "ads-blackmatrix7", URL: "https://raw.githubusercontent.com/blackmatrix7/ios_rule_script/master/rule/Clash/Advertising/Advertising.yaml", Behavior: "classical", Desc: "去广告（blackmatrix7 广告规则，混合类型）"},
}

// ================= 迁移与生效列表 =================

// migrateCustomRules：旧 CustomRules（app/site）→ RuleItem（新结构）。
// 无效的旧条目跳过；返回的新列表默认全部启用。
func migrateCustomRules(rules []CustomRule) []RuleItem {
	var out []RuleItem
	for _, cr := range rules {
		it := RuleItem{Enabled: true, Action: cr.Action}
		switch cr.Kind {
		case "app":
			it.Type = ruleTypeProcessName
		case "site":
			it.Type = ruleTypeDomainSuffix
		default:
			continue
		}
		it.Value = strings.TrimSpace(cr.Value)
		if it.Type == ruleTypeDomainSuffix {
			it.Value = strings.TrimPrefix(strings.TrimPrefix(it.Value, "*."), ".")
		}
		if err := validRuleItem(it, nil, nil); err != nil {
			continue
		}
		out = append(out, it)
	}
	return out
}

// migrateLegacyRulesLocked：RuleItems 为空且 CustomRules 非空时迁移一次，
// 迁移完清掉 CustomRules（避免两份规则重复生效）。调用方须持 a.mu。
func (a *App) migrateLegacyRulesLocked() bool {
	if len(a.state.RuleItems) > 0 || len(a.state.CustomRules) == 0 {
		return false
	}
	a.state.RuleItems = migrateCustomRules(a.state.CustomRules)
	a.state.CustomRules = nil
	return true
}

// effectiveRuleItemsLocked：当前生效的规则列表（新结构优先，旧数据即时迁移视图）。
// 调用方须持 a.mu；返回的是副本，调用方改了不影响 state。
func (a *App) effectiveRuleItemsLocked() []RuleItem {
	if len(a.state.RuleItems) > 0 {
		return append([]RuleItem{}, a.state.RuleItems...)
	}
	return migrateCustomRules(a.state.CustomRules)
}

// ruleItemToCustomRule：新规则 → 旧 CustomRule 视图（只给 /api/custom-rules 兼容用）。
func ruleItemToCustomRule(it RuleItem) (CustomRule, bool) {
	switch it.Type {
	case ruleTypeProcessName:
		return CustomRule{Kind: "app", Value: it.Value, Action: it.Action}, true
	case ruleTypeDomainSuffix:
		return CustomRule{Kind: "site", Value: it.Value, Action: it.Action}, true
	default:
		return CustomRule{}, false
	}
}

// customRuleToItem：旧 CustomRule → 新 RuleItem（只给 /api/custom-rules 兼容用）。
func customRuleToItem(cr CustomRule) RuleItem {
	it := RuleItem{Enabled: true, Action: cr.Action, Value: strings.TrimSpace(cr.Value)}
	if cr.Kind == "app" {
		it.Type = ruleTypeProcessName
	} else {
		it.Type = ruleTypeDomainSuffix
		it.Value = strings.TrimPrefix(strings.TrimPrefix(it.Value, "*."), ".")
	}
	return it
}

// ================= 校验 =================

var (
	domainLabelRe = regexp.MustCompile(`^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$`)
	geositeNameRe  = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]*$`)
	ruleSetNameRe  = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$`)
	countryCodeRe  = regexp.MustCompile(`^[A-Z]{2}$`)
)

// validDomain：域名校验（不含通配符前缀；标签只含字母数字与中划线，至少一个点）。
func validDomain(v string) bool {
	if len(v) == 0 || len(v) > 253 || strings.ContainsAny(v, " \t\r\n,/") {
		return false
	}
	if !strings.Contains(v, ".") {
		return false
	}
	for _, label := range strings.Split(v, ".") {
		if !domainLabelRe.MatchString(label) {
			return false
		}
	}
	return true
}

// validRuleItem 校验一条规则。known 为空时只允许 DIRECT/PROXY/REJECT 三种动作
// （节点名动作需 known 里有该节点/组才放行）；ruleSetNames 为空时 RULE-SET
// 类型一律拒绝（订阅名对不上就不能引用）。
func validRuleItem(it RuleItem, known map[string]bool, ruleSetNames map[string]bool) error {
	if !ruleTypes[it.Type] {
		return fmt.Errorf("未知规则类型 %q", it.Type)
	}
	v := strings.TrimSpace(it.Value)
	if v == "" {
		return fmt.Errorf("匹配值不能为空")
	}
	if strings.ContainsAny(v, "\r\n") {
		return fmt.Errorf("匹配值不能换行")
	}
	// 规则行是逗号分隔，值里不能有逗号（URL-REGEX/USER-AGENT 里的逗号也写不进去）
	if strings.Contains(v, ",") {
		return fmt.Errorf("匹配值不能含逗号")
	}
	switch it.Type {
	case ruleTypeDomain, ruleTypeDomainSuffix:
		d := strings.TrimPrefix(strings.TrimPrefix(v, "*."), ".")
		if !validDomain(d) {
			return fmt.Errorf("请填有效域名，如 example.com")
		}
	case ruleTypeDomainKey:
		if strings.ContainsAny(v, " \t/") {
			return fmt.Errorf("域名关键字不能含空格或斜杠")
		}
	case ruleTypeIPCIDR:
		ip, _, err := net.ParseCIDR(v)
		if err != nil || ip == nil || strings.Contains(v, ":") {
			return fmt.Errorf("请填 IPv4 CIDR，如 203.0.113.0/24")
		}
	case ruleTypeIPCIDR6:
		ip, _, err := net.ParseCIDR(v)
		if err != nil || ip == nil || !strings.Contains(v, ":") {
			return fmt.Errorf("请填 IPv6 CIDR，如 2001:db8::/32")
		}
	case ruleTypeGEOIP:
		if strings.ToUpper(v) != "PRIVATE" && !countryCodeRe.MatchString(strings.ToUpper(v)) {
			return fmt.Errorf("GEOIP 请填两位国家码（如 CN、US）或 PRIVATE")
		}
	case ruleTypeGEOSITE:
		if !geositeNameRe.MatchString(v) {
			return fmt.Errorf("GEOSITE 分类名只能是字母、数字、中划线、下划线")
		}
	case ruleTypeUserAgent, ruleTypeURLRegex:
		if _, err := regexp.Compile(v); err != nil {
			return fmt.Errorf("正则写错了：%v", err)
		}
	case ruleTypeProcessName:
		// 进程名允许空格（如 "Some App.exe"），只禁逗号与换行（上面已拦）
	case ruleTypeRuleSet:
		if ruleSetNames == nil || !ruleSetNames[v] {
			return fmt.Errorf("没有名叫 %q 的规则集订阅，先订阅再引用", v)
		}
	}
	switch it.Action {
	case "DIRECT", "PROXY", "REJECT":
		return nil
	default:
		if known != nil && known[it.Action] {
			return nil
		}
		return fmt.Errorf("策略只能是 DIRECT、PROXY、REJECT 或已有的节点/策略组名")
	}
}

// normalizeRuleItem：去空白、统一大小写（类型/国家码大写，域名小写）。
func normalizeRuleItem(it RuleItem) RuleItem {
	it.Type = strings.ToUpper(strings.TrimSpace(it.Type))
	it.Value = strings.TrimSpace(it.Value)
	it.Action = strings.TrimSpace(it.Action)
	switch it.Type {
	case ruleTypeDomain, ruleTypeDomainSuffix:
		it.Value = strings.ToLower(strings.TrimPrefix(strings.TrimPrefix(it.Value, "*."), "."))
	case ruleTypeDomainKey:
		it.Value = strings.ToLower(it.Value)
	case ruleTypeGEOIP:
		it.Value = strings.ToUpper(it.Value)
	case ruleTypeGEOSITE:
		// 分类名大小写敏感（GEOSITE,CN 与 geosite,cn 不是一回事），不动
	}
	return it
}

// knownTargetNames：可当规则策略目标的名字（节点名 + 内置/自定义策略组名）。
func (a *App) knownTargetNames() map[string]bool {
	known := map[string]bool{}
	for _, n := range a.proxies {
		known[n] = true
	}
	known[groupName] = true
	known[autoGroupName] = true
	known[globalGroupName] = true
	for _, g := range a.state.ProxyGroups {
		known[g.Name] = true
	}
	return known
}

func (a *App) ruleSetNameSet() map[string]bool {
	m := map[string]bool{}
	for _, s := range a.state.RuleSets {
		m[s.Name] = true
	}
	return m
}

// ================= 生成配置 =================

// ruleTarget：动作 → 写进配置的目标（PROXY 不是真实组名，翻成“节点选择”）。
func ruleTarget(action string) string {
	if action == "PROXY" {
		return groupName
	}
	return action
}

// ruleItemLine：一条规则 → mihomo 规则行。关掉的、无效的返回 ok=false（跳过）。
func ruleItemLine(it RuleItem, known map[string]bool, ruleSetNames map[string]bool) (string, bool) {
	if !it.Enabled {
		return "", false
	}
	it = normalizeRuleItem(it)
	if err := validRuleItem(it, known, ruleSetNames); err != nil {
		return "", false
	}
	tgt := ruleTarget(it.Action)
	switch it.Type {
	case ruleTypeDomain:
		return "DOMAIN," + it.Value + "," + tgt, true
	case ruleTypeDomainSuffix:
		return "DOMAIN-SUFFIX," + it.Value + "," + tgt, true
	case ruleTypeDomainKey:
		return "DOMAIN-KEYWORD," + it.Value + "," + tgt, true
	case ruleTypeIPCIDR:
		return "IP-CIDR," + it.Value + "," + tgt + ",no-resolve", true
	case ruleTypeIPCIDR6:
		return "IP-CIDR6," + it.Value + "," + tgt + ",no-resolve", true
	case ruleTypeGEOIP:
		return "GEOIP," + it.Value + "," + tgt + ",no-resolve", true
	case ruleTypeGEOSITE:
		return "GEOSITE," + it.Value + "," + tgt, true
	case ruleTypeUserAgent:
		return "USER-AGENT," + it.Value + "," + tgt, true
	case ruleTypeURLRegex:
		return "URL-REGEX," + it.Value + "," + tgt, true
	case ruleTypeProcessName:
		return "PROCESS-NAME," + it.Value + "," + tgt, true
	case ruleTypeRuleSet:
		return "RULE-SET," + it.Value + "," + tgt, true
	}
	return "", false
}

// ruleItemsToLines：按用户排的顺序生成规则行（坏规则跳过，不拦住核心）。
func ruleItemsToLines(items []RuleItem, known map[string]bool, ruleSetNames map[string]bool) []string {
	var out []string
	for _, it := range items {
		if line, ok := ruleItemLine(it, known, ruleSetNames); ok {
			out = append(out, line)
		}
	}
	return out
}

// ================= 导入 / 导出 =================

// exportRulesText：导出成文本（每行“类型,匹配值,策略”；停用的行前加 #，导入时认回来）。
func exportRulesText(items []RuleItem) string {
	var b strings.Builder
	for _, it := range items {
		it = normalizeRuleItem(it)
		line := it.Type + "," + it.Value + "," + it.Action
		if !it.Enabled {
			line = "# " + line
		}
		b.WriteString(line + "\n")
	}
	return b.String()
}

// parseRulesText：逐行解析导入文本。返回（新规则，成功数，跳过数，提示）。
// 接受：导出格式、原生 Clash 规则行（3 段）、2 段（缺策略默认 PROXY）；
// # 开头的规则行认作停用；// 与空行跳过；坏行跳过并计数。
func parseRulesText(text string, known map[string]bool, ruleSetNames map[string]bool) ([]RuleItem, int, int, []string) {
	var items []RuleItem
	skipped := 0
	var notes []string
	seen := map[string]bool{}
	for _, raw := range strings.Split(text, "\n") {
		line := strings.TrimSpace(raw)
		if line == "" || strings.HasPrefix(line, "//") {
			continue
		}
		disabled := false
		if strings.HasPrefix(line, "#") {
			rest := strings.TrimSpace(strings.TrimPrefix(line, "#"))
			// 纯注释（不是规则行）直接跳过
			if rest == "" || !strings.Contains(rest, ",") {
				continue
			}
			line = rest
			disabled = true
		}
		parts := strings.Split(line, ",")
		if len(parts) < 2 || len(parts) > 3 {
			skipped++
			if len(notes) < 5 {
				notes = append(notes, "跳过坏行："+raw)
			}
			continue
		}
		it := RuleItem{
			Type:    strings.ToUpper(strings.TrimSpace(parts[0])),
			Value:   strings.TrimSpace(parts[1]),
			Action:  "PROXY",
			Enabled: !disabled,
		}
		if len(parts) == 3 {
			it.Action = strings.ToUpper(strings.TrimSpace(parts[2]))
			// 策略是节点名时大小写要保留（节点名区分大小写）
			if !map[string]bool{"DIRECT": true, "PROXY": true, "REJECT": true}[it.Action] {
				it.Action = strings.TrimSpace(parts[2])
			}
		}
		it = normalizeRuleItem(it)
		if err := validRuleItem(it, known, ruleSetNames); err != nil {
			skipped++
			if len(notes) < 5 {
				notes = append(notes, "跳过坏行："+raw+"（"+err.Error()+"）")
			}
			continue
		}
		key := it.Type + "|" + it.Value + "|" + it.Action
		if seen[key] {
			skipped++
			continue
		}
		seen[key] = true
		items = append(items, it)
	}
	return items, len(items), skipped, notes
}

// ================= 规则集订阅 =================

// ruleSetDir：规则集本地缓存目录（核心工作目录下）。
func (a *App) ruleSetDir() string {
	return filepath.Join(a.coreWorkDir(), "rulesets")
}

// ruleSetPath：某订阅的本地缓存文件（绝对路径，写进 rule-providers 的 path）。
func (a *App) ruleSetPath(name string) string {
	return filepath.Join(a.ruleSetDir(), ruleSetFileBase(name))
}

// ruleSetFileBase：订阅名 → 安全文件名（只留字母数字、中划线、下划线）。
func ruleSetFileBase(name string) string {
	var b strings.Builder
	for _, r := range name {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_' {
			b.WriteRune(r)
		} else {
			b.WriteByte('_')
		}
	}
	s := b.String()
	if s == "" {
		s = "ruleset"
	}
	return s + ".yaml"
}

// countRuleSetEntries：数下载内容里的有效条目，并识别格式（yaml payload / 纯文本）。
// behavior 不符（比如 domain 列表里全是 CIDR）也算错——下载失败不覆盖旧缓存。
func countRuleSetEntries(data []byte, behavior string) (count int, format string, err error) {
	trimmed := strings.TrimSpace(string(data))
	if len(trimmed) == 0 {
		return 0, "", fmt.Errorf("下载的内容是空的")
	}
	if strings.HasPrefix(trimmed, "payload:") {
		var doc struct {
			Payload []string `yaml:"payload"`
		}
		if err := yamlUnmarshal(data, &doc); err != nil {
			return 0, "", fmt.Errorf("yaml 解析失败：%v", err)
		}
		for _, e := range doc.Payload {
			if validRuleSetEntry(strings.TrimSpace(e), behavior) {
				count++
			}
		}
		if count == 0 {
			return 0, "", fmt.Errorf("下载的列表里没有可用的规则条目")
		}
		return count, "yaml", nil
	}
	// 纯文本：一行一条，# 注释与空行跳过
	for _, line := range strings.Split(trimmed, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") || strings.HasPrefix(line, "//") {
			continue
		}
		if validRuleSetEntry(line, behavior) {
			count++
		}
	}
	if count == 0 {
		return 0, "", fmt.Errorf("下载的列表里没有可用的规则条目")
	}
	return count, "text", nil
}

// validRuleSetEntry：一条订阅条目是否符合该 behavior 的内容。
func validRuleSetEntry(entry, behavior string) bool {
	switch behavior {
	case "domain":
		d := strings.TrimPrefix(strings.TrimPrefix(entry, "+."), "*.")
		return validDomain(d)
	case "ipcidr":
		_, _, err := net.ParseCIDR(entry)
		if err == nil {
			return true
		}
		return net.ParseIP(entry) != nil
	case "classical":
		parts := strings.Split(entry, ",")
		if len(parts) < 2 {
			return false
		}
		t := strings.ToUpper(strings.TrimSpace(parts[0]))
		switch t {
		case "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "IP-CIDR", "IP-CIDR6",
			"GEOIP", "GEOSITE", "PROCESS-NAME", "USER-AGENT", "URL-REGEX",
			"DST-PORT", "SRC-PORT", "SRC-IP-CIDR", "IN-PORT", "AND", "OR", "NOT":
			return true
		}
		return false
	}
	return false
}

// validRuleSetSub 校验一条订阅（名、地址、类型）。
func validRuleSetSub(s RuleSetSub, existing map[string]bool) error {
	if !ruleSetNameRe.MatchString(s.Name) {
		return fmt.Errorf("订阅名只能是字母、数字、中划线、下划线（1–32 字符）")
	}
	if existing != nil && existing[s.Name] {
		return fmt.Errorf("已有一个同名订阅 %q", s.Name)
	}
	u, err := url.Parse(strings.TrimSpace(s.URL))
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return fmt.Errorf("订阅地址请填 http(s) 链接")
	}
	switch s.Behavior {
	case "domain", "ipcidr", "classical":
	default:
		return fmt.Errorf("类型只能是 domain、ipcidr 或 classical")
	}
	return nil
}

// downloadRuleSet：下载一条订阅并校验内容（复用现有的 downloadFile，
// 与 updateGeoDataV2 同款下载器）。不碰 state，调用方自己决定成功/失败
// 时怎么写状态。返回（内容，条目数，格式，错误）。
func (a *App) downloadRuleSet(sub RuleSetSub) ([]byte, int, string, error) {
	data, err := a.downloadFile(sub.URL, "规则集更新", 90*time.Second)
	if err != nil {
		return nil, 0, "", fmt.Errorf("下载失败：%v", err)
	}
	if len(data) > 20<<20 {
		return nil, 0, "", fmt.Errorf("文件太大（%d 字节，超过 20MB），已拒绝", len(data))
	}
	count, format, err := countRuleSetEntries(data, sub.Behavior)
	if err != nil {
		return nil, 0, "", fmt.Errorf("内容校验失败：%v", err)
	}
	return data, count, format, nil
}

// saveRuleSetCache：下载好的内容写本地缓存（原子替换），成功才更新
// UpdatedAt/Count/Format；失败不写，旧缓存保留。
func (a *App) saveRuleSetCache(sub *RuleSetSub, data []byte, count int, format string) error {
	if err := os.MkdirAll(a.ruleSetDir(), 0755); err != nil {
		return fmt.Errorf("建缓存目录失败：%v", err)
	}
	tmp := a.ruleSetPath(sub.Name) + ".new"
	if err := os.WriteFile(tmp, data, 0644); err != nil {
		return fmt.Errorf("写缓存失败：%v", err)
	}
	if err := os.Rename(tmp, a.ruleSetPath(sub.Name)); err != nil {
		_ = os.Remove(tmp)
		return fmt.Errorf("替换缓存失败：%v", err)
	}
	sub.Format = format
	sub.UpdatedAt = time.Now().Unix()
	sub.Count = count
	sub.Error = ""
	logger.Printf("规则集已更新：%s（%d 条，%s，%d 字节）", sub.Name, count, format, len(data))
	return nil
}

// ruleSetFileReady：订阅的本地缓存文件在不在（在才能写进 rule-providers）。
func (a *App) ruleSetFileReady(name string) bool {
	fi, err := os.Stat(a.ruleSetPath(name))
	return err == nil && fi.Size() > 0
}

// ruleProvidersConfig：写进 config.yaml 的 rule-providers（只有已下载好的订阅才进）。
func (a *App) ruleProvidersConfig() map[string]interface{} {
	providers := map[string]interface{}{}
	for _, s := range a.state.RuleSets {
		if !a.ruleSetFileReady(s.Name) {
			continue
		}
		format := s.Format
		if format == "" {
			format = "text"
		}
		providers[s.Name] = map[string]interface{}{
			"type":     "http",
			"behavior": s.Behavior,
			"format":   format,
			"url":      s.URL,
			"path":     a.ruleSetPath(s.Name),
			"interval": 86400, // 每天自动更新一次（核心自己按 interval 拉）
		}
	}
	return providers
}

// ================= 接口 =================

// ruleSetsJSON：订阅列表给界面的形态（含更新时间文字与缓存状态）。
func (a *App) ruleSetsJSON() []map[string]interface{} {
	var out []map[string]interface{}
	for _, s := range a.state.RuleSets {
		out = append(out, map[string]interface{}{
			"name": s.Name, "url": s.URL, "behavior": s.Behavior, "format": s.Format,
			"updated_at": formatTime(s.UpdatedAt), "count": s.Count,
			"ready": a.ruleSetFileReady(s.Name), "error": s.Error, "desc": s.Desc,
		})
	}
	if out == nil {
		out = []map[string]interface{}{}
	}
	return out
}

func apiRules(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		rules := app.effectiveRuleItemsLocked()
		nodes := append([]string{}, app.proxies...)
		groups := []string{groupName, autoGroupName, globalGroupName}
		for _, g := range app.state.ProxyGroups {
			groups = append(groups, g.Name)
		}
		sets := app.ruleSetsJSON()
		app.mu.Unlock()
		if rules == nil {
			rules = []RuleItem{}
		}
		writeJSON(w, map[string]interface{}{
			"ok": true, "rules": rules, "sets": sets,
			"nodes": nodes, "groups": groups,
		})
		return
	}
	var req struct {
		Action string   `json:"action"` // add | delete | toggle | move | import | export
		Index  int      `json:"index"`
		To     int      `json:"to"`
		Rule   RuleItem `json:"rule"`
		Text   string   `json:"text"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	// 导出不改状态，直接走
	if req.Action == "export" {
		app.mu.Lock()
		text := exportRulesText(app.effectiveRuleItemsLocked())
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "text": text})
		return
	}
	app.mu.Lock()
	app.migrateLegacyRulesLocked()
	known := app.knownTargetNames()
	ruleSetNames := app.ruleSetNameSet()
	var note string
	switch req.Action {
	case "add":
		it := normalizeRuleItem(req.Rule)
		it.Enabled = true
		if err := validRuleItem(it, known, ruleSetNames); err != nil {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		app.state.RuleItems = append(app.state.RuleItems, it)
	case "delete":
		if req.Index < 0 || req.Index >= len(app.state.RuleItems) {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "序号不对"})
			return
		}
		app.state.RuleItems = append(app.state.RuleItems[:req.Index], app.state.RuleItems[req.Index+1:]...)
	case "toggle":
		if req.Index < 0 || req.Index >= len(app.state.RuleItems) {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "序号不对"})
			return
		}
		app.state.RuleItems[req.Index].Enabled = !app.state.RuleItems[req.Index].Enabled
	case "move":
		if req.Index < 0 || req.Index >= len(app.state.RuleItems) || req.To < 0 || req.To >= len(app.state.RuleItems) {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "序号不对"})
			return
		}
		it := app.state.RuleItems[req.Index]
		app.state.RuleItems = append(app.state.RuleItems[:req.Index], app.state.RuleItems[req.Index+1:]...)
		// 删掉后直接在 To 处插回（删前删后下标换算都等价于直接插 To，见单测）
		app.state.RuleItems = append(app.state.RuleItems[:req.To], append([]RuleItem{it}, app.state.RuleItems[req.To:]...)...)
	case "import":
		items, added, skipped, notes := parseRulesText(req.Text, known, ruleSetNames)
		if added == 0 && skipped > 0 {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有可导入的有效规则（跳过 " + strconv.Itoa(skipped) + " 行）", "notes": notes})
			return
		}
		app.state.RuleItems = append(app.state.RuleItems, items...)
		note = "导入 " + strconv.Itoa(added) + " 条，跳过 " + strconv.Itoa(skipped) + " 行"
		if len(notes) > 0 {
			note += "：" + strings.Join(notes, "；")
		}
	default:
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
		return
	}
	rules := app.state.RuleItems
	app.mu.Unlock()
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "重写配置失败: " + err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "rules": rules, "note": note})
}

func apiRuleSets(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		sets := app.ruleSetsJSON()
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "sets": sets, "presets": ruleSetPresets})
		return
	}
	var req struct {
		Action   string     `json:"action"` // add | delete | update | update-all
		Name     string     `json:"name"`
		URL      string     `json:"url"`
		Behavior string     `json:"behavior"`
		Preset   string     `json:"preset"` // 按预设名添加
		Sub      RuleSetSub `json:"sub"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	// 第一阶段（持锁）：校验 + 改 state 里的订阅表；下载不持锁做，
	// 不然 90 秒超时内其他接口全被堵住。
	app.mu.Lock()
	existing := map[string]bool{}
	for _, s := range app.state.RuleSets {
		existing[s.Name] = true
	}
	var toDownload []RuleSetSub // 要下载的订阅副本（add/update/update-all）
	var addedName string
	needRestart := false
	switch req.Action {
	case "add":
		sub := req.Sub
		if req.Preset != "" {
			found := false
			for _, p := range ruleSetPresets {
				if p.Name == req.Preset {
					sub = p
					found = true
				}
			}
			if !found {
				app.mu.Unlock()
				writeJSON(w, map[string]interface{}{"ok": false, "error": "没有这个预设"})
				return
			}
		} else {
			sub.Name = strings.TrimSpace(req.Name)
			sub.URL = strings.TrimSpace(req.URL)
			sub.Behavior = strings.TrimSpace(req.Behavior)
		}
		if err := validRuleSetSub(sub, existing); err != nil {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		app.state.RuleSets = append(app.state.RuleSets, sub)
		addedName = sub.Name
		toDownload = []RuleSetSub{sub}
		needRestart = true
	case "delete":
		idx := -1
		for i, s := range app.state.RuleSets {
			if s.Name == req.Name {
				idx = i
			}
		}
		if idx < 0 {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有这个订阅"})
			return
		}
		_ = os.Remove(app.ruleSetPath(app.state.RuleSets[idx].Name))
		app.state.RuleSets = append(app.state.RuleSets[:idx], app.state.RuleSets[idx+1:]...)
		needRestart = true
	case "update":
		found := false
		for _, s := range app.state.RuleSets {
			if s.Name == req.Name {
				toDownload = []RuleSetSub{s}
				found = true
			}
		}
		if !found {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有这个订阅"})
			return
		}
		needRestart = true
	case "update-all":
		toDownload = append([]RuleSetSub{}, app.state.RuleSets...)
		needRestart = true
	default:
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
		return
	}
	app.mu.Unlock()
	// 第二阶段（不持锁）：逐条下载 + 校验
	type dlResult struct {
		sub    RuleSetSub
		data   []byte
		count  int
		format string
		err    error
	}
	var results []dlResult
	for _, s := range toDownload {
		data, count, format, err := app.downloadRuleSet(s)
		results = append(results, dlResult{s, data, count, format, err})
	}
	// 第三阶段（持锁）：把下载结果写回 state
	app.mu.Lock()
	var failures []string
	for _, res := range results {
		for i := range app.state.RuleSets {
			if app.state.RuleSets[i].Name != res.sub.Name {
				continue
			}
			if res.err != nil {
				app.state.RuleSets[i].Error = res.err.Error()
				failures = append(failures, res.sub.Name+"："+res.err.Error())
				break
			}
			if err := app.saveRuleSetCache(&app.state.RuleSets[i], res.data, res.count, res.format); err != nil {
				app.state.RuleSets[i].Error = err.Error()
				failures = append(failures, res.sub.Name+"："+err.Error())
			}
			break
		}
	}
	// 新订阅第一次就下不下来：不留空壳，直接撤掉
	if req.Action == "add" && len(failures) > 0 {
		for i, s := range app.state.RuleSets {
			if s.Name == addedName {
				app.state.RuleSets = append(app.state.RuleSets[:i], app.state.RuleSets[i+1:]...)
				break
			}
		}
		app.mu.Unlock()
		app.saveState()
		writeJSON(w, map[string]interface{}{"ok": false, "error": "订阅 " + addedName + " 下载失败，未添加：" + strings.Join(failures, "；")})
		return
	}
	sets := app.ruleSetsJSON()
	app.mu.Unlock()
	app.saveState()
	if needRestart {
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "订阅已保存，但重写配置失败: " + err.Error()})
			return
		}
	}
	resp := map[string]interface{}{"ok": true, "sets": sets}
	if len(failures) > 0 {
		// 更新失败：报错、保留旧缓存（Error 已记到订阅上，界面能看到）
		resp["ok"] = false
		resp["error"] = "部分订阅更新失败，已保留旧缓存：" + strings.Join(failures, "；")
	}
	writeJSON(w, resp)
}
