// nettest.go：v2.7.5 网络测试页（对标 Verge 的 Test 专页）。
//
// 四个接口（见 main.go 注册）：
//   GET  /api/nettest/ip     直连 vs 代理的 IPv4/IPv6 并排对比
//   GET  /api/nettest/probe?domain=  站点探针：直连与代理各什么结果
//   GET  /api/nettest/route?domain=  Route Probe：某站点实际走了哪条路
//        （经代理触发一次请求，再查核心连接表，看命中的规则与链路）
//   POST /api/nettest/pin    钉规则：把域名写进自定义规则（DOMAIN-SUFFIX）
//
// 诚实显示规矩（见 docs/ui-spec.md）：测不到的项一律是“未知”，
// 绝不写 0、不编数字；IP 拿不到就空着 + 给原因。
package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"

	"miniclash/coreapi"
)

const (
	nettestIP4URL = "https://api.ipify.org?format=json"
	nettestIP6URL = "https://api64.ipify.org?format=json"
	nettestTimeout = 8 * time.Second
)

// ipOutcome：一次 IP 查询的结果。IP 为空表示未知（不是 0.0.0.0）。
type ipOutcome struct {
	IP    string `json:"ip"`
	Ms    int64  `json:"ms"`    // 未知时 -1，绝不写 0 冒充
	Error string `json:"error"` // 为空表示成功
}

// probeOutcome：一次站点探针的结果。Status 为 0 表示没拿到响应。
type probeOutcome struct {
	Status int    `json:"status"`
	Ms     int64  `json:"ms"` // 未知时 -1
	Error  string `json:"error"`
}

// fetchIP：GET 一个 ipify 地址，返回 IP 与耗时。
func fetchIP(client *http.Client, rawURL string) (string, int64, error) {
	t0 := time.Now()
	resp, err := client.Get(rawURL)
	if err != nil {
		return "", -1, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return "", -1, fmt.Errorf("状态码 %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 4*1024))
	if err != nil {
		return "", -1, err
	}
	var r struct {
		IP string `json:"ip"`
	}
	if err := json.Unmarshal(body, &r); err != nil || r.IP == "" {
		return "", -1, fmt.Errorf("返回内容不是 IP")
	}
	return r.IP, time.Since(t0).Milliseconds(), nil
}

// isIPv6：字符串是不是 IPv6 地址。
func isIPv6(ip string) bool {
	parsed := net.ParseIP(ip)
	return parsed != nil && parsed.To4() == nil
}

// probeURL：GET 一个地址，返回状态码与耗时（只读前 64KB 就断开）。
func probeURL(client *http.Client, rawURL string) (int, int64, error) {
	t0 := time.Now()
	resp, err := client.Get(rawURL)
	if err != nil {
		return 0, -1, err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64*1024))
	return resp.StatusCode, time.Since(t0).Milliseconds(), nil
}

// nettestDirectClient：直连客户端（不走系统代理、不走白名单 Transport，
// 只给网络测试用；探针目标是用户输入的域名，白名单拦不住它）。
// 每次请求后记一条本机联网记录。
func (a *App) nettestDirectClient() *http.Client {
	return &http.Client{
		Transport: &http.Transport{Proxy: nil},
		Timeout:   nettestTimeout,
	}
}

// nettestProxyClient：经本机混合端口走代理的客户端。
func (a *App) nettestProxyClient() *http.Client {
	proxyURL, _ := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", a.mixPort))
	return &http.Client{
		Transport: &http.Transport{Proxy: http.ProxyURL(proxyURL)},
		Timeout:   nettestTimeout,
	}
}

func ipOutcomeFrom(fetch func() (string, int64, error), wantV6 bool) ipOutcome {
	ip, ms, err := fetch()
	if err != nil {
		return ipOutcome{IP: "", Ms: -1, Error: err.Error()}
	}
	if wantV6 && !isIPv6(ip) {
		return ipOutcome{IP: "", Ms: -1, Error: "只拿到了 IPv4 地址，本机没有 IPv6 出口"}
	}
	if !wantV6 && isIPv6(ip) {
		return ipOutcome{IP: "", Ms: -1, Error: "拿到的是 IPv6 地址，不是 IPv4"}
	}
	return ipOutcome{IP: ip, Ms: ms, Error: ""}
}

func probeOutcomeFrom(probe func() (int, int64, error)) probeOutcome {
	status, ms, err := probe()
	if err != nil {
		return probeOutcome{Status: 0, Ms: -1, Error: err.Error()}
	}
	return probeOutcome{Status: status, Ms: ms, Error: ""}
}

// apiNetTestIP：直连 vs 代理的 IPv4/IPv6 并排对比。
func apiNetTestIP(w http.ResponseWriter, r *http.Request) {
	running := app.running
	direct := app.nettestDirectClient()
	direct4 := ipOutcomeFrom(func() (string, int64, error) {
		ip, ms, err := fetchIP(direct, nettestIP4URL)
		app.logNet("网络测试", "api.ipify.org", false)
		return ip, ms, err
	}, false)
	direct6 := ipOutcomeFrom(func() (string, int64, error) {
		ip, ms, err := fetchIP(direct, nettestIP6URL)
		app.logNet("网络测试", "api64.ipify.org", false)
		return ip, ms, err
	}, true)
	resp := map[string]interface{}{
		"ok": true, "running": running,
		"direct": map[string]interface{}{"v4": direct4, "v6": direct6},
	}
	if running {
		proxy := app.nettestProxyClient()
		proxy4 := ipOutcomeFrom(func() (string, int64, error) {
			ip, ms, err := fetchIP(proxy, nettestIP4URL)
			app.logNet("网络测试", "api.ipify.org", false)
			return ip, ms, err
		}, false)
		proxy6 := ipOutcomeFrom(func() (string, int64, error) {
			ip, ms, err := fetchIP(proxy, nettestIP6URL)
			app.logNet("网络测试", "api64.ipify.org", false)
			return ip, ms, err
		}, true)
		resp["proxy"] = map[string]interface{}{"v4": proxy4, "v6": proxy6}
	} else {
		resp["proxy"] = map[string]interface{}{
			"v4": ipOutcome{IP: "", Ms: -1, Error: "代理未开启"},
			"v6": ipOutcome{IP: "", Ms: -1, Error: "代理未开启"},
		}
	}
	writeJSON(w, resp)
}

var probeDomainRe = regexp.MustCompile(`^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$`)

// normalizeProbeDomain：用户输入的域名规整成裸域名（去 scheme/路径/端口）。
// 非法返回中文错误。
func normalizeProbeDomain(input string) (string, error) {
	s := strings.TrimSpace(strings.ToLower(input))
	if s == "" {
		return "", fmt.Errorf("请填写域名")
	}
	s = strings.TrimPrefix(s, "https://")
	s = strings.TrimPrefix(s, "http://")
	if i := strings.Index(s, "/"); i >= 0 {
		s = s[:i]
	}
	if i := strings.Index(s, ":"); i >= 0 {
		s = s[:i]
	}
	s = strings.TrimSuffix(s, ".")
	if len(s) > 253 || !probeDomainRe.MatchString(s) {
		return "", fmt.Errorf("域名格式不对：%s", input)
	}
	return s, nil
}

// apiNetTestProbe：站点探针——直连与代理各 GET 一次目标站。
func apiNetTestProbe(w http.ResponseWriter, r *http.Request) {
	domain, err := normalizeProbeDomain(r.URL.Query().Get("domain"))
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	// 先解析一次域名（解析失败也如实报，不编结果）。
	var resolved []string
	if ips, err := net.LookupHost(domain); err == nil {
		resolved = ips
	}
	target := "https://" + domain + "/"
	direct := app.nettestDirectClient()
	d := probeOutcomeFrom(func() (int, int64, error) {
		status, ms, err := probeURL(direct, target)
		app.logNet("网络测试", domain, false)
		return status, ms, err
	})
	resp := map[string]interface{}{
		"ok": true, "domain": domain, "resolved": resolved,
		"direct": d,
	}
	if app.running {
		proxy := app.nettestProxyClient()
		p := probeOutcomeFrom(func() (int, int64, error) {
			status, ms, err := probeURL(proxy, target)
			app.logNet("网络测试", domain, false)
			return status, ms, err
		})
		resp["proxy"] = p
	} else {
		resp["proxy"] = probeOutcome{Status: 0, Ms: -1, Error: "代理未开启"}
	}
	writeJSON(w, resp)
}

// matchRouteConn：在连接表里找与域名对应的那条连接（精确匹配优先，
// 其次是子域名后缀匹配；取最近开始的一条）。
func matchRouteConn(domain string, conns []coreapi.Connection) *coreapi.Connection {
	var suffixMatch *coreapi.Connection
	for i := range conns {
		host := strings.ToLower(conns[i].Host)
		if host == domain {
			return &conns[i]
		}
		if strings.HasSuffix(host, "."+domain) && suffixMatch == nil {
			suffixMatch = &conns[i]
		}
	}
	return suffixMatch
}

// apiNetTestRoute：Route Probe——经代理触发一次到目标站的请求，
// 再查核心连接表，看这条连接命中的规则与链路（走了哪条路）。
func apiNetTestRoute(w http.ResponseWriter, r *http.Request) {
	domain, err := normalizeProbeDomain(r.URL.Query().Get("domain"))
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	if !app.running {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "代理未开启"})
		return
	}
	// 触发一次真实请求（只读响应头/前 64KB，失败也继续查连接表——
	// 连接表里可能已有这条规则命中的记录）。
	proxy := app.nettestProxyClient()
	_, _, _ = probeURL(proxy, "https://"+domain+"/")
	app.logNet("网络测试", domain, false)
	time.Sleep(300 * time.Millisecond)
	conns, err := app.currentCore().Connections(context.Background())
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "读连接表失败: " + err.Error()})
		return
	}
	c := matchRouteConn(domain, conns)
	if c == nil {
		writeJSON(w, map[string]interface{}{
			"ok": true, "domain": domain, "found": false,
			"note": "连接表里没找到去 " + domain + " 的连接（可能请求还没建立、或走了直连没进核心）",
		})
		return
	}
	writeJSON(w, map[string]interface{}{
		"ok": true, "domain": domain, "found": true,
		"host": c.Host, "rule": c.Rule,
		"chains": strings.Join(c.Chains, " → "),
		"note":   "规则 " + c.Rule + "，链路 " + strings.Join(c.Chains, " → "),
	})
}

// apiNetTestPin：钉规则——把域名写进自定义规则（DOMAIN-SUFFIX，默认走代理），
// 走配置守卫重写配置并重启生效。
func apiNetTestPin(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Domain string `json:"domain"`
		Target string `json:"target"` // PROXY（默认）/ DIRECT / REJECT
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	domain, err := normalizeProbeDomain(req.Domain)
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	target := strings.ToUpper(strings.TrimSpace(req.Target))
	if target == "" {
		target = "PROXY"
	}
	if target != "PROXY" && target != "DIRECT" && target != "REJECT" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "目标只能是走代理 / 直连 / 拒绝"})
		return
	}
	app.mu.Lock()
	// 已钉过就不再重复加
	for _, it := range app.state.RuleItems {
		if it.Type == ruleTypeDomainSuffix && strings.EqualFold(it.Value, domain) {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "这条域名已经钉过规则了"})
			return
		}
	}
	it := normalizeRuleItem(RuleItem{Type: ruleTypeDomainSuffix, Value: domain, Action: target, Enabled: true})
	if err := validRuleItem(it, app.knownTargetNames(), app.ruleSetNameSet()); err != nil {
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	app.state.RuleItems = append(app.state.RuleItems, it)
	app.mu.Unlock()
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "规则已保存，但应用配置失败: " + err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "domain": domain, "target": target})
}
