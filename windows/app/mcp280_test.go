// mcp280_test.go：v2.8.0 MCP 扩容的单测（工具清单、脱敏、Token 鉴权、
// 二次确认、审计）。不依赖真核心：写工具的“确认后执行”用无核心时
// 应有的行为断言（add_rule/switch_mode 在 proxyMaps 为空时直接成功；
// switch_node 确认后走到控制器调用，返回控制器错误而非二次确认）。
package main

import (
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestMCP280ToolList18(t *testing.T) {
	if len(mcpToolNames) != 18 {
		t.Fatalf("工具应为 18 个，实际 %d：%v", len(mcpToolNames), mcpToolNames)
	}
	for _, want := range []string{
		"get_status", "list_nodes", "switch_node", "run_diagnosis",
		"list_connections", "list_rules", "get_logs", "speed_test",
		"explain_rule", "traffic_stats", "list_subscriptions",
		"get_failover_events", "audit_log",
		"add_rule", "close_connection", "switch_mode",
		"switch_subscription", "revert_failover",
	} {
		found := false
		for _, n := range mcpToolNames {
			if n == want {
				found = true
				break
			}
		}
		if !found {
			t.Fatalf("工具清单缺 %s", want)
		}
	}
	// 旧 4 个工具仍在（不回退 v2.7.5 之前的功能）。
	for _, want := range []string{"get_status", "list_nodes", "switch_node", "run_diagnosis"} {
		if !strings.Contains(strings.Join(mcpToolNames, ","), want) {
			t.Fatalf("旧工具 %s 丢了", want)
		}
	}
}

func TestMCP280Redact(t *testing.T) {
	v := map[string]interface{}{
		"password":         "secret123",
		"uuid":             "11111111-2222-3333-4444-555555555555",
		"secret":           "ctl-secret",
		"subscription_url": "https://example.com/sub?token=abc",
		"name":             "节点A",
		"nested": map[string]interface{}{
			"private-key": "-----BEGIN PRIVATE KEY-----",
			"port":        443,
		},
	}
	out := redactMCPValue(v)
	m, ok := out.(map[string]interface{})
	if !ok {
		t.Fatalf("脱敏后应仍是 map，实际 %T", out)
	}
	for _, k := range []string{"password", "uuid", "secret", "subscription_url"} {
		if m[k] != "***" {
			t.Fatalf("敏感键 %s 应打成 ***，实际 %v", k, m[k])
		}
	}
	if m["name"] != "节点A" {
		t.Fatalf("普通字段不应动，实际 %v", m["name"])
	}
	nested, ok := m["nested"].(map[string]interface{})
	if !ok || nested["private-key"] != "***" || nested["port"] != 443 {
		t.Fatalf("嵌套脱敏不对：%v", m["nested"])
	}
	// map 版也脱敏（writeMCPJSON 内部就是这条路）。
	red := redactMCPValue(map[string]interface{}{"password": "x", "node": "A"})
	rm, _ := red.(map[string]interface{})
	if rm["password"] != "***" || rm["node"] != "A" {
		t.Fatalf("map 脱敏不对：%v", rm)
	}
}

func TestMCP280TokenOK(t *testing.T) {
	// 没开 Token 鉴权：放行。
	a := &App{state: AppState{MCPEnabled: true, MCPTokenEnabled: false}}
	defer setTestApp(t, a)()
	req := httptest.NewRequest("GET", "/api/mcp/status", nil)
	if !mcpTokenOK(req) {
		t.Fatal("Token 鉴权没开时应放行")
	}
	// 开了鉴权：正确 Bearer 通过。
	a.state.MCPTokenEnabled = true
	a.state.MCPToken = "tok-abc123"
	req = httptest.NewRequest("GET", "/api/mcp/status", nil)
	req.Header.Set("Authorization", "Bearer tok-abc123")
	if !mcpTokenOK(req) {
		t.Fatal("正确 Bearer 应通过")
	}
	// 错误 Bearer 拒绝。
	req = httptest.NewRequest("GET", "/api/mcp/status", nil)
	req.Header.Set("Authorization", "Bearer wrong")
	if mcpTokenOK(req) {
		t.Fatal("错误 Bearer 应拒绝")
	}
	// ?token= 也行。
	req = httptest.NewRequest("GET", "/api/mcp/status?token=tok-abc123", nil)
	if !mcpTokenOK(req) {
		t.Fatal("正确 ?token= 应通过")
	}
	// 服务端 token 为空时拒绝（不让空 token 绕过）。
	a.state.MCPToken = ""
	req = httptest.NewRequest("GET", "/api/mcp/status", nil)
	req.Header.Set("Authorization", "Bearer ")
	if mcpTokenOK(req) {
		t.Fatal("服务端 token 为空时应拒绝")
	}
	// token 生成：32 位十六进制。
	tok := generateMCPToken()
	if len(tok) != 32 {
		t.Fatalf("生成 token 应为 32 位，实际 %d 位：%s", len(tok), tok)
	}
	for _, c := range tok {
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f') {
			t.Fatalf("生成 token 应为十六进制，实际 %s", tok)
		}
	}
}

func TestMCP280TokenGateHTTP(t *testing.T) {
	a := &App{state: AppState{MCPEnabled: true, MCPTokenEnabled: true, MCPToken: "tok-abc123"}}
	defer setTestApp(t, a)()
	// 没带 token：401。
	req := httptest.NewRequest("GET", "/api/mcp/status", nil)
	req.RemoteAddr = "127.0.0.1:12345"
	rec := httptest.NewRecorder()
	apiMCP(rec, req)
	if rec.Code != 401 || !strings.Contains(rec.Body.String(), "MCP token 未通过") {
		t.Fatalf("没带 token 应 401，实际 %d：%s", rec.Code, rec.Body.String())
	}
	// 带对 token：放行（返回状态 JSON）。
	req = httptest.NewRequest("GET", "/api/mcp/status", nil)
	req.RemoteAddr = "127.0.0.1:12345"
	req.Header.Set("Authorization", "Bearer tok-abc123")
	rec = httptest.NewRecorder()
	apiMCP(rec, req)
	if rec.Code == 401 {
		t.Fatalf("带对 token 不应 401：%s", rec.Body.String())
	}
}

func TestMCP280WriteConfirm(t *testing.T) {
	a := &App{state: AppState{MCPEnabled: true, SelectedNode: "节点A"}, proxies: []string{"节点A", "节点B"}}
	defer setTestApp(t, a)()
	// 不带 confirmed：只返回影响说明，不执行。
	rec := postJSON(t, apiMCP, "/api/mcp/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"switch_node","arguments":{"node":"节点B"}}}`)
	body := rec.Body.String()
	if !strings.Contains(body, "requires_confirmation") {
		t.Fatalf("不带 confirmed 应返回 requires_confirmation，实际：%s", body)
	}
	if a.state.SelectedNode != "节点A" {
		t.Fatal("不带 confirmed 时不应真的切换节点")
	}
	// 带 confirmed：执行（无核心时控制器报错，但不再是二次确认）。
	rec = postJSON(t, apiMCP, "/api/mcp/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"switch_node","arguments":{"node":"节点B","confirmed":true}}}`)
	body = rec.Body.String()
	if strings.Contains(body, "requires_confirmation") {
		t.Fatalf("带 confirmed 后不应再要二次确认，实际：%s", body)
	}
}

func TestMCP280WriteToolsExec(t *testing.T) {
	// proxyMaps 为空时 add_rule / switch_mode 不经过核心重写，直接成功。
	a := &App{state: AppState{MCPEnabled: true, Mode: "rule"}}
	defer setTestApp(t, a)()
	rec := postJSON(t, apiMCP, "/api/mcp/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"add_rule","arguments":{"type":"DOMAIN-SUFFIX","value":"example.com","action":"DIRECT","confirmed":true}}}`)
	if !mcpResultOK(t, rec.Body.String()) {
		t.Fatalf("确认后加规则应成功，实际：%s", rec.Body.String())
	}
	if len(a.state.RuleItems) != 1 || a.state.RuleItems[0].Value != "example.com" {
		t.Fatalf("规则应已追加，实际：%+v", a.state.RuleItems)
	}
	rec = postJSON(t, apiMCP, "/api/mcp/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"switch_mode","arguments":{"mode":"global","confirmed":true}}}`)
	if !mcpResultOK(t, rec.Body.String()) || a.state.Mode != "global" {
		t.Fatalf("确认后换模式应成功且模式已改，实际：%s，mode=%s", rec.Body.String(), a.state.Mode)
	}
	// 写工具缺参数报 -32602。
	rec = postJSON(t, apiMCP, "/api/mcp/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"add_rule","arguments":{"type":"DOMAIN-SUFFIX","confirmed":true}}}`)
	if !strings.Contains(rec.Body.String(), "-32602") {
		t.Fatalf("加规则缺参数应报 -32602，实际：%s", rec.Body.String())
	}
	// 未知工具报 -32602。
	rec = postJSON(t, apiMCP, "/api/mcp/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"no_such_tool","arguments":{}}}`)
	if !strings.Contains(rec.Body.String(), "-32602") {
		t.Fatalf("未知工具应报 -32602，实际：%s", rec.Body.String())
	}
}

func TestMCP280ReadTools(t *testing.T) {
	a := &App{state: AppState{
		MCPEnabled: true, SelectedNode: "节点A",
		Subscriptions: []SubEntry{{Name: "订阅1", URL: "https://example.com/sub", NodeCount: 2}},
	}}
	defer setTestApp(t, a)()
	// list_subscriptions 不输出 URL。
	rec := getJSON(t, apiMCP, "/api/mcp/subscriptions")
	if strings.Contains(rec.Body.String(), "example.com/sub") {
		t.Fatalf("订阅列表不应输出订阅 URL，实际：%s", rec.Body.String())
	}
	if !strings.Contains(rec.Body.String(), "订阅1") {
		t.Fatalf("订阅列表应含订阅名，实际：%s", rec.Body.String())
	}
	// tools/list 返回 18 个工具。
	rec = postJSON(t, apiMCP, "/api/mcp/mcp", `{"jsonrpc":"2.0","id":1,"method":"tools/list"}`)
	var v struct {
		Result struct {
			Tools []struct {
				Name string `json:"name"`
			} `json:"tools"`
		} `json:"result"`
	}
	if err := json.Unmarshal(rec.Body.Bytes(), &v); err != nil {
		t.Fatalf("tools/list 响应解析失败：%v（%s）", err, rec.Body.String())
	}
	if len(v.Result.Tools) != 18 {
		t.Fatalf("tools/list 应返回 18 个工具，实际 %d", len(v.Result.Tools))
	}
}

func TestMCP280Audit(t *testing.T) {
	mcpAuditMu.Lock()
	mcpAuditEvents = nil
	mcpAuditMu.Unlock()
	recordMCPAudit("get_status", true, "")
	recordMCPAudit("switch_node", false, "控制器连不上")
	events := mcpAuditList()
	if len(events) != 2 {
		t.Fatalf("审计应记 2 条，实际 %d", len(events))
	}
	// 新到旧。
	if events[0].Tool != "switch_node" || events[1].Tool != "get_status" {
		t.Fatalf("审计应新到旧，实际 %+v", events)
	}
	// 100 条上限。
	for i := 0; i < 105; i++ {
		recordMCPAudit("get_status", true, "")
	}
	if len(mcpAuditList()) != 100 {
		t.Fatalf("审计上限应为 100 条，实际 %d", len(mcpAuditList()))
	}
}

// mcpResultOK：JSON-RPC tools/call 的结果是两层 JSON
// （外层 result.content[0].text 里是内层 {"ok":true,...} 字符串），
// 解两层后断言 ok=true。
func mcpResultOK(t *testing.T, body string) bool {
	t.Helper()
	var outer struct {
		Result struct {
			Content []struct {
				Text string `json:"text"`
			} `json:"content"`
			IsError bool `json:"isError"`
		} `json:"result"`
	}
	if err := json.Unmarshal([]byte(body), &outer); err != nil {
		t.Fatalf("JSON-RPC 响应解析失败：%v（%s）", err, body)
	}
	if outer.Result.IsError || len(outer.Result.Content) == 0 {
		return false
	}
	var inner struct {
		OK bool `json:"ok"`
	}
	if err := json.Unmarshal([]byte(outer.Result.Content[0].Text), &inner); err != nil {
		t.Fatalf("内层结果解析失败：%v（%s）", err, outer.Result.Content[0].Text)
	}
	return inner.OK
}

func TestMCP280Impact(t *testing.T) {
	a := &App{state: AppState{SelectedNode: "节点A", Mode: "rule", FailoverFrom: "节点B"}}
	defer setTestApp(t, a)()
	if s := mcpWriteImpact("switch_node", map[string]interface{}{"node": "节点C"}); !strings.Contains(s, "节点A") || !strings.Contains(s, "节点C") {
		t.Fatalf("切节点影响说明应含当前节点与目标节点，实际：%s", s)
	}
	if s := mcpWriteImpact("revert_failover", nil); !strings.Contains(s, "节点B") {
		t.Fatalf("撤销故障转移影响说明应含原节点，实际：%s", s)
	}
	if s := mcpWriteImpact("switch_mode", map[string]interface{}{"mode": "global"}); !strings.Contains(s, "重启") {
		t.Fatalf("换模式影响说明应提到重启，实际：%s", s)
	}
}
