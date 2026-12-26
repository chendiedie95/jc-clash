// routing_rules.go：分流规则选择（v2.3.1，与安卓 RoutingRules.kt + ConfigGen.kt 同一套逻辑）。
//
// 三档（存在 AppState.Mode 里，默认懒人规则）：
//   - 懒人规则（rule，推荐）：参考小火箭懒人规则的通行做法——广告域名先拦截
//     （REJECT 放最前面，不然会被国内直连规则先匹配放行）、国内域名/国内 IP 直连、
//     其余兜底走代理。规则顺序即优先级（首条命中即停）。
//   - 全局代理（global）：所有流量都走代理。
//   - 全局直连（direct）：所有流量都不走代理。
//
// 广告拦截是单独的开关（AppState.AdsBlockOff，默认开）：只在懒人规则下生效；
// 关了就不拦广告，其余分流不变。全局代理/全局直连下规则本身被核心忽略，广告开关不起作用。
package main

const (
	modeRule   = "rule"
	modeGlobal = "global"
	modeDirect = "direct"
)

// 懒人规则完整版（广告拦截开）：顺序即优先级。
var rulesFull = []string{
	"GEOSITE,PRIVATE,DIRECT",
	"GEOSITE,category-ads-all,REJECT",
	"GEOSITE,CN,DIRECT",
	"GEOIP,CN,DIRECT,no-resolve",
	"MATCH," + groupName,
}

// 懒人规则（广告拦截关）：完整规则去掉拦截那条，其余分流不变。
var rulesNoAds = []string{
	"GEOSITE,PRIVATE,DIRECT",
	"GEOSITE,CN,DIRECT",
	"GEOIP,CN,DIRECT,no-resolve",
	"MATCH," + groupName,
}

// 保底规则：Geo 数据库缺失/损坏时只用这一条，保证核心一定能起来；
// 全局代理/全局直连下规则内容不重要（核心按 mode 字段走），也保持保底规则。
var rulesFallback = []string{"MATCH," + groupName}

// normalizeMode：mode 非法（旧版本残留/手改）时回落到懒人规则。
func normalizeMode(mode string) string {
	switch mode {
	case modeRule, modeGlobal, modeDirect:
		return mode
	default:
		return modeRule
	}
}

// rulesFor 按模式 + Geo 数据库状态 + 广告开关，算出要写进 config.yaml 的 rules。
func rulesFor(mode string, geoReady bool, adBlock bool) []string {
	m := normalizeMode(mode)
	if m != modeRule || !geoReady {
		return rulesFallback
	}
	if adBlock {
		return rulesFull
	}
	return rulesNoAds
}

// modeLabel 三档在界面上显示的名字（中文，不只写英文术语）。
func modeLabel(mode string) string {
	switch normalizeMode(mode) {
	case modeGlobal:
		return "全局代理"
	case modeDirect:
		return "全局直连"
	default:
		return "懒人规则"
	}
}

// modeDescribe 三档一句话说明。
func modeDescribe(mode string) string {
	switch normalizeMode(mode) {
	case modeGlobal:
		return "全局代理：所有流量都走代理，国内网站也会绕一圈"
	case modeDirect:
		return "全局直连：所有流量都不走代理，相当于暂停代理"
	default:
		return "懒人规则：国内网站直连、国外走代理、广告拦截、兜底走代理"
	}
}
