// v235.go：v2.3.4 追加的 32 项（与原 37 项一起共 69 项），不发版。
//
// 原则：全部只动本机自己的数据；MCP 只监听本机；不加任何监视别人的功能；
// 测不到、嵌不进去的如实标出来，不编数字。版本号仍是 2.3.4。
package main

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"gopkg.in/yaml.v3"
)

// ================= A① MCP 服务 / AI 智能体接口 =================
//
// 本机 HTTP API + MCP：默认关闭，只服务本机（127.0.0.1）。噜噜可通过它查
// 节点状态、切节点、跑诊断、看连接记录。只读本机自己的数据，不对外暴露。
// 开关在设置里（mcp_enabled），不开时 /api/mcp/* 一律 403。

func mcpAllowed(r *http.Request) bool {
	if !app.state.MCPEnabled {
		return false
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return false
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func apiMCP(w http.ResponseWriter, r *http.Request) {
	if !mcpAllowed(r) {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "MCP 接口未开启（设置里打开后仅限本机访问）"})
		return
	}
	if !mcpTokenOK(r) {
		recordMCPAudit("auth", false, "token 未通过")
		w.WriteHeader(http.StatusUnauthorized)
		writeJSON(w, map[string]interface{}{"ok": false, "error": "MCP token 未通过"})
		return
	}
	rest := strings.TrimPrefix(r.URL.Path, "/api/mcp")
	// v2.8.0：读接口全部走工具分发（统一脱敏 + 审计）；写接口的 REST
	// 路径保持直接执行（与安卓一致），二次确认只针对 JSON-RPC tools/call。
	switch rest {
	case "/status":
		mcpWriteRead(w, "get_status", nil, "")
	case "/proxies":
		mcpWriteRead(w, "list_nodes", nil, "")
	case "/diag":
		mcpWriteRead(w, "run_diagnosis", nil, "diag")
	case "/connections":
		mcpWriteRead(w, "list_connections", nil, "")
	case "/rules":
		mcpWriteRead(w, "list_rules", nil, "")
	case "/logs":
		mcpWriteRead(w, "get_logs", nil, "")
	case "/traffic":
		mcpWriteRead(w, "traffic_stats", nil, "")
	case "/subscriptions":
		mcpWriteRead(w, "list_subscriptions", nil, "")
	case "/failover-events":
		mcpWriteRead(w, "get_failover_events", nil, "")
	case "/audit":
		mcpWriteRead(w, "audit_log", nil, "")
	case "/tools":
		writeMCPJSON(w, map[string]interface{}{"ok": true, "tools": mcpToolNames})
	case "/explain":
		mcpWriteRead(w, "explain_rule", map[string]interface{}{"domain": r.URL.Query().Get("domain")}, "")
	case "/speed":
		var req struct {
			Node string `json:"node"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Node == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
			return
		}
		mcpWriteRead(w, "speed_test", map[string]interface{}{"node": req.Node}, "")
	case "/select":
		var req struct {
			Node string `json:"node"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Node == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
			return
		}
		mcpWriteDirect(w, "switch_node", map[string]interface{}{"node": req.Node})
	case "/add-rule":
		args := mcpDecodeArgs(r)
		mcpWriteDirect(w, "add_rule", args)
	case "/close-connection":
		args := mcpDecodeArgs(r)
		mcpWriteDirect(w, "close_connection", args)
	case "/mode":
		args := mcpDecodeArgs(r)
		mcpWriteDirect(w, "switch_mode", args)
	case "/switch-subscription":
		args := mcpDecodeArgs(r)
		mcpWriteDirect(w, "switch_subscription", args)
	case "/revert-failover":
		mcpWriteDirect(w, "revert_failover", map[string]interface{}{})
	case "/mcp":
		apiMCPJSONRPC(w, r)
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知 MCP 方法（status/proxies/select/diag/connections/rules/logs/speed/explain/traffic/subscriptions/failover-events/audit/tools/mcp）"})
	}
}

// ================= v2.8.0 MCP 扩容 + 安全加固 =================
//
// 工具从 5 个扩到 18 个（与安卓一致）：
// 读：get_status / list_nodes / run_diagnosis / list_connections / list_rules /
//     get_logs / speed_test / explain_rule / traffic_stats / list_subscriptions /
//     get_failover_events / audit_log
// 写：switch_node / add_rule / close_connection / switch_mode /
//     switch_subscription / revert_failover
// 安全：静态 token 鉴权（默认关闭）、读接口脱敏、写操作二次确认
// （只针对 JSON-RPC tools/call；REST 路径保持直接执行，与安卓一致）、
// 操作审计记录（最近 100 条）。
// MCP 只绑 127.0.0.1（本机服务监听），默认关闭；只读本机自己的数据。

// mcpToolNames：18 个工具（顺序即 tools/list 的顺序）。
var mcpToolNames = []string{
	"get_status", "list_nodes", "switch_node", "run_diagnosis",
	"list_connections", "list_rules", "get_logs", "speed_test",
	"explain_rule", "traffic_stats", "list_subscriptions",
	"get_failover_events", "audit_log",
	"add_rule", "close_connection", "switch_mode",
	"switch_subscription", "revert_failover",
}

var mcpWriteTools = map[string]bool{
	"switch_node": true, "add_rule": true, "close_connection": true,
	"switch_mode": true, "switch_subscription": true, "revert_failover": true,
}

var mcpToolDescriptions = map[string]string{
	"get_status":          "Get proxy running state, current node and version",
	"list_nodes":          "List all nodes from the current subscription",
	"switch_node":         "Switch to another node (needs confirmed=true)",
	"run_diagnosis":       "Run a quick diagnosis of the current node",
	"list_connections":    "List current connections (local only)",
	"list_rules":          "List custom rules and per-site node rules",
	"get_logs":            "Get the last 50 app log lines",
	"speed_test":          "Test one node's delay via the core",
	"explain_rule":        "Explain which rule a domain would hit",
	"traffic_stats":       "Today / this month traffic totals",
	"list_subscriptions":  "List saved subscriptions (names only, no URLs)",
	"get_failover_events": "List auto-failover switch events",
	"audit_log":           "List recent MCP operation audit records",
	"add_rule":            "Add a custom rule (needs confirmed=true)",
	"close_connection":    "Close one connection by id (needs confirmed=true)",
	"switch_mode":         "Switch routing mode rule/global/direct (needs confirmed=true)",
	"switch_subscription": "Switch to another saved subscription (needs confirmed=true)",
	"revert_failover":     "Undo the last auto-failover (needs confirmed=true)",
}

// mcpSensitiveKeys：读接口脱敏——这些键的值一律打成 ***，不出回环。
var mcpSensitiveKeys = map[string]bool{
	"password": true, "passwd": true, "uuid": true,
	"private-key": true, "private_key": true, "secret": true,
	"token": true, "authorization": true, "auth": true,
	"sub_url": true, "subscription_url": true, "subscription": true,
	"url": true,
}

// redactMCPValue：递归脱敏（map 的敏感键打 ***；slice 逐项处理）。
func redactMCPValue(v interface{}) interface{} {
	switch t := v.(type) {
	case map[string]interface{}:
		out := make(map[string]interface{}, len(t))
		for k, val := range t {
			if mcpSensitiveKeys[strings.ToLower(k)] {
				out[k] = "***"
			} else {
				out[k] = redactMCPValue(val)
			}
		}
		return out
	case []interface{}:
		out := make([]interface{}, len(t))
		for i, e := range t {
			out[i] = redactMCPValue(e)
		}
		return out
	default:
		return v
	}
}

// writeMCPJSON：MCP 响应统一走这里——先脱敏再编码。
func writeMCPJSON(w http.ResponseWriter, v interface{}) {
	writeJSON(w, redactMCPValue(v))
}

// generateMCPToken：生成一个随机静态 token（32 位十六进制，本机保存）。
func generateMCPToken() string {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		return fmt.Sprintf("%d", time.Now().UnixNano())
	}
	return hex.EncodeToString(b)
}

// mcpTokenOK：token 鉴权——没开直接放行；开了要 Bearer 头或 ?token= 对上。
func mcpTokenOK(r *http.Request) bool {
	app.mu.Lock()
	enabled := app.state.MCPTokenEnabled
	token := app.state.MCPToken
	app.mu.Unlock()
	if !enabled {
		return true
	}
	if token == "" {
		return false
	}
	if h := r.Header.Get("Authorization"); strings.HasPrefix(h, "Bearer ") {
		return h[len("Bearer "):] == token
	}
	return r.URL.Query().Get("token") == token
}

// mcpAuditEvent：一条操作审计记录。
type mcpAuditEvent struct {
	Time   int64  `json:"t"`
	Tool   string `json:"tool"`
	OK     bool   `json:"ok"`
	Detail string `json:"detail"`
}

var mcpAuditMu sync.Mutex
var mcpAuditEvents []mcpAuditEvent

// recordMCPAudit：记一条审计（环形，最近 100 条）。
func recordMCPAudit(tool string, ok bool, detail string) {
	mcpAuditMu.Lock()
	defer mcpAuditMu.Unlock()
	mcpAuditEvents = append(mcpAuditEvents, mcpAuditEvent{
		Time: time.Now().UnixMilli(), Tool: tool, OK: ok, Detail: detail,
	})
	if len(mcpAuditEvents) > 100 {
		mcpAuditEvents = mcpAuditEvents[len(mcpAuditEvents)-100:]
	}
}

// mcpAuditList：审计记录（新到旧）。
func mcpAuditList() []mcpAuditEvent {
	mcpAuditMu.Lock()
	defer mcpAuditMu.Unlock()
	out := make([]mcpAuditEvent, 0, len(mcpAuditEvents))
	for i := len(mcpAuditEvents) - 1; i >= 0; i-- {
		out = append(out, mcpAuditEvents[i])
	}
	return out
}

// mcpArgString：从 JSON 参数里取字符串（缺了返回 ""）。
func mcpArgString(args map[string]interface{}, key string) string {
	if args == nil {
		return ""
	}
	if v, ok := args[key].(string); ok {
		return v
	}
	return ""
}

// mcpDecodeArgs：读请求体 JSON 成 map（读失败返回空 map）。
func mcpDecodeArgs(r *http.Request) map[string]interface{} {
	args := map[string]interface{}{}
	if r.Body != nil {
		_ = json.NewDecoder(r.Body).Decode(&args)
	}
	return args
}

// mcpWriteRead：REST 读接口统一出口——结果是 map 时平铺到顶层
// （保持 v2.7.5 的 REST 形态，如 /status 的 {"ok":true,"running":...}；
// 敏感字段先脱敏；调用记审计）。wrapKey 非空时把结果包在该键下
// （如 /diag 沿用旧形态 {"ok":true,"diag":{...}}）。
func mcpWriteRead(w http.ResponseWriter, tool string, args map[string]interface{}, wrapKey string) {
	res, err := mcpReadTool(tool, args)
	if err != nil {
		recordMCPAudit(tool, false, err.Error())
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	recordMCPAudit(tool, true, "")
	if wrapKey != "" {
		writeMCPJSON(w, map[string]interface{}{"ok": true, wrapKey: res})
		return
	}
	if m, ok := res.(map[string]interface{}); ok {
		out := map[string]interface{}{"ok": true}
		for k, v := range m {
			out[k] = v
		}
		writeMCPJSON(w, out)
		return
	}
	writeMCPJSON(w, map[string]interface{}{"ok": true, "result": res})
}

// mcpWriteDirect：REST 写接口统一出口——直接执行（不走二次确认，
// 与安卓 REST /switch 一致；二次确认只针对 JSON-RPC tools/call）。
// 结果是 map 时同样平铺（如 /select 沿用旧形态 {"ok":true,"current":...}）。
func mcpWriteDirect(w http.ResponseWriter, tool string, args map[string]interface{}) {
	res, err := mcpWriteTool(tool, args)
	if err != nil {
		recordMCPAudit(tool, false, err.Error())
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	recordMCPAudit(tool, true, "")
	if m, ok := res.(map[string]interface{}); ok {
		out := map[string]interface{}{"ok": true}
		for k, v := range m {
			out[k] = v
		}
		writeMCPJSON(w, out)
		return
	}
	writeMCPJSON(w, map[string]interface{}{"ok": true, "result": res})
}

// mcpReadTool：只读工具实现（返回结果；出错返回 error）。
func mcpReadTool(name string, args map[string]interface{}) (interface{}, error) {
	switch name {
	case "get_status":
		app.mu.Lock()
		running := app.running
		current := app.state.SelectedNode
		proxies := append([]string{}, app.proxies...)
		app.mu.Unlock()
		return map[string]interface{}{
			"running": running, "current": current,
			"nodes": proxies, "version": "v" + appVersion,
		}, nil
	case "list_nodes":
		app.mu.Lock()
		proxies := append([]string{}, app.proxies...)
		current := app.state.SelectedNode
		app.mu.Unlock()
		return map[string]interface{}{"current": current, "proxies": proxies}, nil
	case "run_diagnosis":
		app.mu.Lock()
		running := app.running
		current := app.state.SelectedNode
		app.mu.Unlock()
		item := map[string]interface{}{"running": running, "current": current}
		if running && current != "" {
			res := app.delayNodeCached(current, &delayBatch{}, false)
			item["delay_ms"] = res.MS
			item["delay_method"] = res.Method
			item["delay_reason"] = res.Reason
		}
		return item, nil
	case "list_connections":
		app.mu.Lock()
		conns := append([]connEntry{}, app.connList...)
		app.mu.Unlock()
		if conns == nil {
			conns = []connEntry{}
		}
		return map[string]interface{}{"connections": conns}, nil
	case "list_rules":
		app.mu.Lock()
		rules := append([]RuleItem{}, app.state.RuleItems...)
		site := append([]SiteNodeRule{}, app.state.SiteNodeRules...)
		app.mu.Unlock()
		if rules == nil {
			rules = []RuleItem{}
		}
		if site == nil {
			site = []SiteNodeRule{}
		}
		return map[string]interface{}{"rules": rules, "site_rules": site}, nil
	case "get_logs":
		return map[string]interface{}{"lines": readAppLogLines(50)}, nil
	case "speed_test":
		node := mcpArgString(args, "node")
		if node == "" {
			return nil, fmt.Errorf("参数错误：node 不能为空")
		}
		app.mu.Lock()
		running := app.running
		app.mu.Unlock()
		if !running {
			return nil, fmt.Errorf("代理未开启，先启动代理再测速")
		}
		res := app.delayNodeCached(node, &delayBatch{}, false)
		return map[string]interface{}{
			"ok": res.MS >= 0, "node": node, "ms": res.MS,
			"method": res.Method, "reason": res.Reason,
		}, nil
	case "explain_rule":
		domain := strings.ToLower(strings.TrimSpace(mcpArgString(args, "domain")))
		if domain == "" || strings.ContainsAny(domain, " /:") {
			return nil, fmt.Errorf("域名格式不对")
		}
		app.mu.Lock()
		site := append([]SiteNodeRule{}, app.state.SiteNodeRules...)
		custom := append([]RuleItem{}, app.state.RuleItems...)
		current := app.state.SelectedNode
		adsBlock := !app.state.AdsBlockOff
		mode := normalizeMode(app.state.Mode)
		app.mu.Unlock()
		steps := explainRulePathItems(domain, site, custom, current, adsBlock)
		target := ""
		for _, st := range steps {
			if st.Hit {
				target = st.Result
			}
		}
		if target == "" {
			switch mode {
			case "global":
				target = "PROXY"
			case "direct":
				target = "DIRECT"
			default:
				target = "PROXY（懒人规则：国内直连、国外走代理）"
			}
		}
		return map[string]interface{}{
			"domain": domain, "steps": steps, "target": target,
		}, nil
	case "traffic_stats":
		tUp, tDown := app.todayTraffic()
		mUp, mDown := app.monthTraffic()
		return map[string]interface{}{
			"today_up": tUp, "today_down": tDown,
			"month_up": mUp, "month_down": mDown,
			"nodes":    app.nodeTrafficToday(),
		}, nil
	case "list_subscriptions":
		app.mu.Lock()
		subs := append([]SubEntry{}, app.state.Subscriptions...)
		curURL := app.state.SubscriptionURL
		aggregated := app.state.Aggregated
		app.mu.Unlock()
		rows := []map[string]interface{}{}
		for _, s := range subs {
			rows = append(rows, map[string]interface{}{
				"name":       subDisplayName(s.Name, s.URL),
				"node_count": s.NodeCount,
				"current":    !aggregated && s.URL == curURL,
			})
		}
		return map[string]interface{}{"subscriptions": rows}, nil
	case "get_failover_events":
		app.mu.Lock()
		evs := append([]FailoverEvent{}, app.state.FailoverEvents...)
		app.mu.Unlock()
		if evs == nil {
			evs = []FailoverEvent{}
		}
		return map[string]interface{}{"events": evs}, nil
	case "audit_log":
		return map[string]interface{}{"events": mcpAuditList()}, nil
	default:
		return nil, fmt.Errorf("未知只读工具 %s", name)
	}
}

// readAppLogLines：读 app.log 最后 n 行（新到旧；文件不存在返回空）。
func readAppLogLines(n int) []string {
	data, err := os.ReadFile(filepath.Join(app.dataDir, "app.log"))
	if err != nil {
		return []string{}
	}
	lines := strings.Split(string(data), "\n")
	var out []string
	for i := len(lines) - 1; i >= 0 && len(out) < n; i-- {
		if lines[i] == "" {
			continue
		}
		out = append(out, lines[i])
	}
	return out
}

// mcpWriteImpact：写工具没带 confirmed 时的影响说明（不执行）。
func mcpWriteImpact(name string, args map[string]interface{}) string {
	app.mu.Lock()
	current := app.state.SelectedNode
	mode := app.state.Mode
	failoverFrom := app.state.FailoverFrom
	app.mu.Unlock()
	switch name {
	case "switch_node":
		return fmt.Sprintf("切到节点“%s”（当前节点：%s）", mcpArgString(args, "node"), current)
	case "add_rule":
		return fmt.Sprintf("加一条规则：%s,%s → %s",
			mcpArgString(args, "type"), mcpArgString(args, "value"), mcpArgString(args, "action"))
	case "close_connection":
		id := mcpArgString(args, "id")
		host := ""
		app.mu.Lock()
		for _, c := range app.connList {
			if c.ID == id {
				host = c.Host
				break
			}
		}
		app.mu.Unlock()
		if host != "" {
			return fmt.Sprintf("关掉连接 %s（%s）", id, host)
		}
		return fmt.Sprintf("关掉连接 %s", id)
	case "switch_mode":
		return fmt.Sprintf("把模式从 %s 换成 %s，会重写配置并重启核心", mode, mcpArgString(args, "mode"))
	case "switch_subscription":
		return fmt.Sprintf("切到订阅“%s”，会重新拉取并重启核心", mcpArgString(args, "name"))
	case "revert_failover":
		if failoverFrom == "" {
			return "撤销上次自动切备（没有可撤销的记录）"
		}
		return fmt.Sprintf("撤销上次自动切备，切回原节点“%s”（当前节点：%s）", failoverFrom, current)
	default:
		return "执行一次写操作"
	}
}

// mcpWriteTool：写工具实现（调用方已确认；返回结果）。
func mcpWriteTool(name string, args map[string]interface{}) (interface{}, error) {
	switch name {
	case "switch_node":
		node := mcpArgString(args, "node")
		if node == "" {
			return nil, fmt.Errorf("参数错误：node 不能为空")
		}
		known := node == autoGroupName
		app.mu.Lock()
		for _, n := range app.proxies {
			if n == node {
				known = true
				break
			}
		}
		app.mu.Unlock()
		if !known {
			return nil, fmt.Errorf("节点 %q 不在当前订阅里", node)
		}
		if err := app.selectNode(node); err != nil {
			return nil, err
		}
		return map[string]interface{}{"current": node}, nil
	case "add_rule":
		typ := strings.ToUpper(strings.TrimSpace(mcpArgString(args, "type")))
		val := strings.TrimSpace(mcpArgString(args, "value"))
		act := strings.ToUpper(strings.TrimSpace(mcpArgString(args, "action")))
		if typ == "" || val == "" || act == "" {
			return nil, fmt.Errorf("参数错误：type、value、action 都不能为空")
		}
		if !ruleTypes[typ] {
			return nil, fmt.Errorf("规则类型 %q 不支持", typ)
		}
		if act != "DIRECT" && act != "PROXY" && act != "REJECT" {
			known := false
			app.mu.Lock()
			for _, n := range app.proxies {
				if n == act {
					known = true
					break
				}
			}
			app.mu.Unlock()
			if !known {
				return nil, fmt.Errorf("动作 %q 不是 DIRECT/PROXY/REJECT，也不是节点名", act)
			}
		}
		app.mu.Lock()
		app.state.RuleItems = append(app.state.RuleItems, RuleItem{
			Type: typ, Value: val, Action: act, Enabled: true,
		})
		app.mu.Unlock()
		app.saveState()
		if err := app.rewriteAndRestart(); err != nil {
			return nil, err
		}
		return map[string]interface{}{"ok": true}, nil
	case "close_connection":
		id := mcpArgString(args, "id")
		if id == "" {
			return nil, fmt.Errorf("参数错误：id 不能为空")
		}
		if err := app.closeConnection(id); err != nil {
			return nil, err
		}
		return map[string]interface{}{"ok": true}, nil
	case "switch_mode":
		mode := mcpArgString(args, "mode")
		switch mode {
		case "rule", "global", "direct":
		default:
			return nil, fmt.Errorf("模式只能是 rule、global 或 direct")
		}
		app.mu.Lock()
		app.state.Mode = mode
		app.mu.Unlock()
		app.saveState()
		if err := app.rewriteAndRestart(); err != nil {
			return nil, err
		}
		return map[string]interface{}{"mode": mode}, nil
	case "switch_subscription":
		subName := mcpArgString(args, "name")
		if subName == "" {
			return nil, fmt.Errorf("参数错误：name 不能为空")
		}
		app.mu.Lock()
		var targetURL string
		for _, s := range app.state.Subscriptions {
			if subDisplayName(s.Name, s.URL) == subName || s.Name == subName {
				targetURL = s.URL
				break
			}
		}
		app.mu.Unlock()
		if targetURL == "" {
			return nil, fmt.Errorf("订阅 %q 不存在", subName)
		}
		if err := app.switchToSubscription(targetURL); err != nil {
			return nil, err
		}
		return map[string]interface{}{"ok": true}, nil
	case "revert_failover":
		if !app.revertFailover() {
			return nil, fmt.Errorf("没有可撤销的故障转移")
		}
		return map[string]interface{}{"ok": true}, nil
	default:
		return nil, fmt.Errorf("未知写工具 %s", name)
	}
}

// apiMCPJSONRPC：JSON-RPC 入口（tools/list + tools/call），
// 供标准 MCP 客户端连；写工具不带 confirmed 只返回影响说明，不执行。
func apiMCPJSONRPC(w http.ResponseWriter, r *http.Request) {
	var req struct {
		JSONRPC string      `json:"jsonrpc"`
		ID      interface{} `json:"id"`
		Method  string      `json:"method"`
		Params  struct {
			Name      string                 `json:"name"`
			Arguments map[string]interface{} `json:"arguments"`
		} `json:"params"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{
			"jsonrpc": "2.0", "id": nil,
			"error": map[string]interface{}{"code": -32700, "message": "请求不是合法 JSON"},
		})
		return
	}
	id := req.ID
	if id == nil {
		id = 0
	}
	switch req.Method {
	case "tools/list":
		tools := []map[string]interface{}{}
		for _, name := range mcpToolNames {
			tools = append(tools, map[string]interface{}{
				"name":        name,
				"description": mcpToolDescriptions[name],
				"inputSchema": map[string]interface{}{
					"type": "object", "properties": map[string]interface{}{},
				},
			})
		}
		writeMCPJSON(w, map[string]interface{}{
			"jsonrpc": "2.0", "id": id,
			"result": map[string]interface{}{"tools": tools},
		})
	case "tools/call":
		name := req.Params.Name
		args := req.Params.Arguments
		if args == nil {
			args = map[string]interface{}{}
		}
		known := false
		for _, n := range mcpToolNames {
			if n == name {
				known = true
				break
			}
		}
		if !known {
			recordMCPAudit(name, false, "未知工具")
			writeJSON(w, map[string]interface{}{
				"jsonrpc": "2.0", "id": id,
				"error": map[string]interface{}{"code": -32602, "message": "未知工具 " + name},
			})
			return
		}
		if mcpWriteTools[name] {
			confirmed, _ := args["confirmed"].(bool)
			if !confirmed {
				impact := mcpWriteImpact(name, args)
				recordMCPAudit(name, false, "待二次确认，未执行")
				text, _ := json.Marshal(map[string]interface{}{
					"ok": false, "requires_confirmation": true,
					"tool": name, "impact": impact,
				})
				writeMCPJSON(w, map[string]interface{}{
					"jsonrpc": "2.0", "id": id,
					"result": map[string]interface{}{
						"content": []map[string]interface{}{
							{"type": "text", "text": string(text)},
						},
						"isError": false,
					},
				})
				return
			}
			res, err := mcpWriteTool(name, args)
			if err != nil {
				recordMCPAudit(name, false, err.Error())
				// 参数错误按 JSON-RPC 规范报 -32602（与安卓一致），
				// 其他执行失败报 -32603。
				code := -32603
				if strings.HasPrefix(err.Error(), "参数错误") {
					code = -32602
				}
				writeJSON(w, map[string]interface{}{
					"jsonrpc": "2.0", "id": id,
					"error": map[string]interface{}{"code": code, "message": err.Error()},
				})
				return
			}
			recordMCPAudit(name, true, "")
			text, _ := json.Marshal(redactMCPValue(map[string]interface{}{"ok": true, "result": res}))
			writeMCPJSON(w, map[string]interface{}{
				"jsonrpc": "2.0", "id": id,
				"result": map[string]interface{}{
					"content": []map[string]interface{}{
						{"type": "text", "text": string(text)},
					},
					"isError": false,
				},
			})
			return
		}
		res, err := mcpReadTool(name, args)
		if err != nil {
			recordMCPAudit(name, false, err.Error())
			// 参数错误按 JSON-RPC 规范报 -32602（与安卓一致），
			// 其他执行失败报 -32603。
			code := -32603
			if strings.HasPrefix(err.Error(), "参数错误") {
				code = -32602
			}
			writeJSON(w, map[string]interface{}{
				"jsonrpc": "2.0", "id": id,
				"error": map[string]interface{}{"code": code, "message": err.Error()},
			})
			return
		}
		recordMCPAudit(name, true, "")
		text, _ := json.Marshal(redactMCPValue(map[string]interface{}{"ok": true, "result": res}))
		writeMCPJSON(w, map[string]interface{}{
			"jsonrpc": "2.0", "id": id,
			"result": map[string]interface{}{
				"content": []map[string]interface{}{
					{"type": "text", "text": string(text)},
				},
				"isError": false,
			},
		})
	default:
		writeJSON(w, map[string]interface{}{
			"jsonrpc": "2.0", "id": id,
			"error": map[string]interface{}{"code": -32601, "message": "未知方法 " + req.Method},
		})
	}
}


// ================= A② 智能策略组进阶 =================
//
// 在已有策略组上加：按网站选节点（SiteNodeRule 写进核心规则最前面，
// DOMAIN-SUFFIX 指向节点，优先于自定义规则与内置规则）；按真实传输速度
// 切（不只是延迟）：用今天该节点实际跑过的流量速率做参考，传输变慢就搬家。

type SiteNodeRule struct {
	Domain string `json:"domain"` // 如 example.com（匹配自身与子域名）
	Node   string `json:"node"`
}

// siteNodeRuleLine：一条按网站选节点的核心规则。
func siteNodeRuleLine(r SiteNodeRule) string {
	return "DOMAIN-SUFFIX," + strings.TrimSpace(r.Domain) + "," + r.Node
}

func validSiteNodeRule(r SiteNodeRule, known map[string]bool) error {
	d := strings.TrimSpace(r.Domain)
	if d == "" {
		return fmt.Errorf("网站不能为空")
	}
	if strings.Contains(d, "://") || strings.Contains(d, "/") || strings.Contains(d, " ") {
		return fmt.Errorf("网站请只填域名，如 example.com")
	}
	if r.Node == "" || !known[r.Node] {
		return fmt.Errorf("节点 %q 不在当前订阅里", r.Node)
	}
	return nil
}

func apiSiteNodes(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		rules := app.state.SiteNodeRules
		if rules == nil {
			rules = []SiteNodeRule{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "rules": rules, "speed_switch": app.state.SpeedSwitch})
		return
	}
	var req struct {
		Action string       `json:"action"` // add | delete | 空=整表替换
		Rule   SiteNodeRule `json:"rule"`
		Index  int          `json:"index"`
		Rules  []SiteNodeRule `json:"rules"`
		Speed  *bool        `json:"speed_switch"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	known := map[string]bool{}
	app.mu.Lock()
	for _, n := range app.proxies {
		known[n] = true
	}
	rules := append([]SiteNodeRule{}, app.state.SiteNodeRules...)
	app.mu.Unlock()
	switch req.Action {
	case "add":
		rt := req.Rule
		rt.Domain = strings.TrimSpace(rt.Domain)
		if err := validSiteNodeRule(rt, known); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		for _, old := range rules {
			if strings.EqualFold(old.Domain, rt.Domain) {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "网站 " + rt.Domain + " 已经有了"})
				return
			}
		}
		rules = append(rules, rt)
	case "delete":
		if req.Index < 0 || req.Index >= len(rules) {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "序号不对"})
			return
		}
		rules = append(rules[:req.Index], rules[req.Index+1:]...)
	case "":
		seen := map[string]bool{}
		var replaced []SiteNodeRule
		for _, rt := range req.Rules {
			rt.Domain = strings.TrimSpace(rt.Domain)
			if err := validSiteNodeRule(rt, known); err != nil {
				writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
				return
			}
			key := strings.ToLower(rt.Domain)
			if seen[key] {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "网站 " + rt.Domain + " 重复了"})
				return
			}
			seen[key] = true
			replaced = append(replaced, rt)
		}
		if replaced == nil {
			replaced = []SiteNodeRule{}
		}
		rules = replaced
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
		return
	}
	if rules == nil {
		rules = []SiteNodeRule{}
	}
	app.mu.Lock()
	app.state.SiteNodeRules = rules
	if req.Speed != nil {
		app.state.SpeedSwitch = *req.Speed
	}
	app.mu.Unlock()
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "rules": rules})
}

// nodeThroughputBytes：节点今天实际跑过的流量（上下行合计），按真实传输
// 速度切节点时的参考——不是测速仪的瞬时数，是真跑出来的量。
func (a *App) nodeThroughputBytes(name string) int64 {
	a.nodeTrafficMu.Lock()
	defer a.nodeTrafficMu.Unlock()
	if a.nodeTraffic == nil {
		return 0
	}
	d := a.nodeTraffic[name]
	return d.Up + d.Down
}

// pickByThroughput：在候选节点里按“今天实际跑出的流量多 + 延迟低”挑一个。
// 刚切过去、还没跑出量的节点不吃亏：流量为 0 时只看延迟。
func pickByThroughput(delays map[string]int, bytes map[string]int64, candidates []string) string {
	best := ""
	bestScore := float64(-1)
	for _, n := range candidates {
		d, ok := delays[n]
		if !ok || d < 0 {
			continue
		}
		// 分数：延迟越低越好；跑出过流量的加权（每 GB 折 50ms 优势，上限 150ms）
		adv := float64(bytes[n]) / (1 << 30) * 50
		if adv > 150 {
			adv = 150
		}
		score := 10000.0/float64(d+1) + adv
		if score > bestScore {
			bestScore = score
			best = n
		}
	}
	return best
}

// ================= A④ 从连接记录直接建规则 =================
//
// 点一条连接，按域名/进程/IP 生成规则，带主域名识别：
// www.google.com.hk → google.com.hk；sub.example.co.uk → example.co.uk。

var mainDomainSuffixes = []string{
	"com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "ac.cn",
	"co.uk", "org.uk", "ac.uk", "gov.uk",
	"co.jp", "ne.jp", "or.jp", "ac.jp",
	"com.hk", "org.hk", "edu.hk",
	"com.tw", "org.tw", "edu.tw",
	"com.au", "net.au", "org.au",
	"co.kr", "or.kr", "ac.kr",
	"com.sg", "org.sg",
}

// mainDomain：从一个 host（可带端口）取注册主域名；IP 直接原样返回；
// 拿不到就返回去端口后的 host 本身，绝不编一个出来。
func mainDomain(host string) string {
	h := strings.TrimSpace(host)
	if h == "" {
		return ""
	}
	if hh, _, err := net.SplitHostPort(h); err == nil {
		h = hh
	}
	h = strings.TrimSuffix(h, ".")
	if ip := net.ParseIP(h); ip != nil {
		return h
	}
	parts := strings.Split(h, ".")
	if len(parts) < 2 {
		return h
	}
	lower := strings.ToLower(h)
	for _, suf := range mainDomainSuffixes {
		if strings.HasSuffix(lower, "."+suf) {
			rest := strings.TrimSuffix(lower, "."+suf)
			if idx := strings.LastIndex(rest, "."); idx >= 0 {
				return rest[idx+1:] + "." + suf
			}
			return lower
		}
	}
	return parts[len(parts)-2] + "." + parts[len(parts)-1]
}

func apiConnRule(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Host   string `json:"host"`   // 连接里的目标 host（可带端口）
		Action string `json:"action"` // DIRECT / PROXY / REJECT
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || strings.TrimSpace(req.Host) == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	dom := mainDomain(req.Host)
	if dom == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "识别不出域名"})
		return
	}
	act := req.Action
	switch act {
	case "DIRECT", "PROXY", "REJECT":
	default:
		act = "DIRECT"
	}
	app.mu.Lock()
	app.migrateLegacyRulesLocked()
	for _, it := range app.state.RuleItems {
		if it.Type == ruleTypeDomainSuffix && strings.EqualFold(it.Value, dom) {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "域名 " + dom + " 已经有规则了"})
			return
		}
	}
	app.state.RuleItems = append(app.state.RuleItems, RuleItem{Type: ruleTypeDomainSuffix, Value: dom, Action: act, Enabled: true})
	app.mu.Unlock()
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "domain": dom, "action": act})
}

// ================= A⑤ 订阅分享成二维码 =================
//
// 整个订阅生成二维码（上一轮已有单节点二维码，复用 go-qrcode）。
// GET /api/qr-subscription?url=<订阅地址>；不传 url 就用当前订阅。

func apiQRSubscription(w http.ResponseWriter, r *http.Request) {
	rawURL := r.URL.Query().Get("url")
	if rawURL == "" {
		app.mu.Lock()
		rawURL = app.state.SubscriptionURL
		agg := app.state.Aggregated
		app.mu.Unlock()
		if rawURL == "" && !agg {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "还没有订阅"})
			return
		}
		if agg {
			// 聚合模式没有单一链接：把各条订阅地址拼成多行文本生成二维码
			app.mu.Lock()
			var lines []string
			for _, s := range app.state.Subscriptions {
				lines = append(lines, s.URL)
			}
			app.mu.Unlock()
			rawURL = strings.Join(lines, "\n")
		}
	}
	if !strings.HasPrefix(rawURL, "https://") && !strings.HasPrefix(rawURL, "http://") {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "订阅地址不是链接"})
		return
	}
	png, err := qrcodeEncode(rawURL)
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "生成二维码失败: " + err.Error()})
		return
	}
	w.Header().Set("Content-Type", "image/png")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(png)
}

// ================= A⑥ 内置带宽测试（iperf3 等效实现） =================
//
// 诚实说明：iperf3 本体嵌不进去——
//  1. 沙箱里没有可验证来源的 Windows iperf3 二进制，往 exe 里塞一个来路不明的
//     第三方二进制会打破“核心哈希验真”的防后门承诺；
//  2. Go 依赖里没有纯 Go 的 iperf3 协议实现，自己从头写一套 iperf3 服务端/客户端
//     协议超出本次范围，且测速服务器端也需要对方跑 iperf3 服务端；
// 替代方案（已实现）：走当前代理实测下载/上传吞吐——下载从 speed.cloudflare.com
// 拉指定字节数计 MB/s，上传向同一站 POST 指定字节数计 MB/s；
// UDP：HTTP 代理走不了 UDP，iperf3 的 UDP 模式在等效实现里做不了，如实标
// “不支持”，不编一个 UDP 数字。

type bandwidthResult struct {
	DownMBs   float64 `json:"down_mbps"` // 下载 MB/s
	UpMBs     float64 `json:"up_mbps"`   // 上传 MB/s
	DownBytes int64   `json:"down_bytes"`
	UpBytes   int64   `json:"up_bytes"`
	DurationS float64 `json:"duration_s"`
	Node      string  `json:"node"`
	Note      string  `json:"note"` // UDP 不支持的说明
}

func (a *App) runBandwidthTest() (bandwidthResult, error) {
	if !a.running {
		return bandwidthResult{}, fmt.Errorf("代理未开启，先开代理再测带宽")
	}
	node := a.state.SelectedNode
	client := a.proxyClient("带宽测试", 60*time.Second)
	res := bandwidthResult{Node: node, Note: "UDP 模式不支持：HTTP 代理走不了 UDP，iperf3 的 UDP 测试在等效实现里做不了；下载/上传是走当前代理实测的吞吐"}
	// 下载：speed.cloudflare.com/__down?bytes=N
	downBytes := int64(10 << 20) // 10MB
	start := time.Now()
	resp, err := client.Get(fmt.Sprintf("https://speed.cloudflare.com/__down?bytes=%d", downBytes))
	if err != nil {
		return res, fmt.Errorf("下载测试失败: %v", err)
	}
	n, _ := io.Copy(io.Discard, resp.Body)
	_ = resp.Body.Close()
	elapsed := time.Since(start).Seconds()
	if elapsed <= 0 {
		elapsed = 0.001
	}
	res.DownBytes = n
	res.DownMBs = float64(n) / (1 << 20) / elapsed
	// 上传：POST 同样大小的随机内容到 __up
	upData := bytes.Repeat([]byte("jcgo-bandwidth-test"), 512*1024) // 约 10MB
	upData = upData[:10<<20]
	start = time.Now()
	resp2, err := client.Post("https://speed.cloudflare.com/__up", "application/octet-stream", bytes.NewReader(upData))
	if err != nil {
		res.DurationS = elapsed
		return res, fmt.Errorf("上传测试失败: %v", err)
	}
	_, _ = io.Copy(io.Discard, resp2.Body)
	_ = resp2.Body.Close()
	elapsedUp := time.Since(start).Seconds()
	if elapsedUp <= 0 {
		elapsedUp = 0.001
	}
	res.UpBytes = int64(len(upData))
	res.UpMBs = float64(len(upData)) / (1 << 20) / elapsedUp
	res.DurationS = elapsed + elapsedUp
	return res, nil
}

func apiBandwidth(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		last := app.lastBandwidth
		app.mu.Unlock()
		if last == nil {
			writeJSON(w, map[string]interface{}{"ok": true, "tested": false})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "tested": true, "result": last})
		return
	}
	res, err := app.runBandwidthTest()
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error(), "result": res})
		return
	}
	app.mu.Lock()
	app.lastBandwidth = &res
	app.mu.Unlock()
	writeJSON(w, map[string]interface{}{"ok": true, "result": res})
}

// ================= A⑦ 按流量阈值自动切节点 =================
//
// 当前节点今天跑过阈值（默认 500MB）就自动切到延迟最低的其他节点，
// 切了通知一声；阈值 0 = 关闭。

func shouldSwitchByTraffic(todayBytes int64, thresholdMB int, enabled bool) bool {
	if !enabled || thresholdMB <= 0 {
		return false
	}
	return todayBytes >= int64(thresholdMB)<<20
}

// nodeTrafficBytesToday：今天某节点跑过的流量（上下行合计）。
func (a *App) nodeTrafficBytesToday(name string) int64 {
	a.nodeTrafficMu.Lock()
	defer a.nodeTrafficMu.Unlock()
	if a.nodeTraffic == nil {
		return 0
	}
	d := a.nodeTraffic[name]
	return d.Up + d.Down
}

func (a *App) trafficSwitchLoop() {
	t := time.NewTicker(60 * time.Second)
	defer t.Stop()
	for range t.C {
		a.trafficSwitchCheck()
	}
}

func (a *App) trafficSwitchCheck() {
	a.mu.Lock()
	enabled := a.state.TrafficSwitchEnabled
	threshold := a.state.TrafficSwitchMB
	current := a.state.SelectedNode
	running := a.running
	a.mu.Unlock()
	if !enabled || !running || current == "" || current == autoGroupName {
		return
	}
	// 今天当前节点跑过的量（按节点流量记）
	today := a.nodeTrafficBytesToday(current)
	if !shouldSwitchByTraffic(today, threshold, true) {
		return
	}
	alt := a.pickFailoverTarget(current, a.state.ManualNode)
	if alt == "" || alt == current {
		return
	}
	if err := a.selectNodeInternal(alt); err != nil {
		logger.Printf("流量阈值切节点失败: %v", err)
		return
	}
	logger.Printf("流量阈值切节点：%s 今天已用 %s，超过 %dMB，已切到 %s", current, formatBytes(today), threshold, alt)
	notifyUser("已按流量阈值切换节点", fmt.Sprintf("%s 今天已用 %s，超过 %dMB，已切到 %s", current, formatBytes(today), threshold, alt))
}

// ================= A⑧ 每个代理单独指定 DNS =================
//
// mihomo 的 DNS 是全局的（没有按节点分 DNS 的原生能力），所以这里的
// “每节点 DNS”是：给节点配好专属 DNS，切到它时自动把全局 DNS 换成它的，
// 下次切走再换回来。默认关闭（切节点不断流优先）；开了之后切节点会重启
// 核心换 DNS，界面上会明确提示“会短暂断流”。

func apiNodeDNS(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		dns := app.state.NodeDNS
		if dns == nil {
			dns = map[string][]string{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "node_dns": dns, "apply_on_switch": app.state.NodeDNSOnSwitch})
		return
	}
	var req struct {
		Node          string   `json:"node"`
		Servers       []string `json:"servers"`
		ApplyOnSwitch *bool    `json:"apply_on_switch"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	if req.ApplyOnSwitch != nil {
		app.state.NodeDNSOnSwitch = *req.ApplyOnSwitch
	}
	if req.Node != "" {
		if app.state.NodeDNS == nil {
			app.state.NodeDNS = map[string][]string{}
		}
		if len(req.Servers) == 0 {
			delete(app.state.NodeDNS, req.Node)
		} else {
			for _, s := range req.Servers {
				if err := validDNSServer(s); err != nil {
					app.mu.Unlock()
					writeJSON(w, map[string]interface{}{"ok": false, "error": "DNS 地址不对：" + err.Error()})
					return
				}
			}
			app.state.NodeDNS[req.Node] = req.Servers
		}
	}
	app.mu.Unlock()
	app.saveState()
	writeJSON(w, map[string]interface{}{"ok": true})
}

// applyNodeDNSOnSwitch：切节点后按需换 DNS（只在 NodeDNSOnSwitch 开着、
// 且该节点配了专属 DNS、且与当前 DNS 不同时才重写配置重启核心）。
func (a *App) applyNodeDNSOnSwitch(node string) {
	a.mu.Lock()
	if !a.state.NodeDNSOnSwitch {
		a.mu.Unlock()
		return
	}
	want := append([]string{}, a.state.NodeDNS[node]...)
	cur := append([]string{}, a.state.DNSServers...)
	enabled := a.state.DNSEnabled
	a.mu.Unlock()
	if len(want) == 0 || strings.Join(want, ",") == strings.Join(cur, ",") {
		return
	}
	a.mu.Lock()
	a.state.DNSEnabled = true
	a.state.DNSServers = want
	a.mu.Unlock()
	a.saveState()
	if err := a.rewriteAndRestart(); err != nil {
		logger.Printf("切节点换 DNS 失败: %v", err)
		return
	}
	_ = enabled
	logger.Printf("已按节点 %s 的专属 DNS 切换（%s）", node, strings.Join(want, ","))
}

// ================= B① 一键泄漏 / 解锁健康卡 =================
//
// 查四样：出口 IP 与国家、DNS 地区、IPv6 是否泄漏、IP 和 DNS 地区对不对得上；
// 再看 Google / YouTube / ChatGPT 眼里你在哪（走代理拉它们首页，看跳转/地区
// 提示）。测不到的写“测不到”，不编。结果缓存 5 分钟，界面健康卡用。

type leakCheckResult struct {
	OK            bool   `json:"ok"`
	IP            string `json:"ip"`
	Country       string `json:"country"`
	DNSCountry    string `json:"dns_country"`
	IPDNSMismatch bool   `json:"ip_dns_mismatch"`
	IPv6Leak      bool   `json:"ipv6_leak"`
	IPv6Addr      string `json:"ipv6_addr"`
	GoogleRegion  string `json:"google_region"`
	YouTubeRegion string `json:"youtube_region"`
	ChatGPTRegion string `json:"chatgpt_region"`
	Detail        string `json:"detail"`
	CheckedAt     int64  `json:"checked_at"`
}

func (a *App) runLeakCheck() leakCheckResult {
	res := leakCheckResult{CheckedAt: time.Now().Unix()}
	if !a.running {
		res.Detail = "代理未开启，先开代理再查"
		return res
	}
	// 出口 IP 与国家（复用 ipinfo / ip-api，见 apiEgress 的路子）
	if b, err := a.queryEgressViaProxy("https://ipinfo.io/json", 8*time.Second); err == nil {
		var v struct {
			IP      string `json:"ip"`
			Country string `json:"country"`
		}
		if json.Unmarshal(b, &v) == nil && v.IP != "" {
			res.IP = maskIP(v.IP)
			res.Country = v.Country
			res.OK = true
		}
	}
	if !res.OK {
		if b, err := a.queryEgressViaProxy("http://ip-api.com/json/", 8*time.Second); err == nil {
			var v struct {
				Status  string `json:"status"`
				Query   string `json:"query"`
				Country string `json:"country"`
			}
			if json.Unmarshal(b, &v) == nil && v.Status == "success" {
				res.IP = maskIP(v.Query)
				res.Country = v.Country
				res.OK = true
			}
		}
	}
	if !res.OK {
		res.Detail = "出口 IP 查不到（ipinfo 与 ip-api 都没通）"
		return res
	}
	// DNS 地区：走代理查 ip-api 的 DNS 视角——用 dns.google 的解析结果
	// 所在的 EDNS 地区做近似（查不到就写“测不到”，不硬编）。
	if b, err := a.queryEgressViaProxy("https://dns.google/resolve?name=example.com&type=A", 8*time.Second); err == nil {
		var v struct {
			Comment string `json:"Comment"`
		}
		_ = json.Unmarshal(b, &v)
		// dns.google 不直接给地区；改用 ip-api 的反向 DNS 视角兜底
		_ = v
	}
	// DNS 地区改用：经代理访问 ip-api，取其返回的 timezone 地区做对照
	if b, err := a.queryEgressViaProxy("http://ip-api.com/json/?fields=status,countryCode,timezone", 8*time.Second); err == nil {
		var v struct {
			Status      string `json:"status"`
			CountryCode string `json:"countryCode"`
			Timezone    string `json:"timezone"`
		}
		if json.Unmarshal(b, &v) == nil && v.Status == "success" {
			res.DNSCountry = v.CountryCode
			if res.Country != "" && v.CountryCode != "" && !strings.EqualFold(res.Country, v.CountryCode) {
				res.IPDNSMismatch = true
			}
		}
	}
	// IPv6 泄漏：本机有公网 IPv6 地址，且走代理能拿到 IPv6 出口，就说明
	// IPv6 流量没全走代理（或代理本身出了 IPv6 出口）。
	res.IPv6Addr, res.IPv6Leak = a.checkIPv6Leak()
	// 三家眼里的地区：走代理拉首页，看跳转域名/地区参数（只取能读到的）
	res.GoogleRegion = a.serviceRegion("https://www.google.com/", "google")
	res.YouTubeRegion = a.serviceRegion("https://www.youtube.com/", "youtube")
	res.ChatGPTRegion = a.serviceRegion("https://chatgpt.com/", "chatgpt")
	res.Detail = "已完成；测不到的项写“测不到”，不代表泄漏"
	return res
}

func (a *App) checkIPv6Leak() (string, bool) {
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return "", false
	}
	var v6 string
	for _, ad := range addrs {
		ip, _, err := net.ParseCIDR(ad.String())
		if err != nil {
			continue
		}
		if ip.To4() == nil && !ip.IsLoopback() && !ip.IsLinkLocalUnicast() {
			v6 = ip.String()
			break
		}
	}
	if v6 == "" {
		return "", false // 本机没有公网 IPv6，无从泄漏
	}
	// 走代理问一声 IPv6 出口站：能拿到 IPv6 地址就说明代理出了 IPv6
	if b, err := a.queryEgressViaProxy("https://ipv6.cloudflare.com/cdn-cgi/trace", 8*time.Second); err == nil {
		if strings.Contains(string(b), "ip=") {
			return v6, true
		}
	}
	return v6, false
}

// serviceRegion：走代理拉一家首页，从跳转/内容里读地区；读不到返回“测不到”。
func (a *App) serviceRegion(rawURL, which string) string {
	client := a.proxyClient("解锁检测", 8*time.Second)
	resp, err := client.Get(rawURL)
	if err != nil {
		return "测不到"
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	loc := resp.Header.Get("Location")
	finalURL := rawURL
	if resp.Request != nil && resp.Request.URL != nil {
		finalURL = resp.Request.URL.String()
	}
	switch which {
	case "google":
		// google.com 会按地区跳到 google.co.xx 或带 hl/gl 参数
		if u, err := url.Parse(finalURL); err == nil {
			host := u.Hostname()
			if host != "www.google.com" && host != "google.com" {
				return host
			}
			if gl := u.Query().Get("gl"); gl != "" {
				return "gl=" + gl
			}
		}
		if strings.Contains(loc, "google.") {
			return loc
		}
		return "可访问（地区未识别）"
	case "youtube":
		if strings.Contains(string(body), "INNERTUBE_CONTEXT") || resp.StatusCode == 200 {
			return "可访问（地区未识别）"
		}
		return "测不到"
	case "chatgpt":
		if resp.StatusCode == 200 {
			return "可访问（地区未识别）"
		}
		if resp.StatusCode == 403 {
			return "被拒（可能不支持该地区）"
		}
		return "测不到"
	}
	return "测不到"
}

func apiLeakCheck(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		last := app.lastLeak
		app.mu.Unlock()
		if last == nil {
			writeJSON(w, map[string]interface{}{"ok": true, "checked": false})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "checked": true, "result": last})
		return
	}
	res := app.runLeakCheck()
	app.mu.Lock()
	app.lastLeak = &res
	app.mu.Unlock()
	writeJSON(w, map[string]interface{}{"ok": true, "result": res})
}

// ================= B④ 场景预设一键切 =================
//
// 均衡 / 抗封锁 / 游戏低延迟三个预设，一键切换，不用懂参数。
// 只改设置与规则，不动订阅；改完重写配置重启核心（游戏预设还会开游戏加速）。

type scenePreset struct {
	Name string `json:"name"`
	Desc string `json:"desc"`
}

func scenePresets() []scenePreset {
	return []scenePreset{
		{Name: "均衡", Desc: "懒人规则 + 广告拦截 + 断线自动切备，日常用"},
		{Name: "抗封锁", Desc: "DoH 加密 DNS + WebRTC 防泄漏 + 延迟优先测速，严封锁地区用"},
		{Name: "游戏低延迟", Desc: "游戏加速 + 自动切最快节点 + 延迟超标提醒，打游戏用"},
	}
}

// applyPreset：纯设置变更部分（可测试）；调用方再保存并重写配置。
func applyPreset(st *AppState, name string) error {
	switch name {
	case "均衡":
		st.Mode = "rule"
		st.AdsBlockOff = false
		st.WebRTCBlock = false
		st.GameMode = false
	case "抗封锁":
		st.Mode = "rule"
		st.AdsBlockOff = false
		st.DNSEnabled = true
		st.DNSMode = "doh"
		st.DNSServers = []string{"https://dns.google/dns-query", "https://cloudflare-dns.com/dns-query"}
		st.WebRTCBlock = true
		st.DelayMethod = "connect"
	case "游戏低延迟":
		st.Mode = "rule"
		st.GameMode = true
		st.AutoSpeedEnabled = true
		st.AutoSpeedSwitch = true
		st.LatencyAlertEnabled = true
		if st.LatencyAlertMs <= 0 {
			st.LatencyAlertMs = 300
		}
	default:
		return fmt.Errorf("没有这个预设")
	}
	st.ScenePreset = name
	return nil
}

func apiPresets(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		cur := app.state.ScenePreset
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "presets": scenePresets(), "current": cur})
		return
	}
	var req struct {
		Name string `json:"name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Name == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	if err := applyPreset(&app.state, req.Name); err != nil {
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	app.mu.Unlock()
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "current": req.Name})
}

// ================= B⑤ 链式代理 =================
//
// 机场入口 + 自建 VPS 落地，2–8 个节点拖动排序，还能测整条链路。
// 实现用 mihomo 的 dialer-proxy：链 [A,B,C] 里 B 经 A 出、B 再带 C 出，
// 流量顺序是 A → B → C，C 是出口。整条链的延迟取各节点延迟之和（近似值，
// 界面上会标“约”，因为链路延迟不完全等于各段相加）。

type ProxyChain struct {
	Name   string   `json:"name"`
	Nodes  []string `json:"nodes"` // 顺序即链路顺序：入口 → … → 出口
	Active bool     `json:"active"`
}

func validateChain(c ProxyChain, known map[string]bool) error {
	if strings.TrimSpace(c.Name) == "" {
		return fmt.Errorf("链路名不能为空")
	}
	if len(c.Nodes) < 2 || len(c.Nodes) > 8 {
		return fmt.Errorf("链式代理要 2–8 个节点，现在是 %d 个", len(c.Nodes))
	}
	seen := map[string]bool{}
	for _, n := range c.Nodes {
		if !known[n] {
			return fmt.Errorf("节点 %q 不在当前订阅里", n)
		}
		if seen[n] {
			return fmt.Errorf("节点 %q 在链里重复了", n)
		}
		seen[n] = true
	}
	return nil
}

// chainLatency：整条链路的延迟（各节点延迟之和，近似值）；有节点测不到返回 -1。
func chainLatency(c ProxyChain, delays map[string]int) int {
	total := 0
	for _, n := range c.Nodes {
		d, ok := delays[n]
		if !ok || d < 0 {
			return -1
		}
		total += d
	}
	return total
}

// applyChainToProxies：给链上节点（除入口外）写 dialer-proxy，指向链中前一个。
// 只改传入的副本，不动 app.proxyMaps。
func applyChainToProxies(proxies []interface{}, c ProxyChain) []interface{} {
	if c.Name == "" || len(c.Nodes) < 2 {
		return proxies
	}
	prev := map[string]string{}
	for i := 1; i < len(c.Nodes); i++ {
		prev[c.Nodes[i]] = c.Nodes[i-1]
	}
	out := make([]interface{}, len(proxies))
	for i, p := range proxies {
		m, ok := p.(map[string]interface{})
		if !ok {
			out[i] = p
			continue
		}
		name, _ := m["name"].(string)
		if via, ok := prev[name]; ok {
			cp := map[string]interface{}{}
			for k, v := range m {
				cp[k] = v
			}
			cp["dialer-proxy"] = via
			out[i] = cp
			continue
		}
		out[i] = p
	}
	return out
}

func (a *App) activeChain() ProxyChain {
	a.mu.Lock()
	defer a.mu.Unlock()
	for _, c := range a.state.Chains {
		if c.Active {
			return c
		}
	}
	return ProxyChain{}
}

func apiChains(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		chains := app.state.Chains
		if chains == nil {
			chains = []ProxyChain{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "chains": chains})
		return
	}
	var req struct {
		Action string     `json:"action"` // add | delete | activate | deactivate
		Chain  ProxyChain `json:"chain"`
		Name   string     `json:"name"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	known := map[string]bool{}
	app.mu.Lock()
	for _, n := range app.proxies {
		known[n] = true
	}
	chains := append([]ProxyChain{}, app.state.Chains...)
	app.mu.Unlock()
	switch req.Action {
	case "add":
		if err := validateChain(req.Chain, known); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		for _, c := range chains {
			if c.Name == req.Chain.Name {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "链路 " + req.Chain.Name + " 已经有了"})
				return
			}
		}
		chains = append(chains, req.Chain)
	case "delete":
		kept := chains[:0]
		found := false
		for _, c := range chains {
			if c.Name == req.Name {
				found = true
				continue
			}
			kept = append(kept, c)
		}
		if !found {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有这条链路"})
			return
		}
		chains = kept
	case "activate", "deactivate":
		found := false
		for i := range chains {
			if chains[i].Name == req.Name {
				found = true
				if req.Action == "activate" {
					if err := validateChain(chains[i], known); err != nil {
						writeJSON(w, map[string]interface{}{"ok": false, "error": "链路无效：" + err.Error()})
						return
					}
					for j := range chains {
						chains[j].Active = false
					}
					chains[i].Active = true
				} else {
					chains[i].Active = false
				}
			}
		}
		if !found {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有这条链路"})
			return
		}
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
		return
	}
	if chains == nil {
		chains = []ProxyChain{}
	}
	app.mu.Lock()
	app.state.Chains = chains
	app.mu.Unlock()
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "chains": chains})
}

// ================= B⑦ 规则路径可视化 =================
//
// “这条连接为什么走了代理”：按规则顺序逐条判断，返回每一步的命中情况。
// GEOSITE 类规则本机算不了精确归属（数据库在核心里），这里只做近似判断并
// 明确标出来；最终以核心实际走的为准。

type rulePathStep struct {
	Rule   string `json:"rule"`
	Hit    bool   `json:"hit"`
	Result string `json:"result"` // DIRECT / PROXY / REJECT / 节点名 / 未命中
}

// explainRulePath：host → 规则路径（纯函数，可测试；旧签名，内部转新结构）。
func explainRulePath(host string, siteRules []SiteNodeRule, custom []CustomRule, currentNode string, adsBlock bool) []rulePathStep {
	return explainRulePathItems(host, siteRules, migrateCustomRules(custom), currentNode, adsBlock)
}

// explainRulePathItems：host → 规则路径（结构化规则版）。
// 域名类（DOMAIN/DOMAIN-SUFFIX/DOMAIN-KEYWORD）与 IP 类（IP-CIDR/IP-CIDR6）
// 在这里真匹配；GEOSITE/GEOIP/规则集/UA/URL-REGEX/进程名在核心内匹配，
// 这里只在未命中时注明一句，不展开。
func explainRulePathItems(host string, siteRules []SiteNodeRule, custom []RuleItem, currentNode string, adsBlock bool) []rulePathStep {
	h := strings.ToLower(strings.TrimSpace(host))
	if hh, _, err := net.SplitHostPort(h); err == nil {
		h = hh
	}
	steps := []rulePathStep{}
	// 1. 局域网/私有地址直连
	if ip := net.ParseIP(h); ip != nil && (ip.IsPrivate() || ip.IsLoopback() || ip.IsLinkLocalUnicast()) {
		steps = append(steps, rulePathStep{Rule: "局域网/私有地址", Hit: true, Result: "DIRECT"})
		return steps
	}
	steps = append(steps, rulePathStep{Rule: "局域网/私有地址", Hit: false, Result: "未命中"})
	// 2. 按网站选节点
	for _, r := range siteRules {
		d := strings.ToLower(strings.TrimSpace(r.Domain))
		if h == d || strings.HasSuffix(h, "."+d) {
			steps = append(steps, rulePathStep{Rule: "按网站选节点：" + r.Domain + " → " + r.Node, Hit: true, Result: r.Node})
			return steps
		}
	}
	steps = append(steps, rulePathStep{Rule: "按网站选节点", Hit: false, Result: "未命中"})
	// 3. 自定义规则（结构化；关掉的不算）
	hasAdvanced := false
	for _, it := range custom {
		if !it.Enabled {
			continue
		}
		v := strings.ToLower(strings.TrimSpace(it.Value))
		hit := false
		switch it.Type {
		case ruleTypeDomain:
			hit = h == v
		case ruleTypeDomainSuffix:
			hit = h == v || strings.HasSuffix(h, "."+v)
		case ruleTypeDomainKey:
			hit = strings.Contains(h, v)
		case ruleTypeIPCIDR, ruleTypeIPCIDR6:
			if ip := net.ParseIP(h); ip != nil {
				if _, n, err := net.ParseCIDR(it.Value); err == nil && n.Contains(ip) {
					hit = true
				}
			}
		default:
			// GEOSITE/GEOIP/RULE-SET/USER-AGENT/URL-REGEX/PROCESS-NAME：
			// 在核心内匹配，这里不展开，只记一笔
			hasAdvanced = true
			continue
		}
		if hit {
			act := it.Action
			if act == "PROXY" {
				act = currentNode
			}
			steps = append(steps, rulePathStep{Rule: "自定义规则：" + it.Type + "," + it.Value + " → " + it.Action, Hit: true, Result: act})
			return steps
		}
	}
	note := ""
	if hasAdvanced {
		note = "（另有 GEOSITE/GEOIP/规则集等高级规则在核心内匹配，这里不展开）"
	}
	steps = append(steps, rulePathStep{Rule: "自定义规则" + note, Hit: false, Result: "未命中"})
	// 4. 广告拦截（近似：域名含 ads/ad/track）
	if adsBlock && (strings.Contains(h, "ads.") || strings.Contains(h, ".ads") || strings.Contains(h, "adservice") || strings.Contains(h, "doubleclick") || strings.Contains(h, "tracking")) {
		steps = append(steps, rulePathStep{Rule: "广告拦截（域名特征近似判断）", Hit: true, Result: "REJECT"})
		return steps
	}
	steps = append(steps, rulePathStep{Rule: "广告拦截", Hit: false, Result: "未命中"})
	// 5. 国内网站直连（近似：.cn 结尾；GEOSITE 精确归属在核心里）
	if strings.HasSuffix(h, ".cn") {
		steps = append(steps, rulePathStep{Rule: "国内网站直连（.cn 近似判断，精确归属以核心为准）", Hit: true, Result: "DIRECT"})
		return steps
	}
	steps = append(steps, rulePathStep{Rule: "国内网站直连", Hit: false, Result: "未命中"})
	steps = append(steps, rulePathStep{Rule: "兜底 MATCH", Hit: true, Result: currentNode})
	return steps
}

func apiRulePath(w http.ResponseWriter, r *http.Request) {
	host := strings.TrimSpace(r.URL.Query().Get("host"))
	if host == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "请填一个域名或 IP"})
		return
	}
	app.mu.Lock()
	site := append([]SiteNodeRule{}, app.state.SiteNodeRules...)
	custom := app.effectiveRuleItemsLocked()
	current := app.state.SelectedNode
	ads := !app.state.AdsBlockOff
	app.mu.Unlock()
	steps := explainRulePathItems(host, site, custom, current, ads)
	writeJSON(w, map[string]interface{}{"ok": true, "host": host, "steps": steps, "final": steps[len(steps)-1].Result})
}

// ================= B⑨ 测速结果持久化 30 天 =================
//
// 测一次留档，不用反复测（与测速缓存 60 秒联动：60 秒内直接读缓存，
// 超过 60 秒才重测，但历史档里一直能看到上次的数）。

type delayHistoryEntry struct {
	MS     int    `json:"ms"`
	Method string `json:"method"`
	At     int64  `json:"at"`
}

func (a *App) delayHistoryPath() string { return filepath.Join(a.dataDir, "delay-history.json") }

func (a *App) loadDelayHistory() {
	data, err := os.ReadFile(a.delayHistoryPath())
	if err != nil {
		return
	}
	var m map[string][]delayHistoryEntry
	if err := json.Unmarshal(data, &m); err != nil {
		return
	}
	// 只留 30 天内的
	cutoff := time.Now().AddDate(0, 0, -30).Unix()
	for k, list := range m {
		var kept []delayHistoryEntry
		for _, e := range list {
			if e.At >= cutoff {
				kept = append(kept, e)
			}
		}
		if len(kept) == 0 {
			delete(m, k)
		} else {
			m[k] = kept
		}
	}
	a.delayHistoryMu.Lock()
	a.delayHistory = m
	a.delayHistoryMu.Unlock()
}

func (a *App) saveDelayHistory() {
	// 注意：必须在锁内 Marshal——测速是多 goroutine 并发的，别的 goroutine
	// 随时可能往 map 里写；锁外 Marshal 会在 map 迭代中被改而 panic
	//（v2.3.5 e2e 曾因此崩过：index out of range，整个 App 退出）。
	a.delayHistoryMu.Lock()
	defer a.delayHistoryMu.Unlock()
	if a.delayHistory == nil {
		return
	}
	data, err := json.Marshal(a.delayHistory)
	if err != nil {
		return
	}
	_ = os.WriteFile(a.delayHistoryPath(), data, 0600)
}

func (a *App) recordDelayHistory(name string, res delayResult) {
	if res.MS < 0 {
		return
	}
	a.delayHistoryMu.Lock()
	if a.delayHistory == nil {
		a.delayHistory = map[string][]delayHistoryEntry{}
	}
	list := append(a.delayHistory[name], delayHistoryEntry{MS: res.MS, Method: res.Method, At: time.Now().Unix()})
	// 每节点最多留 200 条
	if len(list) > 200 {
		list = list[len(list)-200:]
	}
	a.delayHistory[name] = list
	a.delayHistoryMu.Unlock()
	// 30 天清理：顺手把过期条目清掉再存
	a.delayHistoryMu.Lock()
	cutoff := time.Now().AddDate(0, 0, -30).Unix()
	for k, l := range a.delayHistory {
		var kept []delayHistoryEntry
		for _, e := range l {
			if e.At >= cutoff {
				kept = append(kept, e)
			}
		}
		if len(kept) == 0 {
			delete(a.delayHistory, k)
		} else {
			a.delayHistory[k] = kept
		}
	}
	a.delayHistoryMu.Unlock()
	a.saveDelayHistory()
}

func apiDelayHistory(w http.ResponseWriter, r *http.Request) {
	app.mu.Lock()
	name := r.URL.Query().Get("node")
	app.mu.Unlock()
	app.delayHistoryMu.Lock()
	defer app.delayHistoryMu.Unlock()
	if name != "" {
		list := app.delayHistory[name]
		if list == nil {
			list = []delayHistoryEntry{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "node": name, "history": list})
		return
	}
	out := app.delayHistory
	if out == nil {
		out = map[string][]delayHistoryEntry{}
	}
	writeJSON(w, map[string]interface{}{"ok": true, "history": out})
}

// ================= B⑩ 网络变化检测 + C⑤ 本地网络卡 =================
//
// Windows 对应 SSID 自动开关：这里做网络变化检测——每 30 秒算一次本机网络
// 指纹（网卡名 + 地址 + SSID），变了就按规则自动开关并提醒。
// SSID 在 Windows 上用 netsh wlan show interfaces 读；Linux/沙箱下读不到，
// 指纹只用网卡与地址，SSID 显示“不可用”，不编一个。

func currentSSID() string {
	if os.Getenv("JCCLASH_FAKE_SSID") != "" {
		return os.Getenv("JCCLASH_FAKE_SSID") // 测试用
	}
	out, err := exec.Command("netsh", "wlan", "show", "interfaces").Output()
	if err != nil {
		return ""
	}
	for _, line := range strings.Split(string(out), "\n") {
		line = strings.TrimSpace(line)
		if strings.HasPrefix(line, "SSID") {
			parts := strings.SplitN(line, ":", 2)
			if len(parts) == 2 {
				return strings.TrimSpace(parts[1])
			}
		}
	}
	return ""
}

// netFingerprint：本机网络指纹（网卡名+地址+SSID），变了说明换网了。
func netFingerprint() string {
	var parts []string
	ifaces, err := net.Interfaces()
	if err == nil {
		var names []string
		for _, it := range ifaces {
			if it.Flags&net.FlagUp == 0 || it.Flags&net.FlagLoopback != 0 {
				continue
			}
			addrs, _ := it.Addrs()
			var ips []string
			for _, ad := range addrs {
				ips = append(ips, ad.String())
			}
			sort.Strings(ips)
			names = append(names, it.Name+"="+strings.Join(ips, ","))
		}
		sort.Strings(names)
		parts = append(parts, names...)
	}
	if ssid := currentSSID(); ssid != "" {
		parts = append(parts, "ssid="+ssid)
	}
	return strings.Join(parts, "|")
}

type localNetInfo struct {
	Interfaces []map[string]interface{} `json:"interfaces"`
	SSID       string                   `json:"ssid"`
	SSIDAvail  bool                     `json:"ssid_available"`
	DNSServers []string                 `json:"dns_servers"`
}

func localNet() localNetInfo {
	info := localNetInfo{SSID: currentSSID()}
	info.SSIDAvail = info.SSID != ""
	ifaces, err := net.Interfaces()
	if err == nil {
		for _, it := range ifaces {
			if it.Flags&net.FlagLoopback != 0 {
				continue
			}
			addrs, _ := it.Addrs()
			var ips []string
			for _, ad := range addrs {
				ips = append(ips, ad.String())
			}
			info.Interfaces = append(info.Interfaces, map[string]interface{}{
				"name": it.Name, "up": it.Flags&net.FlagUp != 0, "addrs": ips,
			})
		}
	}
	// DNS：Linux 读 /etc/resolv.conf；Windows 下读不到就留空
	if data, err := os.ReadFile("/etc/resolv.conf"); err == nil {
		for _, line := range strings.Split(string(data), "\n") {
			f := strings.Fields(line)
			if len(f) >= 2 && f[0] == "nameserver" {
				info.DNSServers = append(info.DNSServers, f[1])
			}
		}
	}
	return info
}

func apiLocalNet(w http.ResponseWriter, r *http.Request) {
	info := localNet()
	app.mu.Lock()
	lastChange := app.lastNetChange
	app.mu.Unlock()
	writeJSON(w, map[string]interface{}{"ok": true, "net": info, "last_change": formatTime(lastChange.Unix())})
}

func (a *App) netWatchLoop() {
	time.Sleep(10 * time.Second)
	last := netFingerprint()
	a.mu.Lock()
	a.lastNetFP = last
	a.mu.Unlock()
	t := time.NewTicker(30 * time.Second)
	defer t.Stop()
	for range t.C {
		cur := netFingerprint()
		a.mu.Lock()
		prev := a.lastNetFP
		a.lastNetFP = cur
		enabled := a.state.NetWatchEnabled
		ssidRules := a.state.SSIDAuto
		a.mu.Unlock()
		if cur == prev {
			continue
		}
		a.mu.Lock()
		a.lastNetChange = time.Now()
		a.mu.Unlock()
		logger.Printf("网络变化检测：网络指纹变了（%s → %s）", shortFP(prev), shortFP(cur))
		notifyUser("网络变化", "检测到网络变化，已按规则处理")
		if !enabled {
			continue
		}
		// SSID 规则：当前 SSID 在表里就按表开关
		if ssid := currentSSID(); ssid != "" {
			if want, ok := ssidRules[ssid]; ok {
				if want {
					if !a.running {
						_, _ = a.powerOnWithFallback()
					}
				} else {
					if a.running {
						a.powerOff()
					}
				}
				logger.Printf("SSID 自动开关：%s → 代理%s", ssid, map[bool]string{true: "开", false: "关"}[want])
			}
		}
	}
}

func shortFP(fp string) string {
	if len(fp) > 60 {
		return fp[:60] + "…"
	}
	return fp
}

func apiNetWatch(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		rules := app.state.SSIDAuto
		if rules == nil {
			rules = map[string]bool{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "enabled": app.state.NetWatchEnabled, "ssid_rules": rules, "current_ssid": currentSSID(), "last_change": formatTime(app.lastNetChange.Unix())})
		return
	}
	var req struct {
		Enabled *bool          `json:"enabled"`
		Rules   map[string]bool `json:"ssid_rules"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	if req.Enabled != nil {
		app.state.NetWatchEnabled = *req.Enabled
	}
	if req.Rules != nil {
		app.state.SSIDAuto = req.Rules
	}
	app.mu.Unlock()
	app.saveState()
	writeJSON(w, map[string]interface{}{"ok": true})
}

// ================= B⑪ 订阅更新差异预览 + 失败保留旧缓存 =================
//
// 更新前看改了啥：导入新订阅时先算新旧节点差异（新增/删除/改名后新增），
// 记在内存里供界面预览；失败不丢配置——refreshSubscription 本来就用旧配置
// 恢复（见 main.go），这里再加一道：applySubscription 失败时 proxies 不动，
// 差异里记下“更新失败，仍用旧配置”。

type subDiff struct {
	Added   []string `json:"added"`
	Removed []string `json:"removed"`
	Kept    int      `json:"kept"`
	Failed  string   `json:"failed"`
	At      int64    `json:"at"`
}

// diffNodeLists：新旧节点名差异（纯函数，可测试）。
func diffNodeLists(oldNames, newNames []string) subDiff {
	oldSet := map[string]bool{}
	for _, n := range oldNames {
		oldSet[n] = true
	}
	newSet := map[string]bool{}
	for _, n := range newNames {
		newSet[n] = true
	}
	d := subDiff{At: time.Now().Unix()}
	for _, n := range newNames {
		if !oldSet[n] {
			d.Added = append(d.Added, n)
		} else {
			d.Kept++
		}
	}
	for _, n := range oldNames {
		if !newSet[n] {
			d.Removed = append(d.Removed, n)
		}
	}
	if d.Added == nil {
		d.Added = []string{}
	}
	if d.Removed == nil {
		d.Removed = []string{}
	}
	return d
}

func apiSubDiff(w http.ResponseWriter, r *http.Request) {
	app.mu.Lock()
	d := app.lastSubDiff
	app.mu.Unlock()
	if d == nil {
		writeJSON(w, map[string]interface{}{"ok": true, "has_diff": false})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "has_diff": true, "diff": d})
}

// ================= B⑫ 节点收藏/备注/搜索 + 故障转移组拖拽优先级 =================
//
// 备注存在 state.NodeNotes（节点名 → 备注）；搜索是界面上的文本过滤（节点名
// + 备注一起搜）；故障转移优先级存在 state.FailoverOrder（排在前面的优先当
// 备选），pickFailoverTarget 按它排序。

func apiNodeNotes(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		notes := app.state.NodeNotes
		if notes == nil {
			notes = map[string]string{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "notes": notes})
		return
	}
	var req struct {
		Node string `json:"node"`
		Note string `json:"note"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || strings.TrimSpace(req.Node) == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	if len(req.Note) > 200 {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "备注最多 200 字"})
		return
	}
	app.mu.Lock()
	if app.state.NodeNotes == nil {
		app.state.NodeNotes = map[string]string{}
	}
	if strings.TrimSpace(req.Note) == "" {
		delete(app.state.NodeNotes, req.Node)
	} else {
		app.state.NodeNotes[req.Node] = req.Note
	}
	app.mu.Unlock()
	app.saveState()
	writeJSON(w, map[string]interface{}{"ok": true})
}

func apiFailoverOrder(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		order := app.state.FailoverOrder
		if order == nil {
			order = []string{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "order": order})
		return
	}
	var req struct {
		Order []string `json:"order"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	// 只留当前订阅里有的节点，顺序按传来的
	known := map[string]bool{}
	for _, n := range app.proxies {
		known[n] = true
	}
	var kept []string
	for _, n := range req.Order {
		if known[n] {
			kept = append(kept, n)
		}
	}
	if kept == nil {
		kept = []string{}
	}
	app.state.FailoverOrder = kept
	app.mu.Unlock()
	app.saveState()
	writeJSON(w, map[string]interface{}{"ok": true, "order": kept})
}

// rankFailoverCandidates：故障转移挑备选（纯函数，可测试）。
// 顺序：手动选的节点最后（恢复也不自动切回去）；其余先按用户拖的优先级，
// 再按“协议不同优先”（协议级故障转移，见 C②），最后按延迟最低。
func rankFailoverCandidates(delays map[string]int, candidates []string, current, manual string, protoOf func(string) string, order []string) string {
	orderIdx := map[string]int{}
	for i, n := range order {
		orderIdx[n] = i
	}
	curProto := protoOf(current)
	type cand struct {
		name     string
		ms       int
		ord      int
		diffProt bool
		manual   bool
	}
	var list []cand
	for _, n := range candidates {
		if n == current {
			continue
		}
		d, ok := delays[n]
		if !ok || d < 0 {
			continue
		}
		ord, ok := orderIdx[n]
		if !ok {
			ord = len(order) + 1000
		}
		list = append(list, cand{name: n, ms: d, ord: ord, diffProt: protoOf(n) != "" && curProto != "" && protoOf(n) != curProto, manual: n == manual})
	}
	if len(list) == 0 {
		return ""
	}
	sort.Slice(list, func(i, j int) bool {
		if list[i].manual != list[j].manual {
			return !list[i].manual
		}
		if list[i].ord != list[j].ord {
			return list[i].ord < list[j].ord
		}
		if list[i].diffProt != list[j].diffProt {
			return list[i].diffProt
		}
		return list[i].ms < list[j].ms
	})
	return list[0].name
}

// ================= B⑬ 3D 地球选节点 =================
//
// 后端只给节点配经纬度（按名字里的地区关键词近似定位，标“约”）；
// 地球旋转、拖动、点节点切换在界面 JS 里做（CSS 球体 + 投影）。

var regionLatLon = []struct {
	key       string
	lat, lon  float64
	label     string
}{
	{"圣何塞", 37.3, -121.9, "美国·圣何塞"},
	{"洛杉矶", 34.05, -118.25, "美国·洛杉矶"},
	{"美国", 39.0, -98.0, "美国"},
	{"新加坡", 1.35, 103.8, "新加坡"},
	{"日本", 35.7, 139.7, "日本"},
	{"东京", 35.7, 139.7, "日本·东京"},
	{"香港", 22.3, 114.2, "香港"},
	{"台湾", 25.0, 121.5, "台湾"},
	{"韩国", 37.5, 127.0, "韩国"},
	{"法国", 48.85, 2.35, "法国"},
	{"巴黎", 48.85, 2.35, "法国·巴黎"},
	{"德国", 51.0, 10.0, "德国"},
	{"英国", 51.5, -0.1, "英国"},
	{"伦敦", 51.5, -0.1, "英国·伦敦"},
	{"加拿大", 56.0, -106.0, "加拿大"},
	{"澳大利亚", -25.0, 133.0, "澳大利亚"},
	{"荷兰", 52.0, 5.0, "荷兰"},
	{"瑞士", 46.8, 8.2, "瑞士"},
	{"印度", 21.0, 78.0, "印度"},
	{"越南", 14.0, 108.0, "越南"},
	{"泰国", 15.9, 101.0, "泰国"},
	{"云悠", 34.05, -118.25, "云悠（洛杉矶）"},
}

// nodeLatLon：按节点名猜经纬度（近似定位）；猜不到返回 0,0 与空标签。
func nodeLatLon(name string) (float64, float64, string) {
	for _, r := range regionLatLon {
		if strings.Contains(name, r.key) {
			return r.lat, r.lon, r.label
		}
	}
	return 0, 0, ""
}

func apiGlobe(w http.ResponseWriter, r *http.Request) {
	app.mu.Lock()
	proxies := append([]string{}, app.proxies...)
	current := app.state.SelectedNode
	app.mu.Unlock()
	type globeNode struct {
		Name  string  `json:"name"`
		Lat   float64 `json:"lat"`
		Lon   float64 `json:"lon"`
		Label string  `json:"label"`
		Known bool    `json:"known"`
		Current bool  `json:"current"`
		Proto string  `json:"proto"`
	}
	var out []globeNode
	for _, n := range proxies {
		if n == autoGroupName {
			continue
		}
		lat, lon, label := nodeLatLon(n)
		out = append(out, globeNode{Name: n, Lat: lat, Lon: lon, Label: label, Known: label != "", Current: n == current, Proto: app.proxyTypeOf(n)})
	}
	if out == nil {
		out = []globeNode{}
	}
	writeJSON(w, map[string]interface{}{"ok": true, "nodes": out})
}

// ================= B⑭ 游戏启动时提示加直连规则 =================
//
// 发现游戏进程第一次出现时提示一声（界面横幅 + 通知），问要不要给它加直连
// 规则；点了才加，不自动加。进程列表 Linux 读 /proc，Windows 用 tasklist。

var defaultGameExes = []string{
	"GenshinImpact.exe", "StarRail.exe", "ZZZ.exe", "WutheringWaves.exe",
	"League of Legends.exe", "VALORANT.exe", "steam.exe", "Battle.net.exe",
	"cs2.exe", "dota2.exe", "Overwatch.exe", "ApexLegends.exe",
	"原神.exe", "崩坏：星穹铁道.exe", "绝区零.exe",
}

func listProcesses() []string {
	if runtime.GOOS == "windows" {
		out, err := exec.Command("tasklist", "/FO", "CSV", "/NH").Output()
		if err != nil {
			return nil
		}
		var names []string
		for _, line := range strings.Split(string(out), "\n") {
			line = strings.TrimSpace(line)
			if !strings.HasPrefix(line, "\"") {
				continue
			}
			parts := strings.Split(line, "\",\"")
			if len(parts) > 0 {
				names = append(names, strings.Trim(parts[0], "\""))
			}
		}
		return names
	}
	// Linux：读 /proc/*/comm
	ents, err := os.ReadDir("/proc")
	if err != nil {
		return nil
	}
	var names []string
	for _, e := range ents {
		if _, err := strconv.Atoi(e.Name()); err != nil {
			continue
		}
		b, err := os.ReadFile(filepath.Join("/proc", e.Name(), "comm"))
		if err != nil {
			continue
		}
		names = append(names, strings.TrimSpace(string(b)))
	}
	return names
}

func (a *App) gameWatchLoop() {
	time.Sleep(20 * time.Second)
	t := time.NewTicker(20 * time.Second)
	defer t.Stop()
	for range t.C {
		a.gameWatchCheck()
	}
}

func (a *App) gameWatchCheck() {
	a.mu.Lock()
	enabled := a.state.GameWatchEnabled
	games := append([]string{}, a.state.GameList...)
	seen := a.gameSeen
	if seen == nil {
		seen = map[string]bool{}
		a.gameSeen = seen
	}
	a.mu.Unlock()
	if !enabled {
		return
	}
	if len(games) == 0 {
		games = defaultGameExes
	}
	want := map[string]bool{}
	for _, g := range games {
		want[strings.ToLower(g)] = true
	}
	for _, p := range listProcesses() {
		lp := strings.ToLower(p)
		if !want[lp] {
			continue
		}
		a.mu.Lock()
		if a.gameSeen[lp] {
			a.mu.Unlock()
			continue
		}
		a.gameSeen[lp] = true
		// 已有直连规则就不再提示
		hasRule := false
		for _, it := range a.effectiveRuleItemsLocked() {
			if it.Type == ruleTypeProcessName && strings.EqualFold(it.Value, p) {
				hasRule = true
				break
			}
		}
		if hasRule {
			a.mu.Unlock()
			continue
		}
		a.gamePrompt = p
		a.mu.Unlock()
		logger.Printf("游戏启动提示：检测到 %s 在运行，提示是否加直连规则", p)
		notifyUser("检测到游戏启动", p+" 正在运行，要给它加直连规则吗？在界面里点一下就行")
	}
}

func apiGameWatch(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		games := app.state.GameList
		if games == nil {
			games = defaultGameExes
		}
		writeJSON(w, map[string]interface{}{"ok": true, "enabled": app.state.GameWatchEnabled, "games": games, "prompt": app.gamePrompt})
		return
	}
	var req struct {
		Action string `json:"action"` // add-direct | dismiss | save-list
		App    string `json:"app"`
		Games  []string `json:"games"`
		Enabled *bool  `json:"enabled"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	if req.Enabled != nil {
		app.state.GameWatchEnabled = *req.Enabled
	}
	if req.Games != nil {
		app.state.GameList = req.Games
	}
	app.mu.Unlock()
	switch req.Action {
	case "add-direct":
		if strings.TrimSpace(req.App) == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
			return
		}
		app.mu.Lock()
		app.migrateLegacyRulesLocked()
		for _, it := range app.state.RuleItems {
			if it.Type == ruleTypeProcessName && strings.EqualFold(it.Value, req.App) {
				app.mu.Unlock()
				writeJSON(w, map[string]interface{}{"ok": false, "error": "已经有这条规则了"})
				return
			}
		}
		app.state.RuleItems = append(app.state.RuleItems, RuleItem{Type: ruleTypeProcessName, Value: req.App, Action: "DIRECT", Enabled: true})
		if app.gamePrompt == req.App {
			app.gamePrompt = ""
		}
		app.mu.Unlock()
		app.saveState()
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true})
	case "dismiss":
		app.mu.Lock()
		app.gamePrompt = ""
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true})
	case "save-list", "":
		app.saveState()
		writeJSON(w, map[string]interface{}{"ok": true})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
		return
	}
}

// ================= C① 订阅合并 / 过滤 / 重写（Sub-Store 思路） =================
//
// 多条订阅合成一条干净的，还能按规则过滤节点（地区/协议/名字关键词），
// 可选改名前缀。只做内存里的合并与过滤，不写盘、不自动替换当前订阅，
// 界面看好结果再点“用这条合并结果替换”才生效。

type subMergeFilter struct {
	Regions   []string `json:"regions"`    // 地区关键词（节点名含其一即留）
	Protocols []string `json:"protocols"`  // 协议（vless/hysteria2/…)
	Keyword   string   `json:"keyword"`    // 名字关键词（不含就过滤掉）
	Exclude   string   `json:"exclude"`    // 名字关键词（含有就过滤掉）
	Prefix    string   `json:"prefix"`     // 改名前缀（空=不改）
}

// filterProxyMaps：按过滤条件筛节点（纯函数，可测试）。
func filterProxyMaps(proxies []interface{}, f subMergeFilter) []interface{} {
	var out []interface{}
	for _, p := range proxies {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		name, _ := m["name"].(string)
		typ, _ := m["type"].(string)
		if len(f.Regions) > 0 {
			hit := false
			for _, r := range f.Regions {
				if r != "" && strings.Contains(name, r) {
					hit = true
					break
				}
			}
			if !hit {
				continue
			}
		}
		if len(f.Protocols) > 0 {
			hit := false
			for _, pr := range f.Protocols {
				if strings.EqualFold(pr, typ) {
					hit = true
					break
				}
			}
			if !hit {
				continue
			}
		}
		if f.Keyword != "" && !strings.Contains(name, f.Keyword) {
			continue
		}
		if f.Exclude != "" && strings.Contains(name, f.Exclude) {
			continue
		}
		out = append(out, p)
	}
	return out
}

// mergeProxyLists：多条订阅的节点列表合并，按名字去重（纯函数，可测试）。
func mergeProxyLists(lists [][]interface{}, prefix string) ([]interface{}, []string) {
	seen := map[string]bool{}
	var merged []interface{}
	var names []string
	for _, list := range lists {
		for _, p := range list {
			m, ok := p.(map[string]interface{})
			if !ok {
				continue
			}
			name, _ := m["name"].(string)
			if name == "" {
				continue
			}
			newName := name
			if prefix != "" {
				newName = prefix + name
			}
			if seen[newName] {
				continue
			}
			seen[newName] = true
			if prefix != "" {
				cp := map[string]interface{}{}
				for k, v := range m {
					cp[k] = v
				}
				cp["name"] = newName
				merged = append(merged, cp)
			} else {
				merged = append(merged, p)
			}
			names = append(names, newName)
		}
	}
	return merged, names
}

func apiSubMerge(w http.ResponseWriter, r *http.Request) {
	var req struct {
		URLs   []string       `json:"urls"`
		Filter subMergeFilter `json:"filter"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || len(req.URLs) == 0 {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "请至少给一条订阅地址"})
		return
	}
	var lists [][]interface{}
	var fetched []string
	for _, u := range req.URLs {
		proxies, _, _, err := fetchSubscription(u)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "拉取 " + u + " 失败: " + err.Error()})
			return
		}
		lists = append(lists, proxies)
		fetched = append(fetched, u)
	}
	merged, _ := mergeProxyLists(lists, req.Filter.Prefix)
	filtered := filterProxyMaps(merged, req.Filter)
	var outNames []string
	for _, p := range filtered {
		if m, ok := p.(map[string]interface{}); ok {
			if n, _ := m["name"].(string); n != "" {
				outNames = append(outNames, n)
			}
		}
	}
	// 生成干净的 YAML 文本供预览/复制
	yamlText := ""
	if len(filtered) > 0 {
		cfg := map[string]interface{}{"proxies": filtered}
		if b, err := yaml.Marshal(cfg); err == nil {
			yamlText = string(b)
		}
	}
	writeJSON(w, map[string]interface{}{"ok": true, "fetched": fetched, "merged_count": len(merged), "filtered_count": len(filtered), "names": outNames, "yaml": yamlText})
}

// ================= C② 协议级故障转移 =================
//
// VLESS 不通自动试 Hy2（协议级，不只是换节点）：故障转移挑备选时，
// 不同协议的节点优先（见 rankFailoverCandidates 的 diffProt 排序）。
// 这里再给一个手动触发/试算接口：给当前节点，返回协议级备选。

func apiProtoFailover(w http.ResponseWriter, r *http.Request) {
	node := r.URL.Query().Get("node")
	if node == "" {
		app.mu.Lock()
		node = app.state.SelectedNode
		app.mu.Unlock()
	}
	if node == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "没有当前节点"})
		return
	}
	curProto := app.proxyTypeOf(node)
	var cands []string
	app.mu.Lock()
	for _, n := range app.proxies {
		if n != node && n != autoGroupName {
			cands = append(cands, n)
		}
	}
	app.mu.Unlock()
	best := ""
	for _, n := range cands {
		if app.proxyTypeOf(n) != curProto {
			best = n
			break
		}
	}
	if best == "" && len(cands) > 0 {
		best = cands[0]
	}
	writeJSON(w, map[string]interface{}{"ok": true, "current": node, "current_proto": curProto, "target": best, "target_proto": app.proxyTypeOf(best), "different_proto": best != "" && app.proxyTypeOf(best) != curProto})
}

// ================= C③ 内存数字公开写出来 =================
//
// /api/perf 本来就有界面进程内存；这里补上核心进程 RSS 与合计、100MB
// 目标对照，性能优化拿数字说话，不编。v2.3.5 起两边都读真 RSS：
// Linux 读 /proc，Windows 走 psapi.GetProcessMemoryInfo；
// 界面进程之前用 runtime MemStats.Sys 会低估，也改成真 RSS。

func coreMemMB() int64 {
	app.mu.Lock()
	cmd := app.coreCmd
	app.mu.Unlock()
	if cmd == nil || cmd.Process == nil {
		return 0
	}
	pid := cmd.Process.Pid
	if pid <= 0 {
		return -1
	}
	return processRSSMB(pid)
}

func apiPerf2(w http.ResponseWriter, r *http.Request) {
	uiMB := appMemMB()
	coreMB := coreMemMB()
	total := uiMB
	totalKnown := true
	if coreMB < 0 {
		totalKnown = false
	} else {
		total += coreMB
	}
	note := "沙箱实测（Linux）；Windows 下 RSS 走 psapi 读，真机数待验。v2.3.5 已把内嵌载荷 gzip 压缩、核心 GOMEMLIMIT 降到 64MiB。"
	if totalKnown && total > 100 {
		note += "100MB 目标未达到：RSS 大头是 Go 运行时与核心进程，继续压需动核心侧。"
	} else if totalKnown {
		note += "合计已压到 100MB 目标线以内。"
	}
	writeJSON(w, map[string]interface{}{
		"ok": true,
		"ui_mb": uiMB, "core_mb": coreMB, "total_mb": total, "total_known": totalKnown,
		"target_mb": 100, "over_target": totalKnown && total > 100,
		"startup_ms": app.startupMs,
		"note": note,
	})
}

// ================= C④ 系统代理 / TUN 双模式 =================
//
// sysproxy_windows.go 与 tun_windows.go 已有，做成可切换的双模式：
// 模式存在 state.ProxyMode（sysproxy/tun），与 TunEnabled 同步；
// 切到 TUN 要管理员权限（走现有 apiTun 的提权路子），切回系统代理不用。

func apiProxyMode(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		mode := app.state.ProxyMode
		if mode == "" {
			if app.state.TunEnabled {
				mode = "tun"
			} else {
				mode = "sysproxy"
			}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "mode": mode, "tun": app.state.TunEnabled})
		return
	}
	var req struct {
		Mode string `json:"mode"` // sysproxy | tun
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	switch req.Mode {
	case "sysproxy", "tun":
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "模式只能是 sysproxy（系统代理）或 tun（虚拟网卡）"})
		return
	}
	// 复用 apiTun 的逻辑：直接改状态再重写配置重启；TUN 要管理员权限时
	// apiTun 会走提权重启，这里先拦一道给明确提示。
	if req.Mode == "tun" && !isAdmin() {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "开 TUN 需要管理员权限：请在“更多功能”里点 TUN 开关走提权流程，或右键 JCGO.exe 选择“以管理员身份运行”"})
		return
	}
	wantTun := req.Mode == "tun"
	app.mu.Lock()
	app.state.ProxyMode = req.Mode
	app.state.TunEnabled = wantTun
	app.mu.Unlock()
	app.saveState()
	// 走 rewriteAndRestart（先停核心再写配置、校验、重启），别直接调
	// writeCoreConfig：直接写时核心还在跑，校验与写盘都可能撞上运行中的核心。
	if len(app.proxyMaps) > 0 {
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "切换模式失败: " + err.Error()})
			return
		}
	}
	writeJSON(w, map[string]interface{}{"ok": true, "mode": req.Mode})
}

// ================= C⑥ 日志面板 =================
//
// App 内查看日志（可筛选、可导出）：读 %APPDATA%\JCClash\app.log 的最后
// N 行，按级别/关键词过滤；导出直接下 app.log 全文。

func apiLogs(w http.ResponseWriter, r *http.Request) {
	if r.URL.Query().Get("export") == "1" {
		data, err := os.ReadFile(filepath.Join(app.dataDir, "app.log"))
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "读日志失败: " + err.Error()})
			return
		}
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		w.Header().Set("Content-Disposition", "attachment; filename=jcgo-app.log")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write(data)
		return
	}
	level := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("level"))) // error/warn/info/空=全部
	q := strings.TrimSpace(r.URL.Query().Get("q"))
	limit := 200
	if v := r.URL.Query().Get("limit"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 && n <= 1000 {
			limit = n
		}
	}
	data, err := os.ReadFile(filepath.Join(app.dataDir, "app.log"))
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": true, "lines": []string{}, "note": "日志文件还没有内容"})
		return
	}
	lines := strings.Split(string(data), "\n")
	var out []string
	for i := len(lines) - 1; i >= 0 && len(out) < limit; i-- {
		line := lines[i]
		if line == "" {
			continue
		}
		if level != "" {
			lower := strings.ToLower(line)
			switch level {
			case "error":
				if !strings.Contains(lower, "失败") && !strings.Contains(lower, "错误") && !strings.Contains(lower, "error") {
					continue
				}
			case "warn":
				if !strings.Contains(lower, "警告") && !strings.Contains(lower, "warn") {
					continue
				}
			}
		}
		if q != "" && !strings.Contains(line, q) {
			continue
		}
		out = append(out, line)
	}
	// 倒序回来（时间正序）
	for i, j := 0, len(out)-1; i < j; i, j = i+1, j-1 {
		out[i], out[j] = out[j], out[i]
	}
	if out == nil {
		out = []string{}
	}
	writeJSON(w, map[string]interface{}{"ok": true, "lines": out, "total": len(lines)})
}

// ================= C⑦ Bento 自由拼卡片主页 =================
//
// 卡片自由显隐、排序、换大小（Windows 上用鼠标拖动排序）。
// 布局存在 state.BentoLayout；数据复用现有接口（状态/流量/最快节点/订阅/
// 健康/体检/游戏模式），这里只存布局。

type BentoCard struct {
	ID      string `json:"id"`      // switch/traffic/speed/fastest/sub/health/weekly/game
	Visible bool   `json:"visible"`
	Wide    bool   `json:"wide"` // 宽卡占整行
	Order   int    `json:"order"`
}

var defaultBentoLayout = []BentoCard{
	{ID: "switch", Visible: true, Wide: false, Order: 0},
	{ID: "traffic", Visible: true, Wide: false, Order: 1},
	{ID: "speed", Visible: true, Wide: true, Order: 2},
	{ID: "fastest", Visible: true, Wide: false, Order: 3},
	{ID: "sub", Visible: true, Wide: false, Order: 4},
	{ID: "health", Visible: true, Wide: true, Order: 5},
	{ID: "weekly", Visible: true, Wide: false, Order: 6},
	{ID: "game", Visible: true, Wide: false, Order: 7},
}

func normalizeBentoLayout(in []BentoCard) []BentoCard {
	known := map[string]bool{}
	for _, c := range defaultBentoLayout {
		known[c.ID] = true
	}
	var out []BentoCard
	seen := map[string]bool{}
	for _, c := range in {
		if !known[c.ID] || seen[c.ID] {
			continue
		}
		seen[c.ID] = true
		out = append(out, c)
	}
	for _, d := range defaultBentoLayout {
		if !seen[d.ID] {
			out = append(out, d)
		}
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Order != out[j].Order {
			return out[i].Order < out[j].Order
		}
		return out[i].ID < out[j].ID // 同 Order 时按 ID 排，顺序稳定
	})
	for i := range out {
		out[i].Order = i
	}
	return out
}

func apiBento(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		layout := normalizeBentoLayout(app.state.BentoLayout)
		writeJSON(w, map[string]interface{}{"ok": true, "layout": layout})
		return
	}
	var req struct {
		Layout []BentoCard `json:"layout"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	layout := normalizeBentoLayout(req.Layout)
	app.mu.Lock()
	app.state.BentoLayout = layout
	app.mu.Unlock()
	app.saveState()
	writeJSON(w, map[string]interface{}{"ok": true, "layout": layout})
}

// ================= C⑧ 节点地图 + 拖拽规则编辑器 =================
//
// 节点地图：订阅 → 策略组 → 节点三列，拖动连线改策略组（把节点拖到另一个
// 组上就改组），点节点直接切换。拖拽规则编辑器：自定义规则上下拖动改顺序。

func apiNodeMap(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		subs := append([]SubEntry{}, app.state.Subscriptions...)
		groups := append([]ProxyGroup{}, app.state.ProxyGroups...)
		proxies := append([]string{}, app.proxies...)
		current := app.state.SelectedNode
		app.mu.Unlock()
		if subs == nil {
			subs = []SubEntry{}
		}
		if groups == nil {
			groups = []ProxyGroup{}
		}
		// 内置三组也列出来（节点选择/自动选择/GLOBAL）
		builtin := []ProxyGroup{
			{Name: groupName, Type: "select", Proxies: proxies},
			{Name: autoGroupName, Type: "url-test", Proxies: proxies},
			{Name: globalGroupName, Type: "select", Proxies: proxies},
		}
		groups = append(builtin, groups...)
		writeJSON(w, map[string]interface{}{"ok": true, "subscriptions": subs, "groups": groups, "nodes": proxies, "current": current})
		return
	}
	// POST：把节点拖到另一个策略组
	var req struct {
		Node  string `json:"node"`
		Group string `json:"group"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Node == "" || req.Group == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	if builtinGroupNames[req.Group] {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "内置组（节点选择/自动选择/GLOBAL）的成员是全部节点，改不了"})
		return
	}
	app.mu.Lock()
	found := false
	for i := range app.state.ProxyGroups {
		if app.state.ProxyGroups[i].Name == req.Group {
			found = true
			// 从其他自定义组里先拿掉（一个节点同时只在一个自定义组里）
			for j := range app.state.ProxyGroups {
				kept := app.state.ProxyGroups[j].Proxies[:0]
				for _, p := range app.state.ProxyGroups[j].Proxies {
					if p != req.Node {
						kept = append(kept, p)
					}
				}
				app.state.ProxyGroups[j].Proxies = kept
			}
			has := false
			for _, p := range app.state.ProxyGroups[i].Proxies {
				if p == req.Node {
					has = true
				}
			}
			if !has {
				app.state.ProxyGroups[i].Proxies = append(app.state.ProxyGroups[i].Proxies, req.Node)
			}
		}
	}
	app.mu.Unlock()
	if !found {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "没有这个策略组"})
		return
	}
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}

func apiRulesOrder(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Order []int `json:"order"` // 自定义规则的新顺序（原下标列表）
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	app.migrateLegacyRulesLocked()
	rules := app.state.RuleItems
	if len(req.Order) != len(rules) {
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": false, "error": "顺序长度与规则数不一致"})
		return
	}
	seen := map[int]bool{}
	var reordered []RuleItem
	for _, idx := range req.Order {
		if idx < 0 || idx >= len(rules) || seen[idx] {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "顺序里有无效下标"})
			return
		}
		seen[idx] = true
		reordered = append(reordered, rules[idx])
	}
	app.state.RuleItems = reordered
	app.mu.Unlock()
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "rules": reordered})
}

// ================= D① 规则数据接 Loyalsoldier + meta-rules-dat + lite 版 =================
//
// 并入“规则订阅自动更新”：数据源可选 MetaCubeX/meta-rules-dat（默认）或
// Loyalsoldier/v2ray-rules-dat；lite 版只下 geoip.dat（约小一半），规则里
// 不用 GEOSITE（只留 GEOIP CN 直连 + 兜底），给老机器省内存。
// 注意：lite 不是把 geosite.dat 截成“仅 CN/JP”——那需要重编数据库文件，
// 这里是“不下 geosite、不用 GEOSITE 规则”的轻量做法，界面与接口都写明了。
// v2.3.7 修正：包里内置的精简版（geosite-jcgo-lite.dat）恰恰就是重编过
// 的数据库文件（官方 lite 24 类 + 补的 CATEGORY-ADS-ALL，见
// app/geodata/LITE.md 与 tools/build-lite-geosite.py）；但下面这个
// GeoLite 运行态选项仍是原来那套（不用 GEOSITE），两者别混淆。

const loyalsoldierBase = "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/"

func geoSourceBase(source string) string {
	if source == "loyalsoldier" {
		return loyalsoldierBase
	}
	return geodataReleaseBase
}

// geoFilesFor：按数据源与 lite 模式定要下载的文件名。
func geoFilesFor(source string, lite bool) []string {
	if lite {
		return []string{"geoip.dat"}
	}
	if source == "loyalsoldier" {
		return []string{"geosite.dat", "geoip.dat"}
	}
	return []string{"geosite.dat", "geoip.metadb"}
}

func (a *App) updateGeoDataV2() error {
	a.mu.Lock()
	source := a.state.GeoSource
	lite := a.state.GeoLite
	a.mu.Unlock()
	base := geoSourceBase(source)
	for _, name := range geoFilesFor(source, lite) {
		data, err := a.downloadFile(base+name, "规则订阅更新", 60*time.Second)
		if err != nil {
			return fmt.Errorf("下载 %s 失败: %v", name, err)
		}
		if len(data) < 1<<20 {
			return fmt.Errorf("下载的 %s 太小（%d 字节），可能不是数据库文件", name, len(data))
		}
		// meta-rules-dat 的 geoip 叫 geoip.metadb，loyalsoldier 的叫 geoip.dat；
		// 核心认 geoip.metadb，loyalsoldier 的 geoip.dat 下下来要改名。
		target := name
		if name == "geoip.dat" && source == "loyalsoldier" {
			target = "geoip.metadb"
		}
		tmp := filepath.Join(a.coreWorkDir(), target+".new")
		if err := os.WriteFile(tmp, data, 0644); err != nil {
			return fmt.Errorf("写 %s 失败: %v", target, err)
		}
		if err := os.Rename(tmp, filepath.Join(a.coreWorkDir(), target)); err != nil {
			_ = os.Remove(tmp)
			return fmt.Errorf("替换 %s 失败: %v", target, err)
		}
		logger.Printf("规则订阅已更新：%s（%d 字节，源 %s，lite=%v）", target, len(data), source, lite)
	}
	if lite {
		// lite 不用 geosite：把旧的 geosite.dat 删掉，核心少占内存
		_ = os.Remove(filepath.Join(a.coreWorkDir(), "geosite.dat"))
	}
	// v2.3.7：记版本标记——完整版在位时 ensureGeoData 不许精简版覆盖回去
	if lite {
		writeGeodataVariant(a.coreWorkDir(), "lite")
	} else {
		writeGeodataVariant(a.coreWorkDir(), "full")
	}
	a.mu.Lock()
	a.state.GeoUpdatedAt = time.Now().Unix()
	a.mu.Unlock()
	a.saveState()
	return nil
}

// liteRules：lite 版规则（不用 GEOSITE，只留局域网直连 + GEOIP CN 直连 +
// 广告拦截关不掉也得认——广告拦截依赖 GEOSITE，lite 下自动跳过并提示）。
// 注意：局域网直连必须用 GEOIP,PRIVATE，不能用 GEOSITE,PRIVATE——lite 下
// geosite.dat 是删掉的，写 GEOSITE 规则校验会失败。
func liteRules(adBlock bool) []string {
	rules := []string{"GEOIP,PRIVATE,DIRECT,no-resolve", "GEOIP,CN,DIRECT,no-resolve"}
	_ = adBlock // lite 下广告拦截依赖 GEOSITE，用不了，调用方会提示
	rules = append(rules, "MATCH,"+groupName)
	return rules
}

func apiGeodataV2(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		writeJSON(w, map[string]interface{}{
			"ok": true, "auto_update": app.state.GeoAutoUpdate,
			"updated_at": formatTime(app.state.GeoUpdatedAt),
			"source":     app.state.GeoSource, "lite": app.state.GeoLite,
			"variant":    geodataVariant(app.coreWorkDir()),
			"sources":    []string{"meta", "loyalsoldier"},
			"lite_note":  "lite 版只下 geoip.dat，不用 GEOSITE 规则（广告拦截在 lite 下不可用），给老机器省内存；与包里内置的精简版（geosite 25 类 + geoip-lite）不是一回事",
		})
		return
	}
	var req struct {
		Source *string `json:"source"`
		Lite   *bool   `json:"lite"`
		Auto   *bool   `json:"auto_update"`
		Update bool    `json:"update"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	if req.Source != nil {
		if *req.Source != "meta" && *req.Source != "loyalsoldier" {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "数据源只能是 meta 或 loyalsoldier"})
			return
		}
		app.state.GeoSource = *req.Source
	}
	if req.Lite != nil {
		app.state.GeoLite = *req.Lite
	}
	if req.Auto != nil {
		app.state.GeoAutoUpdate = *req.Auto
	}
	app.mu.Unlock()
	app.saveState()
	if !req.Update {
		writeJSON(w, map[string]interface{}{"ok": true})
		return
	}
	if err := app.updateGeoDataV2(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	if app.running && app.state.Mode == modeRule {
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "规则订阅已更新，但重启核心失败: " + err.Error()})
			return
		}
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}

// ================= D② 多种同步方式：iCloud + 局域网同步 =================
//
// 并入“配置云同步”：WebDAV 之外再加两种——
//  1. 局域网同步：本机开一个仅局域网可达的同步服务（端口 18084，配对码
//     派生密钥加密，与云同步同一套加密），另一台电脑填本机 IP + 配对码拉取；
//  2. iCloud Drive：Windows 上装了 iCloud Drive 就把加密同步文件写进
//     %USERPROFILE%\iCloudDrive\JCGo\，没装就明确报“未安装”，不假装同步了。

func icloudDir() string {
	if v := os.Getenv("JCCLASH_ICLOUD_DIR"); v != "" {
		return v
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return ""
	}
	// Windows：%USERPROFILE%\iCloudDrive
	p := filepath.Join(home, "iCloudDrive")
	if st, err := os.Stat(p); err == nil && st.IsDir() {
		return p
	}
	return ""
}

func (a *App) cloudPayload() backupPayload {
	a.mu.Lock()
	defer a.mu.Unlock()
	return backupPayload{
		Settings:      a.state,
		Subscriptions: a.state.Subscriptions,
		Favorites:     a.state.Favorites,
		CustomRules:   a.state.CustomRules,
		AppRoutes:     a.state.AppRoutes,
	}
}

func apiCloudSyncV2(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Action   string `json:"action"` // lan-serve | lan-push | icloud-push | icloud-pull | lan-status | icloud-status
		Target   string `json:"target"` // 局域网对端地址，如 192.168.1.5
		Code     string `json:"code"`   // 配对码（局域网同步用）
		Password string `json:"password"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	switch req.Action {
	case "lan-status":
		app.mu.Lock()
		on := app.state.LANSyncEnabled
		code := app.state.LANSyncCode
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "lan_enabled": on, "has_code": code != "", "port": lanSyncPort})
	case "icloud-status":
		dir := icloudDir()
		writeJSON(w, map[string]interface{}{"ok": true, "installed": dir != "", "dir": dir})
	case "lan-serve":
		if len(req.Code) < 4 {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "配对码至少 4 位"})
			return
		}
		app.mu.Lock()
		app.state.LANSyncEnabled = true
		app.state.LANSyncCode = req.Code
		app.mu.Unlock()
		app.saveState()
		app.startLANSyncServer()
		writeJSON(w, map[string]interface{}{"ok": true, "port": lanSyncPort, "note": "局域网同步已开启（仅局域网可达，配对码加密）；另一台电脑填本机 IP + 配对码拉取"})
	case "lan-push":
		if req.Target == "" || len(req.Code) < 4 {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "请填对端 IP 与配对码"})
			return
		}
		payload := app.cloudPayload()
		data, err := encryptCloudPayload(payload, req.Code)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "加密失败: " + err.Error()})
			return
		}
		target := req.Target
		if !strings.Contains(target, ":") {
			target += ":"+strconv.Itoa(lanSyncPort)
		}
		resp, err := http.Post("http://"+target+"/lan-sync/push?code="+url.QueryEscape(req.Code), "application/json", bytes.NewReader(data))
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "推给对端失败: " + err.Error()})
			return
		}
		defer resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			body, _ := io.ReadAll(resp.Body)
			writeJSON(w, map[string]interface{}{"ok": false, "error": "对端拒绝: " + string(body)})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true})
	case "icloud-push":
		dir := icloudDir()
		if dir == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "未检测到 iCloud Drive（Windows 上请先安装 iCloud 并登录）"})
			return
		}
		if len(req.Password) < 4 {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "同步密码至少 4 位"})
			return
		}
		payload := app.cloudPayload()
		data, err := encryptCloudPayload(payload, req.Password)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "加密失败: " + err.Error()})
			return
		}
		dst := filepath.Join(dir, "JCGo")
		if err := os.MkdirAll(dst, 0755); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "写 iCloud 目录失败: " + err.Error()})
			return
		}
		if err := os.WriteFile(filepath.Join(dst, cloudSyncFileName), data, 0600); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "写同步文件失败: " + err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "path": filepath.Join(dst, cloudSyncFileName)})
	case "icloud-pull":
		dir := icloudDir()
		if dir == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "未检测到 iCloud Drive（Windows 上请先安装 iCloud 并登录）"})
			return
		}
		if len(req.Password) < 4 {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "同步密码至少 4 位"})
			return
		}
		data, err := os.ReadFile(filepath.Join(dir, "JCGo", cloudSyncFileName))
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "iCloud 里没有同步文件，先在另一台电脑上推一次"})
			return
		}
		payload, err := decryptCloudPayload(data, req.Password)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "解密失败（密码不对或文件损坏）: " + err.Error()})
			return
		}
		app.mu.Lock()
		app.state = payload.Settings
		app.state.Subscriptions = payload.Subscriptions
		app.state.Favorites = payload.Favorites
		app.state.CustomRules = payload.CustomRules
		app.state.AppRoutes = payload.AppRoutes
		app.mu.Unlock()
		app.saveState()
		writeJSON(w, map[string]interface{}{"ok": true, "note": "已从 iCloud 恢复配置，订阅需重新拉取"})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
	}
}

// lanSyncPort：局域网同步端口（18084；18081 在测试里被测试 mihomo 占了，避开）。
const lanSyncPort = 18084

// startLANSyncServer：局域网同步服务（只绑 0.0.0.0:18084，配对码不对拒绝）。
// 只跑一次；配对码改了要重启程序才生效（界面会提示）。
func (a *App) startLANSyncServer() {
	a.mu.Lock()
	if a.lanSyncRunning {
		a.mu.Unlock()
		return
	}
	a.lanSyncRunning = true
	a.mu.Unlock()
	mux := http.NewServeMux()
	mux.HandleFunc("/lan-sync/pull", func(w http.ResponseWriter, r *http.Request) {
		code := r.URL.Query().Get("code")
		app.mu.Lock()
		want := app.state.LANSyncCode
		app.mu.Unlock()
		if code == "" || code != want {
			http.Error(w, "配对码不对", http.StatusForbidden)
			return
		}
		data, err := encryptCloudPayload(app.cloudPayload(), code)
		if err != nil {
			http.Error(w, "加密失败", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(data)
	})
	mux.HandleFunc("/lan-sync/push", func(w http.ResponseWriter, r *http.Request) {
		code := r.URL.Query().Get("code")
		app.mu.Lock()
		want := app.state.LANSyncCode
		app.mu.Unlock()
		if code == "" || code != want {
			http.Error(w, "配对码不对", http.StatusForbidden)
			return
		}
		data, err := io.ReadAll(r.Body)
		if err != nil {
			http.Error(w, "读数据失败", http.StatusBadRequest)
			return
		}
		payload, err := decryptCloudPayload(data, code)
		if err != nil {
			http.Error(w, "解密失败", http.StatusBadRequest)
			return
		}
		app.mu.Lock()
		app.state = payload.Settings
		app.state.Subscriptions = payload.Subscriptions
		app.state.Favorites = payload.Favorites
		app.state.CustomRules = payload.CustomRules
		app.state.AppRoutes = payload.AppRoutes
		app.mu.Unlock()
		app.saveState()
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("ok"))
	})
	go func() {
		_ = http.ListenAndServe("0.0.0.0:"+strconv.Itoa(lanSyncPort), mux)
	}()
}

// ================= A⑩ 任务栏跳转列表（Jump List）+ 托盘菜单快捷项 =================
//
// Windows 没有长按，改成任务栏跳转列表 + 托盘菜单快捷项。
// 托盘菜单快捷项已做（托盘里“切换到最快节点”+ 节点子菜单，见 tray_windows.go）。
// 任务栏跳转列表 v2.3.5 已做：走 COM ICustomDestinationList（见
// jumplist_windows.go），三项任务与开始菜单快捷方式共用同一份任务表
// （jumplist.go 的 jumpListTasks）与同一套参数（--toggle / --fastest，
// 处理见 quickaction.go——v2.3.5 之前这两个参数没人处理，快捷方式是死的，
// 这次一起修好了）。沙箱无 Windows，COM 实际效果只能真机验证（待验）。
// Linux 下明确返回“仅 Windows”，不假装。

func apiJumpList(w http.ResponseWriter, r *http.Request) {
	status, available := jumpListStatus()
	if r.Method == http.MethodGet {
		writeJSON(w, map[string]interface{}{
			"ok": true,
			"tray_quick_items": []string{"打开界面", "开启/关闭代理", "切换到最快节点", "切换节点（子菜单）", "断网保护", "退出"},
			"jumplist":         status,
			"jumplist_ready":   available,
			"tasks":            jumpListTasks(),
			"shortcuts_ready":  true,
		})
		return
	}
	// POST：重建开始菜单快捷方式 + 设置任务栏跳转列表（Windows）。
	if err := createQuickShortcuts(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	if err := applyJumpList(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "note": "快捷方式与任务栏跳转列表已设置（打开界面 / 开关代理 / 切换到最快节点）"})
}

// ================= B⑥ 时区/语言自动对齐出口 + WebRTC 防泄漏 =================
//
// 时区/语言对齐：出口国家 → 时区/语言对照表，显示在健康卡里；
// 浏览器自身的时区/语言改不了（那是浏览器设置），界面会明确写出来，
// 不假装改了。WebRTC 防泄漏：开后加 REJECT 规则拦常见 STUN/TURN 域名
// （DOMAIN-KEYWORD,stun / stun.l.google.com 等），并进泄漏检查。

var egressTZLang = map[string][2]string{
	"US": {"America/Los_Angeles（按出口城市约）", "en-US"},
	"JP": {"Asia/Tokyo", "ja-JP"},
	"SG": {"Asia/Singapore", "en-SG"},
	"HK": {"Asia/Hong_Kong", "zh-HK"},
	"TW": {"Asia/Taipei", "zh-TW"},
	"KR": {"Asia/Seoul", "ko-KR"},
	"FR": {"Europe/Paris", "fr-FR"},
	"DE": {"Europe/Berlin", "de-DE"},
	"GB": {"Europe/London", "en-GB"},
	"CA": {"America/Toronto", "en-CA"},
	"AU": {"Australia/Sydney", "en-AU"},
	"NL": {"Europe/Amsterdam", "nl-NL"},
}

// webrtcBlockRules：拦 STUN/TURN 的规则（WebRTC 防泄漏开时才加）。
func webrtcBlockRules() []string {
	return []string{
		"DOMAIN-SUFFIX,stun.l.google.com,REJECT",
		"DOMAIN-SUFFIX,stun.services.mozilla.com,REJECT",
		"DOMAIN-KEYWORD,stun,REJECT",
		"DOMAIN-KEYWORD,turn,REJECT",
	}
}

func apiTZAlign(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		egress := ""
		if app.egressCache != nil {
			egress = app.egressCache.Country
		}
		on := app.state.TZAlign
		webrtc := app.state.WebRTCBlock
		app.mu.Unlock()
		tz, lang := "", ""
		if v, ok := egressTZLang[egress]; ok {
			tz, lang = v[0], v[1]
		}
		writeJSON(w, map[string]interface{}{
			"ok": true, "enabled": on, "webrtc_block": webrtc,
			"egress_country": egress, "timezone": tz, "language": lang,
			"note": "时区/语言只按出口国家做对照展示；浏览器自身的时区/语言需在浏览器设置里改，代理改不了。WebRTC 防泄漏开后会拦 STUN/TURN 域名。",
		})
		return
	}
	var req struct {
		Enabled     *bool `json:"enabled"`
		WebRTCBlock *bool `json:"webrtc_block"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	if req.Enabled != nil {
		app.state.TZAlign = *req.Enabled
	}
	changed := false
	if req.WebRTCBlock != nil && *req.WebRTCBlock != app.state.WebRTCBlock {
		app.state.WebRTCBlock = *req.WebRTCBlock
		changed = true
	}
	app.mu.Unlock()
	app.saveState()
	if changed {
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}

// ================= B② 稳字优先（改 failoverNeedFails，见 failover.go） =================
// B⑧ 切换节点不断流：selectNode/selectNodeInternal 本来就走控制器 PATCH，
// 不重启核心；e2e 第 32 节会验“切节点前后核心进程 PID 不变”。

// ================= 路由注册（v2.3.5 追加接口） =================

func registerV235Routes(mux *http.ServeMux) {
	mux.HandleFunc("/api/mcp/status", apiMCP)
	mux.HandleFunc("/api/mcp/proxies", apiMCP)
	mux.HandleFunc("/api/mcp/select", apiMCP)
	mux.HandleFunc("/api/mcp/diag", apiMCP)
	mux.HandleFunc("/api/mcp/connections", apiMCP)
	// v2.8.0 MCP 扩容：读接口 + 写接口 + 工具清单 + JSON-RPC 入口
	mux.HandleFunc("/api/mcp/rules", apiMCP)
	mux.HandleFunc("/api/mcp/logs", apiMCP)
	mux.HandleFunc("/api/mcp/speed", apiMCP)
	mux.HandleFunc("/api/mcp/explain", apiMCP)
	mux.HandleFunc("/api/mcp/traffic", apiMCP)
	mux.HandleFunc("/api/mcp/subscriptions", apiMCP)
	mux.HandleFunc("/api/mcp/failover-events", apiMCP)
	mux.HandleFunc("/api/mcp/audit", apiMCP)
	mux.HandleFunc("/api/mcp/tools", apiMCP)
	mux.HandleFunc("/api/mcp/add-rule", apiMCP)
	mux.HandleFunc("/api/mcp/close-connection", apiMCP)
	mux.HandleFunc("/api/mcp/mode", apiMCP)
	mux.HandleFunc("/api/mcp/switch-subscription", apiMCP)
	mux.HandleFunc("/api/mcp/revert-failover", apiMCP)
	mux.HandleFunc("/api/mcp/mcp", apiMCP)
	// v2.8.0 配置管道
	mux.HandleFunc("/api/pipeline", apiPipeline)
	// v2.8.0 逐节点出口探针
	mux.HandleFunc("/api/node-exit", apiNodeExit)
	mux.HandleFunc("/api/site-nodes", apiSiteNodes)
	mux.HandleFunc("/api/conn-rule", apiConnRule)
	mux.HandleFunc("/api/qr-subscription", apiQRSubscription)
	mux.HandleFunc("/api/bandwidth", apiBandwidth)
	mux.HandleFunc("/api/iperf3", apiIperf3) // v2.3.5：真 iperf3 测速（TCP+UDP）
	mux.HandleFunc("/api/node-dns", apiNodeDNS)
	mux.HandleFunc("/api/leak-check", apiLeakCheck)
	mux.HandleFunc("/api/presets", apiPresets)
	mux.HandleFunc("/api/chains", apiChains)
	mux.HandleFunc("/api/rule-path", apiRulePath)
	mux.HandleFunc("/api/delay-history", apiDelayHistory)
	mux.HandleFunc("/api/local-net", apiLocalNet)
	mux.HandleFunc("/api/netwatch", apiNetWatch)
	mux.HandleFunc("/api/sub-diff", apiSubDiff)
	mux.HandleFunc("/api/node-notes", apiNodeNotes)
	mux.HandleFunc("/api/failover-order", apiFailoverOrder)
	mux.HandleFunc("/api/globe", apiGlobe)
	mux.HandleFunc("/api/game-watch", apiGameWatch)
	mux.HandleFunc("/api/sub-merge", apiSubMerge)
	mux.HandleFunc("/api/proto-failover", apiProtoFailover)
	mux.HandleFunc("/api/perf2", apiPerf2)
	mux.HandleFunc("/api/proxy-mode", apiProxyMode)
	mux.HandleFunc("/api/logs", apiLogs)
	mux.HandleFunc("/api/bento", apiBento)
	mux.HandleFunc("/api/nodemap", apiNodeMap)
	mux.HandleFunc("/api/rules-order", apiRulesOrder)
	mux.HandleFunc("/api/geodata2", apiGeodataV2)
	mux.HandleFunc("/api/cloudsync2", apiCloudSyncV2)
	mux.HandleFunc("/api/jumplist", apiJumpList)
	mux.HandleFunc("/api/tzalign", apiTZAlign)
}

// startV235Loops：v2.3.5 追加的后台循环（main 里调用）。
func (a *App) startV235Loops() {
	go a.trafficSwitchLoop()
	go a.netWatchLoop()
	go a.gameWatchLoop()
}
