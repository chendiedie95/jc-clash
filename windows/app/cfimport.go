// 浏览器过验证导入订阅（Windows Wails 版，v2.4.1-cf-test）。
//
// 背景：有些面板订阅（如赔钱.com）前面挡着 Cloudflare 人机验证，
// JCGo 的纯 HTTP 拉取不管换什么 UA 都只拿到 403 + "Just a moment..."
// 挑战页，只有真浏览器能过这个 JS 验证。
//
// 先评估再动手——2026-12-26 查 Wails v2.17.4 与 go-webview2 v1.0.22 源码后的结论：
//  1. 单窗口：Wails v2 没有第二窗口 API（多窗口是 v3 的功能），也没有
//     WindowSetURL/WindowGetURL；主窗口导航只能靠 WindowExecJS 执行
//     `window.location.href = ...`，回来靠 WindowReloadApp。
//  2. WindowExecJS 只能执行、没有返回值（底层就是 chromium.Eval），
//     OnDomReady 每次导航完成都会触发，可用来给远程页重注脚本。
//  3. Cookie 拿不到：cf_clearance 是 HttpOnly，页面 JS 读不到；底层
//     go-webview2 虽然有 ICoreWebView2CookieManager.GetCookies，但
//     Wails 的公共 API 完全不暴露它（Frontend.chromium 是私有字段，
//     runtime 里没有任何 cookie 接口）；远程页发来的
//     window.chrome.webview.postMessage 还会被 Wails 的 origin 校验
//     （validBindingOrigin）拦下。想直接取 cookie 值，就得改 Wails
//     或再引一套原生 WebView2——代价大，不干。
//  4. 干净的替代收尾：cookie 根本不用取出来。cf_clearance 由 WebView2
//     自己存在它的持久 profile 里（Wails 默认用户数据目录，跨重启保留），
//     以后刷新同一条订阅时同样走 WebView2 加载该 URL，它会自动带上已存
//     的 cookie，再取正文导入。App 不读、不存任何 cookie 值。
//     纯 HTTP 自动刷新对这类订阅仍会 403，撞上就记“需重新验证”，
//     界面给一键回浏览器验证的入口；不要指望后台自动刷新能过验证。
//  5. JS→Go 的回传通道：远程页注入的脚本用 fetch POST 到本机
//     127.0.0.1:18080（uiPort，动态时以实际端口为准），
//     mode:'no-cors' + Content-Type:text/plain，不触发预检、
//     不需要服务端 CORS 头；loopback 属于 potentially trustworthy
//     origin，https 页 fetch http://127.0.0.1 不触发 mixed-content 拦截。
//     残留风险：如果订阅响应带了限制 connect-src 的 CSP，回传会被拦，
//     兜底是用户在 WebView 里 Ctrl+A/Ctrl+C、粘贴到已有的粘贴订阅框。
//
// 流程：订阅菜单点“浏览器导入”→ 主窗口导航到订阅 URL → 用户在里面
// 自己过验证（不要接任何第三方打码/绕验证服务）→ 注入的脚本每 1.5 秒
// 看一次正文，挑战页跳过、订阅文本 POST 回来 → Go 走现有解析/入库
// （parseSubscriptionBytes + applyParsedSubscription）→ 成功后
// WindowReloadApp 回主界面。15 分钟没等到内容自动取消回界面；
// 托盘“打开界面”也能随时把人拉回来（同时取消本次导入）。

package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

// cfImportTimeout：一次浏览器导入最多等 15 分钟，超时自动取消回主界面。
const cfImportTimeout = 15 * time.Minute

// cfMaxBody：浏览器回传的正文上限，和 fetchSubscription 的 10MB 对齐。
const cfMaxBody = 10 << 20

// cfNavigator 是浏览器导入需要的三个窗口操作。Windows 下由
// cfimport_windows.go 用 Wails runtime 实现；其它平台为 nil，
// 此时 /api/cf-import/start 直接报错（浏览器导入只在 Windows 版里有）。
type cfNavigator interface {
	navigateTo(url string) // 主窗口导航到远程 URL
	execJS(js string)      // 在当前页执行 JS
	reloadApp()            // 回到主界面（重新加载内嵌的 ui.html）
}

var cfNav cfNavigator

// cfImportSession 是一次进行中的浏览器导入（只存内存，不落盘）。
type cfImportSession struct {
	id        string
	url       string
	port      int // 注入脚本回传用的本机端口（启动时记下 app.uiPort）
	startedAt time.Time
	attempts  int    // 收到过几次页面正文（解析失败也算）
	lastNote  string // 最近一次收到的正文的情况说明
}

// cfImportResult 是上一次浏览器导入的结果（只存内存，供界面回来后报一声）。
type cfImportResult struct {
	OK      bool   `json:"ok"`
	Message string `json:"message"`
	Count   int    `json:"count,omitempty"`
	At      int64  `json:"at"`
}

var (
	cfMu         sync.Mutex
	cfSession    *cfImportSession
	cfLastResult *cfImportResult
)

// cfDoImport 是“正文已确认为订阅，走入库”的缝：默认调
// app.doImportSubscriptionBytes，单元测试里可以换成桩。
var cfDoImport = func(rawURL string, body []byte) (int, string, error) {
	return app.doImportSubscriptionBytes(rawURL, body)
}

// cfChallengeMarkers：正文里出现这些词就当还在验证页，不导入。
var cfChallengeMarkers = []string{
	"just a moment",
	"checking your browser",
	"attention required",
	"verify you are human",
	"cf-challenge",
	"cloudflare",
	"人机验证",
}

// cfLooksLikeChallenge 判断一段页面正文是不是 Cloudflare 验证页。
func cfLooksLikeChallenge(text string) bool {
	low := strings.ToLower(text)
	for _, m := range cfChallengeMarkers {
		if strings.Contains(low, m) {
			return true
		}
	}
	return false
}

// cfWatcherJS 生成注入远程页的脚本：右上角挂一个“返回 JCGo”按钮，
// 每 1.5 秒看一次正文，不是验证页、内容变了就 POST 回本机。
// sid 用来认这是哪一次导入，过期/取消后的迟到 POST 直接丢掉。
func cfWatcherJS(port int, sid string) string {
	return fmt.Sprintf(`(function(){
if(window.__jcgoCfWatch)return;window.__jcgoCfWatch=true;
var SID=%q;var EP="http://127.0.0.1:%d";
function post(path,body){try{fetch(EP+path,{method:"POST",mode:"no-cors",headers:{"Content-Type":"text/plain"},body:body});}catch(e){}}
var btn=document.createElement("div");
btn.textContent="✕ 返回 JCGo（取消导入）";
btn.style.cssText="position:fixed;top:12px;right:12px;z-index:2147483647;background:#2F7CF6;color:#fff;font:600 14px/1 system-ui,sans-serif;padding:10px 14px;border-radius:999px;cursor:pointer;box-shadow:0 4px 16px rgba(0,0,0,.35);";
btn.onclick=function(){post("/api/cf-import/cancel",SID);};
(document.body||document.documentElement).appendChild(btn);
var lastHash="";
function hash(s){var h=0;for(var i=0;i<s.length;i++){h=(h*31+s.charCodeAt(i))|0;}return h+":"+s.length;}
function isChallenge(t){return /just a moment|checking your browser|attention required|verify you are human|cf-challenge|cloudflare|人机验证/i.test(t);}
setInterval(function(){
try{
var t=(document.body&&document.body.innerText)||document.documentElement.innerText||"";
if(!t||t.length<40||t.length>10485760)return;
if(isChallenge(t))return;
var h=hash(t);
if(h===lastHash)return;
lastHash=h;
post("/api/cf-import/text",JSON.stringify({sid:SID,text:t}));
}catch(e){}
},1500);
})();`, sid, port)
}

// cfNewSID 生成一次导入的会话 id（16 位 hex，只用来认迟到 POST，不当凭证）。
func cfNewSID() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// cfActiveSession 取当前进行中的会话（没有返回 nil）。
func cfActiveSession() *cfImportSession {
	cfMu.Lock()
	defer cfMu.Unlock()
	return cfSession
}

// cfFinish 结束当前会话（成功/失败/取消都走这里），记一条结果供界面回来后报一声。
// 调用方负责 reloadApp 回主界面；res 为 nil 表示不记结果（比如托盘拉回时）。
func cfFinish(res *cfImportResult) {
	cfMu.Lock()
	cfSession = nil
	if res != nil {
		cfLastResult = res
	}
	cfMu.Unlock()
}

// cfCancelActiveSession 取消进行中的会话（托盘“打开界面”拉人回来时用）。
// 有会话在进行返回 true，调用方再调 reloadApp。
func cfCancelActiveSession() bool {
	cfMu.Lock()
	active := cfSession != nil
	if active {
		cfSession = nil
		cfLastResult = &cfImportResult{OK: false, Message: "已取消浏览器导入", At: time.Now().Unix()}
	}
	cfMu.Unlock()
	return active
}

// cfTimeoutSession 超时回调：会话还在且是同一 id，就取消并回主界面。
func cfTimeoutSession(id string) {
	cfMu.Lock()
	if cfSession == nil || cfSession.id != id {
		cfMu.Unlock()
		return
	}
	cfSession = nil
	cfLastResult = &cfImportResult{OK: false, Message: "浏览器导入超时（15 分钟没等到订阅内容），请重试或改用粘贴订阅", At: time.Now().Unix()}
	cfMu.Unlock()
	if cfNav != nil {
		cfNav.reloadApp()
	}
}

// cfImportOnDomReady：Wails 每次导航完成都调这里；有导入在进行就给当前页重注脚本。
// （验证页会多次跳转，每次都要重注；脚本自己有 __jcgoCfWatch 幂等保护。）
func cfImportOnDomReady() {
	if cfNav == nil {
		return
	}
	sess := cfActiveSession()
	if sess == nil {
		return
	}
	cfNav.execJS(cfWatcherJS(sess.port, sess.id))
}

// ---- HTTP 接口（挂在同一 mux 上，Wails 内嵌页与 127.0.0.1:18080 都能调） ----

// apiCFImportStart 开始一次浏览器导入：校验链接，记会话，主窗口导航过去。
func apiCFImportStart(w http.ResponseWriter, r *http.Request) {
	var req struct {
		URL string `json:"url"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || strings.TrimSpace(req.URL) == "" {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "请填写订阅链接"})
		return
	}
	rawURL := strings.TrimSpace(req.URL)
	if err := validSubscriptionURL(rawURL); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	if cfNav == nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "浏览器导入只在 Windows 版里有"})
		return
	}
	cfMu.Lock()
	if cfSession != nil {
		cfMu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": false, "error": "已有浏览器导入在进行，先等它完成或取消"})
		return
	}
	sess := &cfImportSession{id: cfNewSID(), url: rawURL, startedAt: time.Now()}
	if app != nil {
		sess.port = app.uiPort
	}
	if sess.port == 0 {
		sess.port = uiPortPref
	}
	cfSession = sess
	cfMu.Unlock()
	time.AfterFunc(cfImportTimeout, func() { cfTimeoutSession(sess.id) })
	cfNav.navigateTo(rawURL)
	writeJSON(w, map[string]interface{}{"ok": true})
}

// apiCFImportText 接收注入脚本 POST 回来的页面正文：
// 是验证页/太短/解析失败就记一笔继续等；解析通过就走入库，完事回主界面。
func apiCFImportText(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(io.LimitReader(r.Body, cfMaxBody+1024))
	var req struct {
		SID  string `json:"sid"`
		Text string `json:"text"`
	}
	if err := json.Unmarshal(body, &req); err != nil || req.SID == "" {
		// 不是我们脚本发的，忽略（no-cors 下 JS 读不到响应，无所谓回什么）。
		writeJSON(w, map[string]interface{}{"ok": true})
		return
	}
	cfMu.Lock()
	sess := cfSession
	if sess == nil || sess.id != req.SID {
		cfMu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true})
		return
	}
	cfMu.Unlock()

	text := strings.TrimSpace(req.Text)
	if len(text) < 40 || len(text) > cfMaxBody || cfLooksLikeChallenge(text) {
		cfMu.Lock()
		if cfSession != nil && cfSession.id == req.SID {
			cfSession.attempts++
			cfSession.lastNote = "页面还是验证页，继续等"
		}
		cfMu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true})
		return
	}
	// 先试解析：不是订阅就继续等（验证刚通过、页面还没切过来时常见）。
	if _, _, err := parseSubscriptionBytes([]byte(text)); err != nil {
		cfMu.Lock()
		if cfSession != nil && cfSession.id == req.SID {
			cfSession.attempts++
			cfSession.lastNote = "页面内容还不是订阅，继续等"
		}
		cfMu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true})
		return
	}
	count, warn, err := cfDoImport(sess.url, []byte(text))
	if err != nil {
		cfFinish(&cfImportResult{OK: false, Message: "浏览器导入失败：" + err.Error(), At: time.Now().Unix()})
		if cfNav != nil {
			cfNav.reloadApp()
		}
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	msg := fmt.Sprintf("浏览器导入成功，共 %d 个节点", count)
	if warn != "" {
		msg += "（" + warn + "）"
	}
	cfFinish(&cfImportResult{OK: true, Message: msg, Count: count, At: time.Now().Unix()})
	if cfNav != nil {
		cfNav.reloadApp()
	}
	writeJSON(w, map[string]interface{}{"ok": true, "count": count})
}

// apiCFImportCancel 取消本次导入并回主界面（注入脚本的“返回 JCGo”按钮调这里）。
func apiCFImportCancel(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(io.LimitReader(r.Body, 1024))
	var req struct {
		SID string `json:"sid"`
	}
	sid := ""
	if err := json.Unmarshal(body, &req); err == nil {
		sid = req.SID
	}
	if sid == "" {
		sid = strings.TrimSpace(string(body))
	}
	cfMu.Lock()
	active := cfSession != nil && (sid == "" || cfSession.id == sid)
	if active {
		cfSession = nil
		cfLastResult = &cfImportResult{OK: false, Message: "已取消浏览器导入", At: time.Now().Unix()}
	}
	cfMu.Unlock()
	if active && cfNav != nil {
		cfNav.reloadApp()
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}

// apiCFImportStatus 供界面回来后报一声结果，也供调试看进行中的会话。
func apiCFImportStatus(w http.ResponseWriter, r *http.Request) {
	cfMu.Lock()
	defer cfMu.Unlock()
	resp := map[string]interface{}{"ok": true, "active": cfSession != nil}
	if cfSession != nil {
		resp["url"] = cfSession.url
		resp["started_at"] = cfSession.startedAt.Unix()
		resp["attempts"] = cfSession.attempts
		resp["note"] = cfSession.lastNote
	}
	if cfLastResult != nil {
		resp["result"] = cfLastResult
	}
	writeJSON(w, resp)
}

// ---- 403 标记：纯 HTTP 拉取撞上验证拦截时，给浏览器订阅记“需重新验证” ----

// noteCFBlocked 在 fetchSubscription 撞上 403 时调：如果这条订阅是浏览器
// 导入的，记 NeedsReverify=true（cookie 可能失效），返回 true；否则返回 false。
// 只改一个标记位，不读、不存任何 cookie 值。
func noteCFBlocked(rawURL string) bool {
	if app == nil {
		return false
	}
	marked := false
	app.mu.Lock()
	for i := range app.state.Subscriptions {
		if app.state.Subscriptions[i].URL == rawURL && app.state.Subscriptions[i].BrowserImport {
			app.state.Subscriptions[i].NeedsReverify = true
			marked = true
			break
		}
	}
	app.mu.Unlock()
	if marked {
		app.saveState()
	}
	return marked
}

// clearCFBlocked 在 fetchSubscription 成功拉到内容时调：清掉“需重新验证”。
func clearCFBlocked(rawURL string) {
	if app == nil {
		return
	}
	cleared := false
	app.mu.Lock()
	for i := range app.state.Subscriptions {
		if app.state.Subscriptions[i].URL == rawURL && app.state.Subscriptions[i].NeedsReverify {
			app.state.Subscriptions[i].NeedsReverify = false
			cleared = true
			break
		}
	}
	app.mu.Unlock()
	if cleared {
		app.saveState()
	}
}

// isCFBlockedError 判断一个拉取错误是不是 HTTP 403（验证拦截）。
func isCFBlockedError(err error) bool {
	return err != nil && strings.Contains(err.Error(), "HTTP 403")
}
