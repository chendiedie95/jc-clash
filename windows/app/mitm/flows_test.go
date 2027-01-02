package mitm

import (
	"strings"
	"testing"
)

// v3.0：Flows 记录（只记元数据）与规则命中标记。

func TestFlowStoreRingBuffer(t *testing.T) {
	s := &FlowStore{}
	for i := 0; i < MaxFlows+10; i++ {
		s.Add(&Flow{Method: "GET", Host: "example.com"})
	}
	if got := s.Len(); got != MaxFlows {
		t.Fatalf("满了应只留 %d 条，得到 %d", MaxFlows, got)
	}
	snap := s.Snapshot()
	if snap[0].ID != 11 || snap[len(snap)-1].ID != int64(MaxFlows+10) {
		t.Fatalf("环形缓冲应丢最旧的 10 条，首尾 ID 为 %d / %d", snap[0].ID, snap[len(snap)-1].ID)
	}
	// Snapshot 是拷贝：改它不应影响库里的数据。
	snap[0].Host = "tampered"
	if s.Snapshot()[0].Host == "tampered" {
		t.Fatal("Snapshot 应返回拷贝，不应让调用方改掉库里的数据")
	}
	s.Clear()
	if s.Len() != 0 {
		t.Fatalf("清空后应为 0 条，得到 %d", s.Len())
	}
}

func TestStripQueryAndPath(t *testing.T) {
	if got := StripQuery("https://api.example.com/v1/feed?token=secret&x=1#frag"); got != "https://api.example.com/v1/feed" {
		t.Fatalf("查询串与 fragment 应去掉，得到 %q", got)
	}
	if got := PathOf("https://api.example.com/v1/feed?token=secret"); got != "/v1/feed" {
		t.Fatalf("路径不应含查询串，得到 %q", got)
	}
	if got := PathOf("https://api.example.com"); got != "/" {
		t.Fatalf("空路径应为 /，得到 %q", got)
	}
	if got := PathOf("https://api.example.com/v1/a?b=c"); strings.Contains(got, "token") || strings.Contains(got, "?") {
		t.Fatalf("路径里不应出现查询串，得到 %q", got)
	}
}

func TestDetectKind(t *testing.T) {
	if got := DetectKind("http", "", 200, "text/html"); got != FlowKindHTTP {
		t.Fatalf("普通 HTTP 应为 http，得到 %q", got)
	}
	if got := DetectKind("https", "", 200, "application/json"); got != FlowKindHTTPS {
		t.Fatalf("HTTPS 应为 https，得到 %q", got)
	}
	if got := DetectKind("https", "", 200, "text/event-stream; charset=utf-8"); got != FlowKindSSE {
		t.Fatalf("event-stream 应为 sse，得到 %q", got)
	}
	if got := DetectKind("https", "websocket", 101, ""); got != FlowKindWebSocket {
		t.Fatalf("101 + Upgrade 应为 websocket，得到 %q", got)
	}
	if got := DetectKind("https", "websocket", 200, ""); got != FlowKindHTTPS {
		t.Fatalf("Upgrade 但不是 101 时不应判 websocket，得到 %q", got)
	}
}

func TestEngineMatchRules(t *testing.T) {
	mgr := NewManager()
	mgr.Add("demo", `[MITM]
hostname = api.example.com
[URL Rewrite]
^https?://api.example.com/v1/ads https://api.example.com/v1/empty reject-dict
^https?://api.example.com/v1/feed https://api.example.com/v1/feed2 header
[Header Rewrite]
http-request ^https?://api.example.com/ header-replace User-Agent TestAgent/1.0
http-response ^https?://api.example.com/ header-del Server
[Body Rewrite]
http-response ^https?://api.example.com/v1/feed body-replace-regex "ad":true "ad":false
`)
	e := &Engine{Manager: mgr}

	// 命中 URL 重写（首条即停）+ 请求头重写；Body 规则要给 content-type 才匹配。
	req := &HTTPRequest{Method: "GET", URL: "https://api.example.com/v1/feed?x=1"}
	rules := e.MatchRules(req, "application/json")
	joined := strings.Join(rules, "|")
	if !strings.Contains(joined, "URL重写") || !strings.Contains(joined, "header") {
		t.Fatalf("应命中 URL 透明重写，得到 %v", rules)
	}
	if !strings.Contains(joined, "请求头重写") {
		t.Fatalf("应命中请求头重写，得到 %v", rules)
	}
	if !strings.Contains(joined, "Body重写") {
		t.Fatalf("给了 JSON 类型应命中 Body 重写，得到 %v", rules)
	}
	if !strings.Contains(joined, "响应头重写") {
		t.Fatalf("应命中响应头重写，得到 %v", rules)
	}

	// reject 规则：只取首条 URL 重写；请求头与响应头重写都命中。
	req2 := &HTTPRequest{Method: "GET", URL: "https://api.example.com/v1/ads"}
	rules2 := e.MatchRules(req2, "")
	if len(rules2) != 3 { // URL reject-dict + 请求头重写 + 响应头重写
		t.Fatalf("ads 应命中 3 条规则（URL reject + 请求头 + 响应头），得到 %v", rules2)
	}
	if !strings.Contains(rules2[0], "reject-dict") {
		t.Fatalf("首条应是 reject-dict，得到 %v", rules2)
	}

	// 不匹配的 URL：一条都不命中。
	req3 := &HTTPRequest{Method: "GET", URL: "https://other.org/v1/feed"}
	if rules3 := e.MatchRules(req3, "application/json"); len(rules3) != 0 {
		t.Fatalf("不匹配的 URL 应返回空，得到 %v", rules3)
	}

	// Body 规则：不给 content-type 时不匹配（不知道响应类型）。
	rules4 := e.MatchRules(req, "")
	for _, r := range rules4 {
		if strings.Contains(r, "Body重写") {
			t.Fatalf("没给 content-type 时不应命中 Body 规则，得到 %v", rules4)
		}
	}
}
