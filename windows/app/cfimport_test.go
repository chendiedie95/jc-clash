package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// fakeCFNav 记下浏览器导入发出的窗口操作，供测试断言。
type fakeCFNav struct {
	navigated []string
	execd     []string
	reloads   int
}

func (f *fakeCFNav) navigateTo(url string) { f.navigated = append(f.navigated, url) }
func (f *fakeCFNav) execJS(js string)      { f.execd = append(f.execd, js) }
func (f *fakeCFNav) reloadApp()            { f.reloads++ }

// resetCFTestState 清掉浏览器导入的全局状态（各测试互不干扰）。
func resetCFTestState() {
	cfMu.Lock()
	cfSession = nil
	cfLastResult = nil
	cfMu.Unlock()
	cfNav = nil
	cfDoImport = func(rawURL string, body []byte) (int, string, error) {
		return app.doImportSubscriptionBytes(rawURL, body)
	}
}

const cfTestYAML = `proxies:
  - name: "cf-test-node"
    type: vless
    server: 203.0.113.10
    port: 443
    uuid: 11111111-2222-3333-4444-555555555555
    tls: true
    servername: example.com
`

const cfTestChallengeHTML = `<html><head><title>Just a moment...</title></head>
<body><h1>Checking your browser before accessing dash.example.com</h1>
<p>DDoS protection by Cloudflare</p></body></html>`

func TestCFChallengeDetection(t *testing.T) {
	if !cfLooksLikeChallenge(cfTestChallengeHTML) {
		t.Fatal("验证页没认出来")
	}
	if !cfLooksLikeChallenge("Just a moment...") {
		t.Fatal("Just a moment 没认出来")
	}
	if cfLooksLikeChallenge(cfTestYAML) {
		t.Fatal("订阅 YAML 被误判成验证页")
	}
	if cfLooksLikeChallenge("vmess://eyJ2IjoiMiJ9\nvless://uuid@host:443#n") {
		t.Fatal("节点链接列表被误判成验证页")
	}
}

func TestCFParseGate(t *testing.T) {
	// 浏览器导入的 Go 端关口就是现有解析器：订阅文本能过，验证页过不了。
	if _, names, err := parseSubscriptionBytes([]byte(cfTestYAML)); err != nil || len(names) != 1 {
		t.Fatalf("测试 YAML 解析失败: %v, names=%v", err, names)
	}
	if _, _, err := parseSubscriptionBytes([]byte(cfTestChallengeHTML)); err == nil {
		t.Fatal("验证页居然解析通过了")
	}
}

func TestCFWatcherJS(t *testing.T) {
	js := cfWatcherJS(18080, "abcdef0123456789")
	for _, want := range []string{
		"127.0.0.1:18080",
		"abcdef0123456789",
		"/api/cf-import/text",
		"/api/cf-import/cancel",
		`mode:"no-cors"`,
		"__jcgoCfWatch",
		"返回 JCGo",
		"setInterval",
		"innerText",
	} {
		if !strings.Contains(js, want) {
			t.Fatalf("watcher JS 缺少 %q", want)
		}
	}
	// 注入脚本里不能出现订阅 URL（URL 只走 navigateTo，不进脚本）。
	if strings.Contains(js, "example.com") {
		t.Fatal("watcher JS 不该包含订阅地址")
	}
	// 换端口要真的换进去（18080 被占时会用别的端口）。
	if !strings.Contains(cfWatcherJS(18081, "x"), "127.0.0.1:18081") {
		t.Fatal("watcher JS 没用上传入的端口")
	}
}

func TestCFStartValidation(t *testing.T) {
	resetCFTestState()
	defer resetCFTestState()

	// 非 Windows（cfNav 为 nil）直接报错。
	w := httptest.NewRecorder()
	apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(`{"url":"https://example.com/sub"}`)))
	var res map[string]interface{}
	_ = json.NewDecoder(w.Result().Body).Decode(&res)
	if res["ok"] != false || !strings.Contains(fmt.Sprint(res["error"]), "Windows") {
		t.Fatalf("非 Windows 下应报错，实际: %v", res)
	}

	// 空链接、http 链接都拒掉。
	nav := &fakeCFNav{}
	cfNav = nav
	for _, body := range []string{`{"url":""}`, `{"url":"http://example.com/sub"}`} {
		w = httptest.NewRecorder()
		apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(body)))
		_ = json.NewDecoder(w.Result().Body).Decode(&res)
		if res["ok"] != false {
			t.Fatalf("非法链接应被拒 %s，实际: %v", body, res)
		}
	}

	// 合法链接：记会话、主窗口导航过去。
	w = httptest.NewRecorder()
	apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(`{"url":"https://example.com/sub"}`)))
	_ = json.NewDecoder(w.Result().Body).Decode(&res)
	if res["ok"] != true {
		t.Fatalf("合法链接启动失败: %v", res)
	}
	if len(nav.navigated) != 1 || nav.navigated[0] != "https://example.com/sub" {
		t.Fatalf("主窗口没导航到订阅链接: %v", nav.navigated)
	}
	if cfActiveSession() == nil || cfActiveSession().url != "https://example.com/sub" {
		t.Fatal("会话没记下来")
	}

	// 进行中再开一个：拒绝。
	w = httptest.NewRecorder()
	apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(`{"url":"https://example.com/other"}`)))
	_ = json.NewDecoder(w.Result().Body).Decode(&res)
	if res["ok"] != false {
		t.Fatalf("进行中重复启动应被拒，实际: %v", res)
	}
}

func TestCFTextFlow(t *testing.T) {
	resetCFTestState()
	defer resetCFTestState()
	nav := &fakeCFNav{}
	cfNav = nav
	imported := 0
	cfDoImport = func(rawURL string, body []byte) (int, string, error) {
		imported++
		if rawURL != "https://example.com/sub" {
			return 0, "", errors.New("url 不对")
		}
		if !bytes.Contains(body, []byte("cf-test-node")) {
			return 0, "", errors.New("正文不对")
		}
		return 1, "", nil
	}

	// 先启动一次导入。
	w := httptest.NewRecorder()
	apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(`{"url":"https://example.com/sub"}`)))
	sess := cfActiveSession()
	if sess == nil {
		t.Fatal("会话没起来")
	}
	postText := func(sid, text string) {
		b, _ := json.Marshal(map[string]string{"sid": sid, "text": text})
		rw := httptest.NewRecorder()
		apiCFImportText(rw, httptest.NewRequest("POST", "/api/cf-import/text", bytes.NewReader(b)))
		if rw.Code != http.StatusOK {
			t.Fatalf("text 接口 HTTP %d", rw.Code)
		}
	}

	// 过期的 sid：直接忽略，不导入。
	postText("deadbeefdeadbeef", cfTestYAML)
	if imported != 0 {
		t.Fatal("过期 sid 的 POST 不该触发导入")
	}

	// 验证页正文：记一笔继续等，不导入。
	postText(sess.id, cfTestChallengeHTML)
	if imported != 0 || cfActiveSession() == nil {
		t.Fatal("验证页正文不该导入、会话应继续")
	}

	// 乱七八糟的正文：解析失败，继续等。
	postText(sess.id, "hello world, this is not a subscription at all, just some random text here")
	if imported != 0 || cfActiveSession() == nil {
		t.Fatal("非订阅正文不该导入、会话应继续")
	}

	// 订阅正文：导入、会话结束、回主界面、记结果。
	postText(sess.id, cfTestYAML)
	if imported != 1 {
		t.Fatalf("订阅正文应导入 1 次，实际 %d", imported)
	}
	if cfActiveSession() != nil {
		t.Fatal("导入后会话应结束")
	}
	if nav.reloads != 1 {
		t.Fatalf("导入后应回主界面 1 次，实际 %d", nav.reloads)
	}
	cfMu.Lock()
	last := cfLastResult
	cfMu.Unlock()
	if last == nil || !last.OK || last.Count != 1 {
		t.Fatalf("导入结果没记对: %+v", last)
	}

	// 迟到的重复 POST：会话已结束，忽略。
	postText(sess.id, cfTestYAML)
	if imported != 1 {
		t.Fatal("会话结束后的迟到 POST 不该再导入")
	}
}

func TestCFTextFlowImportError(t *testing.T) {
	resetCFTestState()
	defer resetCFTestState()
	nav := &fakeCFNav{}
	cfNav = nav
	cfDoImport = func(rawURL string, body []byte) (int, string, error) {
		return 0, "", errors.New("核心写配置失败")
	}
	w := httptest.NewRecorder()
	apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(`{"url":"https://example.com/sub"}`)))
	sess := cfActiveSession()
	b, _ := json.Marshal(map[string]string{"sid": sess.id, "text": cfTestYAML})
	rw := httptest.NewRecorder()
	apiCFImportText(rw, httptest.NewRequest("POST", "/api/cf-import/text", bytes.NewReader(b)))
	if cfActiveSession() != nil {
		t.Fatal("入库失败后会话应结束")
	}
	if nav.reloads != 1 {
		t.Fatal("入库失败后也应回主界面报失败")
	}
	cfMu.Lock()
	last := cfLastResult
	cfMu.Unlock()
	if last == nil || last.OK || !strings.Contains(last.Message, "核心写配置失败") {
		t.Fatalf("失败结果没记对: %+v", last)
	}
}

func TestCFCancel(t *testing.T) {
	resetCFTestState()
	defer resetCFTestState()
	nav := &fakeCFNav{}
	cfNav = nav
	w := httptest.NewRecorder()
	apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(`{"url":"https://example.com/sub"}`)))
	sess := cfActiveSession()

	// 取消：会话清掉、回主界面。
	rw := httptest.NewRecorder()
	apiCFImportCancel(rw, httptest.NewRequest("POST", "/api/cf-import/cancel", strings.NewReader(sess.id)))
	if rw.Code != http.StatusOK {
		t.Fatalf("cancel 接口 HTTP %d", rw.Code)
	}
	if cfActiveSession() != nil {
		t.Fatal("取消后会话应清掉")
	}
	if nav.reloads != 1 {
		t.Fatal("取消后应回主界面")
	}

	// 没会话时再取消：不报错、也不多回一次界面。
	rw = httptest.NewRecorder()
	apiCFImportCancel(rw, httptest.NewRequest("POST", "/api/cf-import/cancel", strings.NewReader(sess.id)))
	if nav.reloads != 1 {
		t.Fatal("无会话取消不应再触发回界面")
	}
}

func TestCFTimeout(t *testing.T) {
	resetCFTestState()
	defer resetCFTestState()
	nav := &fakeCFNav{}
	cfNav = nav
	w := httptest.NewRecorder()
	apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(`{"url":"https://example.com/sub"}`)))
	sess := cfActiveSession()

	// 错的 id：不动。
	cfTimeoutSession("0000000000000000")
	if cfActiveSession() == nil {
		t.Fatal("错 id 的超时不应取消会话")
	}
	// 对的 id：取消并回主界面。
	cfTimeoutSession(sess.id)
	if cfActiveSession() != nil {
		t.Fatal("超时后会话应清掉")
	}
	if nav.reloads != 1 {
		t.Fatal("超时后应回主界面")
	}
	cfMu.Lock()
	last := cfLastResult
	cfMu.Unlock()
	if last == nil || !strings.Contains(last.Message, "超时") {
		t.Fatalf("超时结果没记对: %+v", last)
	}
}

func TestCFOnDomReady(t *testing.T) {
	resetCFTestState()
	defer resetCFTestState()
	nav := &fakeCFNav{}
	cfNav = nav
	// 没会话：OnDomReady 什么都不干。
	cfImportOnDomReady()
	if len(nav.execd) != 0 {
		t.Fatal("无会话时 OnDomReady 不应注脚本")
	}
	// 有会话：注脚本，里面带 sid。
	w := httptest.NewRecorder()
	apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(`{"url":"https://example.com/sub"}`)))
	sess := cfActiveSession()
	cfImportOnDomReady()
	if len(nav.execd) != 1 || !strings.Contains(nav.execd[0], sess.id) {
		t.Fatalf("有会话时 OnDomReady 应注一次带 sid 的脚本: %v", nav.execd)
	}
	// 每次导航都重注（验证页会多次跳转）。
	cfImportOnDomReady()
	if len(nav.execd) != 2 {
		t.Fatal("每次 OnDomReady 都应重注脚本")
	}
}

func TestIsCFBlockedError(t *testing.T) {
	if !isCFBlockedError(errors.New("订阅地址返回 HTTP 403")) {
		t.Fatal("HTTP 403 应认成验证拦截")
	}
	if !isCFBlockedError(errors.New("订阅地址返回 HTTP 403（Cloudflare 验证拦截，请用浏览器重新验证）")) {
		t.Fatal("带说明的 403 也应认出来")
	}
	if isCFBlockedError(errors.New("订阅地址返回 HTTP 500")) {
		t.Fatal("500 不是 403")
	}
	if isCFBlockedError(nil) {
		t.Fatal("nil 不是 403")
	}
}

func TestCFStatusEndpoint(t *testing.T) {
	resetCFTestState()
	defer resetCFTestState()
	nav := &fakeCFNav{}
	cfNav = nav
	// 没会话、没结果。
	rw := httptest.NewRecorder()
	apiCFImportStatus(rw, httptest.NewRequest("GET", "/api/cf-import/status", nil))
	var res map[string]interface{}
	_ = json.NewDecoder(rw.Result().Body).Decode(&res)
	if res["active"] != false {
		t.Fatalf("没会话时 active 应为 false: %v", res)
	}
	// 启动后 active=true，带 url。
	w := httptest.NewRecorder()
	apiCFImportStart(w, httptest.NewRequest("POST", "/api/cf-import/start", strings.NewReader(`{"url":"https://example.com/sub"}`)))
	rw = httptest.NewRecorder()
	apiCFImportStatus(rw, httptest.NewRequest("GET", "/api/cf-import/status", nil))
	_ = json.NewDecoder(rw.Result().Body).Decode(&res)
	if res["active"] != true || res["url"] != "https://example.com/sub" {
		t.Fatalf("进行中状态不对: %v", res)
	}
}
