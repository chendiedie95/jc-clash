package mitm

import (
	"net/http"
	"os"
	"path/filepath"
	"testing"
)

func testEngine(t *testing.T) *Engine {
	t.Helper()
	mgr := NewManager()
	b, err := os.ReadFile(filepath.Join("fixtures", "surge.sgmodule"))
	if err != nil {
		t.Fatalf("读样例失败：%v", err)
	}
	mgr.Add("surge-demo", string(b))
	return &Engine{Manager: mgr}
}

func req(method, url string, headers map[string]string, body string) *HTTPRequest {
	h := http.Header{}
	for k, v := range headers {
		h.Set(k, v)
	}
	return &HTTPRequest{Method: method, URL: url, Header: h, Body: []byte(body)}
}

func TestURLRewriteReject(t *testing.T) {
	e := testEngine(t)
	out := e.ProcessRequest(req("GET", "https://api.example.com/v1/ads?x=1", nil, ""))
	if out.Action != "reject" || out.Response == nil || out.Response.Status != 200 {
		t.Fatalf("广告接口应被 reject-dict（200 + {}），得到 action=%s resp=%+v", out.Action, out.Response)
	}
	if string(out.Response.Body) != "{}" {
		t.Fatalf("reject-dict 响应体应为 {}，得到 %q", out.Response.Body)
	}
	out = e.ProcessRequest(req("GET", "https://api.example.com/v1/splash", nil, ""))
	if out.Action != "reject" || out.Response.Status != 200 || len(out.Response.Body) != 0 {
		t.Fatalf("splash 应被 reject-200（200 空体），得到 %+v", out.Response)
	}
}

func TestURLRewriteRedirectAndTransparent(t *testing.T) {
	e := testEngine(t)
	out := e.ProcessRequest(req("GET", "https://api.example.com/old/page?x=1", nil, ""))
	if out.Action != "redirect" || out.Response.Status != 302 {
		t.Fatalf("old 应 302，得到 action=%s resp=%+v", out.Action, out.Response)
	}
	if loc := out.Response.Header.Get("Location"); loc != "https://api.example.com/new/page?x=1" {
		t.Fatalf("302 目标应保留捕获组与查询串，得到 %q", loc)
	}
	// 透明重写：只换匹配段，其余保留。
	out = e.ProcessRequest(req("GET", "https://api.example.com/v1/feed?page=2", nil, ""))
	if out.Action != "forward" {
		t.Fatalf("feed 应放行，得到 %s", out.Action)
	}
	if out.NewURL != "https://api.example.com/v2/feed?page=2" {
		t.Fatalf("透明重写应只换匹配段，得到 %q", out.NewURL)
	}
	if out.Header.Get("Host") != "api.example.com" {
		t.Fatalf("透明重写后 Host 头应对上新地址，得到 %q", out.Header.Get("Host"))
	}
}

func TestHeaderRewrite(t *testing.T) {
	e := testEngine(t)
	r := req("GET", "https://api.example.com/v1/feed", map[string]string{
		"User-Agent": "Mozilla/5.0",
		"Cookie":     "a=b",
	}, "")
	out := e.ProcessRequest(r)
	if out.Action != "forward" {
		t.Fatalf("应放行，得到 %s", out.Action)
	}
	if out.Header.Get("X-Debug-Test") != "1" {
		t.Error("header-add 应加上 X-Debug-Test")
	}
	if out.Header.Get("Cookie") != "" {
		t.Error("header-del 应删掉 Cookie")
	}
	if out.Header.Get("User-Agent") != "JCGoTest/1.0" {
		t.Errorf("header-replace 应改 User-Agent，得到 %q", out.Header.Get("User-Agent"))
	}
	// header-replace 对不存在的字段不做事。
	r2 := req("GET", "https://api.example.com/v1/feed", nil, "")
	out2 := e.ProcessRequest(r2)
	if out2.Header.Get("User-Agent") != "" {
		t.Error("原先没有 User-Agent 时 header-replace 不应凭空加上")
	}
	// 响应头重写。
	resp := &HTTPResponse{Status: 200, Header: http.Header{"Server": []string{"nginx/1.25"}}, Body: []byte("x")}
	got := e.ProcessResponse(r, resp)
	if got.Header.Get("Server") != "Apache/1.25" {
		t.Errorf("header-replace-regex 应只换匹配到的 nginx 部分，得到 %q", got.Header.Get("Server"))
	}
}

func TestBodyRewrite(t *testing.T) {
	e := testEngine(t)
	r := req("GET", "https://api.example.com/v1/feed", nil, "")
	resp := &HTTPResponse{Status: 200, Header: http.Header{}, Body: []byte(`{"ad":true,"x":1}`), ContentTyp: "application/json"}
	got := e.ProcessResponse(r, resp)
	if string(got.Body) != `{"ad":false,"x":1}` {
		t.Fatalf("Body 正则替换不对，得到 %q", got.Body)
	}
	// 非文本类型不做 Body 重写。
	resp2 := &HTTPResponse{Status: 200, Header: http.Header{}, Body: []byte{0x89, 0x50, 0x4e, 0x47}, ContentTyp: "image/png"}
	got2 := e.ProcessResponse(r, resp2)
	if len(got2.Body) != 4 || got2.Body[0] != 0x89 {
		t.Fatal("图片体不应被 Body 重写碰")
	}
	// 超大体跳过。
	big := make([]byte, DefaultMaxBodySize+10)
	for i := range big {
		big[i] = 'a'
	}
	resp3 := &HTTPResponse{Status: 200, Header: http.Header{}, Body: big, ContentTyp: "text/plain"}
	got3 := e.ProcessResponse(r, resp3)
	if len(got3.Body) != len(big) {
		t.Fatal("超大体应跳过 Body 重写")
	}
}

func TestMapLocal(t *testing.T) {
	e := testEngine(t)
	out := e.ProcessRequest(req("GET", "https://api.example.com/v1/mock", nil, ""))
	if out.Action != "maplocal" || out.Response == nil || out.Response.Status != 200 {
		t.Fatalf("mock 接口应走 map-local，得到 action=%s", out.Action)
	}
	if string(out.Response.Body) != `{"mock":true}` {
		t.Fatalf("map-local 体不对：%q", out.Response.Body)
	}
	if out.Response.Header.Get("Content-Type") != "application/json" {
		t.Fatalf("map-local JSON 应带 application/json，得到 %q", out.Response.Header.Get("Content-Type"))
	}
}

func TestNoMatchForwardsUntouched(t *testing.T) {
	e := testEngine(t)
	out := e.ProcessRequest(req("GET", "https://other.org/hello", map[string]string{"X-A": "1"}, "body"))
	if out.Action != "forward" || out.NewURL != "https://other.org/hello" {
		t.Fatalf("不匹配的请求应原样放行，得到 %+v", out)
	}
	if out.Header.Get("X-A") != "1" {
		t.Error("不匹配的请求头不应被改")
	}
}

func TestFramingHeadersProtected(t *testing.T) {
	mgr := NewManager()
	mgr.Add("x", "[MITM]\nhostname = example.com\n[Header Rewrite]\nhttp-request ^https?://example\\.com/ header-replace Content-Length 5\nhttp-request ^https?://example\\.com/ header-del Transfer-Encoding\n")
	e := &Engine{Manager: mgr}
	r := req("GET", "https://example.com/", map[string]string{"Content-Length": "10", "Transfer-Encoding": "chunked"}, "")
	out := e.ProcessRequest(r)
	if out.Header.Get("Content-Length") != "10" {
		t.Error("Content-Length 不允许被头重写改")
	}
	if out.Header.Get("Transfer-Encoding") != "chunked" {
		t.Error("Transfer-Encoding 不允许被头重写删")
	}
}

func TestQuanXHeaderTrick(t *testing.T) {
	mgr := NewManager()
	b, _ := os.ReadFile(filepath.Join("fixtures", "quanx.conf"))
	mgr.Add("quanx", string(b))
	e := &Engine{Manager: mgr}
	r := req("GET", "https://api.example.com/v1/x", map[string]string{"User-Agent": "Old/1.0"}, "")
	out := e.ProcessRequest(r)
	if out.Header.Get("User-Agent") != "QuanXTest/1.0" {
		t.Fatalf("QuanX 头重写应把 User-Agent 换成 QuanXTest/1.0，得到 %q", out.Header.Get("User-Agent"))
	}
	resp := &HTTPResponse{Status: 200, Header: http.Header{"Server": []string{"nginx"}}, Body: []byte("ok")}
	got := e.ProcessResponse(r, resp)
	if got.Header.Get("Server") != "JCGo" {
		t.Fatalf("QuanX 响应头重写应把 Server 换成 JCGo，得到 %q", got.Header.Get("Server"))
	}
	// QuanX echo-response 应走 map-local。
	out2 := e.ProcessRequest(req("GET", "https://api.example.com/v1/echo", nil, ""))
	if out2.Action != "maplocal" || string(out2.Response.Body) != `{"echo":true}` {
		t.Fatalf("script-echo-response 应走 map-local，得到 action=%s body=%q", out2.Action, out2.Response.Body)
	}
}

func TestDisabledModuleRulesNotApplied(t *testing.T) {
	e := testEngine(t)
	if err := e.Manager.SetEnabled("surge-demo", false); err != nil {
		t.Fatalf("停用失败：%v", err)
	}
	out := e.ProcessRequest(req("GET", "https://api.example.com/v1/ads", nil, ""))
	if out.Action != "forward" {
		t.Fatalf("模块停用后规则不应生效，得到 %s", out.Action)
	}
}
