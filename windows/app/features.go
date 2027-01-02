package main

// features.go：v2 追加功能 —— 节点真活检测、流量统计、出口信息、一键诊断、
// 看门狗 + 断网保护、自定义分流、多订阅、防后门监控（联网白名单/自身流量）、本机连接记录。
// 全部只在本地运行，不上传任何数据。

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

// ================= 流量统计（代理转发 + 软件自身，分开算） =================

type trafficDay struct {
	Up   int64 `json:"up"`
	Down int64 `json:"down"`
}

type trafficFile struct {
	Proxy map[string]trafficDay `json:"proxy"`
	App   map[string]trafficDay `json:"app"`
}

func (a *App) trafficPath() string { return filepath.Join(a.dataDir, "traffic.json") }

func (a *App) loadTraffic() {
	a.trafficDays = map[string]trafficDay{}
	a.appTrafficDays = map[string]trafficDay{}
	b, err := os.ReadFile(a.trafficPath())
	if err != nil {
		return
	}
	var tf trafficFile
	if json.Unmarshal(b, &tf) == nil {
		if tf.Proxy != nil {
			a.trafficDays = tf.Proxy
		}
		if tf.App != nil {
			a.appTrafficDays = tf.App
		}
	}
	a.pruneTraffic()
}

// pruneTraffic 只留最近 90 天（调用方需持有 trafficMu）
func (a *App) pruneTraffic() {
	cutoff := time.Now().AddDate(0, 0, -90).Format("2006-01-02")
	for d := range a.trafficDays {
		if d < cutoff {
			delete(a.trafficDays, d)
		}
	}
	for d := range a.appTrafficDays {
		if d < cutoff {
			delete(a.appTrafficDays, d)
		}
	}
}

func (a *App) saveTraffic() {
	a.pruneTraffic()
	b, _ := json.Marshal(trafficFile{Proxy: a.trafficDays, App: a.appTrafficDays})
	_ = os.WriteFile(a.trafficPath(), b, 0600)
}

// addTrafficDelta 把核心流量计数器的增量记到今天（核心重启计数器归零时按新值算）。
// 调用方需持有 a.mu；内部用 trafficMu 管流量数据。
func (a *App) addTrafficDelta(upTotal, downTotal int64) {
	a.trafficMu.Lock()
	defer a.trafficMu.Unlock()
	dUp := upTotal - a.trafficBaseUp
	dDown := downTotal - a.trafficBaseDn
	if dUp < 0 {
		dUp = upTotal
	}
	if dDown < 0 {
		dDown = downTotal
	}
	a.trafficBaseUp, a.trafficBaseDn = upTotal, downTotal
	if dUp == 0 && dDown == 0 {
		return
	}
	today := time.Now().Format("2006-01-02")
	if a.trafficDays == nil {
		a.trafficDays = map[string]trafficDay{}
	}
	d := a.trafficDays[today]
	d.Up += dUp
	d.Down += dDown
	a.trafficDays[today] = d
	if time.Since(a.trafficSaveAt) > 30*time.Second {
		a.saveTraffic()
		a.trafficSaveAt = time.Now()
	}
}

// addAppTraffic 记软件自己用的流量（订阅更新、出口查询、诊断等），与代理转发分开算
func (a *App) addAppTraffic(up, down int64) {
	if up == 0 && down == 0 {
		return
	}
	a.trafficMu.Lock()
	defer a.trafficMu.Unlock()
	today := time.Now().Format("2006-01-02")
	if a.appTrafficDays == nil {
		a.appTrafficDays = map[string]trafficDay{}
	}
	d := a.appTrafficDays[today]
	d.Up += up
	d.Down += down
	a.appTrafficDays[today] = d
	if time.Since(a.trafficSaveAt) > 30*time.Second {
		a.saveTraffic()
		a.trafficSaveAt = time.Now()
	}
}

func sumDays(days map[string]trafficDay, pred func(string) bool) (up, down int64) {
	for day, d := range days {
		if pred(day) {
			up += d.Up
			down += d.Down
		}
	}
	return up, down
}

// trafficSaveLoop 每 30 秒把流量统计落一次盘（核心空闲时 WS 不推新数据，
// 只靠流量事件触发保存会让文件长时间不更新）
func (a *App) trafficSaveLoop() {
	t := time.NewTicker(30 * time.Second)
	defer t.Stop()
	for range t.C {
		a.trafficMu.Lock()
		a.saveTraffic()
		a.trafficSaveAt = time.Now()
		a.trafficMu.Unlock()
		a.nodeTrafficMu.Lock()
		a.saveNodeTrafficLocked()
		a.nodeTrafficMu.Unlock()
	}
}

func (a *App) todayTraffic() (up, down int64) {
	a.trafficMu.Lock()
	defer a.trafficMu.Unlock()
	today := time.Now().Format("2006-01-02")
	return sumDays(a.trafficDays, func(d string) bool { return d == today })
}

func (a *App) monthTraffic() (up, down int64) {
	a.trafficMu.Lock()
	defer a.trafficMu.Unlock()
	prefix := time.Now().Format("2006-01")
	return sumDays(a.trafficDays, func(d string) bool { return len(d) >= 7 && d[:7] == prefix })
}

func (a *App) todayAppTraffic() (up, down int64) {
	a.trafficMu.Lock()
	defer a.trafficMu.Unlock()
	today := time.Now().Format("2006-01-02")
	return sumDays(a.appTrafficDays, func(d string) bool { return d == today })
}

func (a *App) monthAppTraffic() (up, down int64) {
	a.trafficMu.Lock()
	defer a.trafficMu.Unlock()
	prefix := time.Now().Format("2006-01")
	return sumDays(a.appTrafficDays, func(d string) bool { return len(d) >= 7 && d[:7] == prefix })
}

// ================= 防后门监控：联网白名单 + 联网记录 =================

type netLogEntry struct {
	Time    string `json:"time"`
	Purpose string `json:"purpose"`
	Host    string `json:"host"`
	Blocked bool   `json:"blocked"`
}

// 程序自己联网的白名单：只允许这几类地址。订阅地址是用户自己填的，走订阅那条路单独放行。
// Geo 数据库随程序打包，不联网下载，所以不在清单里。
// cdn.jsdelivr.net 与 jian.loc.cc：v2.3.5 iperf3 按需下载（jsDelivr 镜像仓库与
// 自己域名软件云盘，与应用更新同一套下载源顺序）；哈希钉死在代码里，
// 下载后验哈希才用，不许静默装来路不明的东西。
var netAllowHosts = []string{
	"ipinfo.io", "ip-api.com", "speed.cloudflare.com",
	"cp.cloudflare.com", "www.gstatic.com", "www.google.com", "www.youtube.com",
	"github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com",
	"cdn.jsdelivr.net", "jian.loc.cc", "github.io", "vercel.app",
	"www.baidu.com", "www.cloudflare.com",
	"www.netflix.com", "www.disneyplus.com",
}

func (a *App) netAllowed(host string) bool {
	h := strings.ToLower(host)
	if h == "127.0.0.1" || h == "localhost" || h == "::1" {
		return true // 本机地址
	}
	for _, allow := range netAllowHosts {
		if h == allow || strings.HasSuffix(h, "."+allow) {
			return true
		}
	}
	for _, s := range a.state.Subscriptions {
		if u, err := url.Parse(s.URL); err == nil && strings.EqualFold(u.Hostname(), h) {
			return true
		}
	}
	// 正在用的订阅地址（还没存进列表时，比如第一次导入）
	if u, err := url.Parse(a.state.SubscriptionURL); err == nil && strings.EqualFold(u.Hostname(), h) {
		return true
	}
	return false
}

// logNet 记一条程序自己发起的联网记录（只存内存，最多 100 条）
func (a *App) logNet(purpose, host string, blocked bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.netLog = append(a.netLog, netLogEntry{
		Time: time.Now().Format("15:04:05"), Purpose: purpose, Host: host, Blocked: blocked,
	})
	if len(a.netLog) > 100 {
		a.netLog = a.netLog[len(a.netLog)-100:]
	}
	if blocked {
		a.netBlocked++
	}
}

// countReader 统计读到的下行字节数（软件自己用的流量）
type countReader struct {
	rc  io.ReadCloser
	app *App
}

func (c *countReader) Read(p []byte) (int, error) {
	n, err := c.rc.Read(p)
	if n > 0 {
		c.app.addAppTraffic(0, int64(n))
	}
	return n, err
}

func (c *countReader) Close() error { return c.rc.Close() }

// checkedTransport 程序自己发请求用的 Transport：先查白名单、记一条联网记录，
// 不在白名单的直接拦下来；放行的请求统计自身流量。
type checkedTransport struct {
	base       http.RoundTripper
	purpose    string
	app        *App
	extraAllow []string // 这次请求额外放行的域名（如正在导入的订阅地址）
}

func (t *checkedTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	host := req.URL.Hostname()
	allowed := false
	for _, e := range t.extraAllow {
		if strings.EqualFold(e, host) {
			allowed = true
			break
		}
	}
	if !allowed {
		allowed = t.app.netAllowed(host)
	}
	t.app.logNet(t.purpose, host, !allowed)
	if !allowed {
		return nil, fmt.Errorf("联网被拦截：%s 不在白名单内", host)
	}
	resp, err := t.base.RoundTrip(req)
	if err != nil {
		return nil, err
	}
	if resp.Body != nil {
		resp.Body = &countReader{rc: resp.Body, app: t.app}
	}
	if req.ContentLength > 0 {
		t.app.addAppTraffic(req.ContentLength, 0)
	}
	return resp, nil
}

// directClient 程序自己直连外网用的客户端（订阅更新、直连查 IP）
func (a *App) directClient(purpose string, extraAllow []string, timeout time.Duration) *http.Client {
	return &http.Client{
		Transport: &checkedTransport{base: http.DefaultTransport, purpose: purpose, app: a, extraAllow: extraAllow},
		Timeout:   timeout,
	}
}

// proxyClient 程序自己经代理联网用的客户端（出口查询、诊断、真活检测）
func (a *App) proxyClient(purpose string, timeout time.Duration) *http.Client {
	proxyURL, _ := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", a.mixPort))
	return &http.Client{
		Transport: &checkedTransport{
			base:    &http.Transport{Proxy: http.ProxyURL(proxyURL)},
			purpose: purpose, app: a,
		},
		Timeout: timeout,
	}
}

func apiNetLog(w http.ResponseWriter, r *http.Request) {
	app.mu.Lock()
	defer app.mu.Unlock()
	log := app.netLog
	if log == nil {
		log = []netLogEntry{}
	}
	writeJSON(w, map[string]interface{}{"ok": true, "log": log, "blocked": app.netBlocked})
}

// validSubscriptionURL 订阅只走 HTTPS（本地测试地址除外）
func validSubscriptionURL(rawURL string) error {
	u, err := url.Parse(rawURL)
	if err != nil || u.Scheme == "" || u.Host == "" {
		return fmt.Errorf("订阅地址不对，请粘贴完整的 https:// 链接")
	}
	if strings.EqualFold(u.Scheme, "https") {
		return nil
	}
	host := strings.ToLower(u.Hostname())
	if strings.EqualFold(u.Scheme, "http") && (host == "127.0.0.1" || host == "localhost" || host == "::1") {
		return nil // 测试用的本地订阅，不经过网络
	}
	return fmt.Errorf("订阅地址必须用 https://，http:// 是明文传输，订阅内容会被人看到")
}

// ================= 节点真活检测 =================

type nodeHealth struct {
	Delay   int    `json:"delay"`    // 中位延迟毫秒，-1 表示超时
	Jitter  int    `json:"jitter"`   // 抖动毫秒（3 次探测的最大差值）
	Loss    int    `json:"loss"`     // 3 次里丢了几次
	Alive   bool   `json:"alive"`    // 真拉数据通了
	FetchMs int    `json:"fetch_ms"` // 真拉数据的耗时毫秒，-1 表示没测
	Method  string `json:"method"`   // 延迟用的方法：CONNECT / TCP / ICMP
	Reason  string `json:"reason"`   // 延迟失败的原因（超时/控制器连不上/测速地址不通…）
}

var healthMu sync.Mutex

// probeDelay3 对一个节点做 3 次延迟探测，返回中位延迟、抖动、丢包数，
// 以及中位那次用的方法与失败原因（3 次全失败时取第一次的原因）。
func (a *App) probeDelay3(name string, b *delayBatch) (delay, jitter, loss int, method, reason string) {
	results := make([]delayResult, 3)
	var wg sync.WaitGroup
	for i := 0; i < 3; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			results[i] = a.delayNode(name, b)
		}(i)
	}
	wg.Wait()
	var ok []delayResult
	for _, v := range results {
		if v.MS >= 0 {
			ok = append(ok, v)
		}
	}
	loss = 3 - len(ok)
	if len(ok) == 0 {
		return -1, 0, loss, results[0].Method, results[0].Reason
	}
	sort.Slice(ok, func(i, j int) bool { return ok[i].MS < ok[j].MS })
	mid := ok[len(ok)/2]
	delay = mid.MS
	method = mid.Method
	if len(ok) >= 2 {
		jitter = ok[len(ok)-1].MS - ok[0].MS
	}
	return delay, jitter, loss, method, ""
}

// fetchViaProxyTimeout：真活检测里经节点真拉一次数据的超时（v2.3.2：5 秒→3 秒；
// 3 秒还拉不回 204 的节点基本不可用，等 5 秒只是拖慢整批测速）。
const fetchViaProxyTimeout = 3 * time.Second

// fetchViaProxy 经当前选中节点的代理真拉一次小数据（测速地址，默认 Google 204）
func (a *App) fetchViaProxy() (int, bool) {
	client := a.proxyClient("真活检测", fetchViaProxyTimeout)
	start := time.Now()
	resp, err := client.Get(a.effectiveDelayURL())
	if err != nil {
		return -1, false
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, resp.Body)
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return -1, false
	}
	return int(time.Since(start).Milliseconds()), true
}

// tcpDialFailedReason：延迟失败原因是否证明“直连节点服务器失败”。
// 自动模式两种都失败时原因是 "TCP …；CONNECT …"（v2.3.3 起 TCP 优先）；
// TCP 模式失败时原因就是 "TCP …"。
// 这时节点服务器本身连不上，真拉数据也不可能通，apiHealth 的逐个真拉可以跳过
// （v2.3.2 修测速卡死：死节点每轮省一次 3 秒真拉等待；TCP 没试过——比如 Hy2
// 跳跃端口——时原因里没有 TCP 标记，不跳过，照常真拉一次才定生死）。
func tcpDialFailedReason(reason string) bool {
	return strings.HasPrefix(reason, "TCP ") || strings.Contains(reason, "；TCP ")
}

func apiHealth(w http.ResponseWriter, r *http.Request) {
	healthMu.Lock()
	defer healthMu.Unlock()
	if !app.running {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "代理未开启"})
		return
	}
	names := append(append([]string{}, app.proxies...), autoGroupName)
	// 先并发做 3 次延迟探测（同一批共享一次“测速地址直连”诊断）
	batch := &delayBatch{}
	type probeRes struct {
		name string
		h    nodeHealth
	}
	ch := make(chan probeRes, len(names))
	for _, n := range names {
		go func(n string) {
			d, j, l, m, r := app.probeDelay3(n, batch)
			ch <- probeRes{n, nodeHealth{Delay: d, Jitter: j, Loss: l, FetchMs: -1, Method: m, Reason: r}}
		}(n)
	}
	health := map[string]nodeHealth{}
	for i := 0; i < len(names); i++ {
		pr := <-ch
		health[pr.name] = pr.h
	}
	// 再逐个节点真拉一次数据（要切节点，测完恢复原来的）。
	// 切节点是全局状态，只能串行；死节点（延迟已证明服务器直连失败）跳过真拉，
	// 不然每个死节点白等 3 秒，节点一多整批测速就卡死（v2.3.2）。
	orig := app.state.SelectedNode
	for _, n := range app.proxies {
		h := health[n]
		if h.Delay < 0 && tcpDialFailedReason(h.Reason) {
			h.Alive = false
			h.FetchMs = -1
			health[n] = h
			continue
		}
		if err := app.ctlSelect(n); err != nil {
			h.Alive = false
			health[n] = h
			continue
		}
		time.Sleep(200 * time.Millisecond)
		ms, ok := app.fetchViaProxy()
		h.FetchMs = ms
		h.Alive = ok
		health[n] = h
	}
	if orig != "" {
		_ = app.ctlSelect(orig)
	} else if len(app.proxies) > 0 {
		_ = app.ctlSelect(app.proxies[0])
	}
	// 自动选择组没有真拉数据：延迟通就算活
	if h, ok := health[autoGroupName]; ok {
		h.Alive = h.Delay >= 0
		health[autoGroupName] = h
	}
	// 测速结果顺手记进稳定性记录（B1；策略组不记）
	for _, n := range names {
		if n == autoGroupName {
			continue
		}
		app.recordStability(n, health[n].Delay)
	}
	writeJSON(w, map[string]interface{}{"ok": true, "health": health})
}

// ================= 出口信息 =================

type egressResult struct {
	OK      bool   `json:"ok"`
	Node    string `json:"node"`
	IP      string `json:"ip"`
	Country string `json:"country"`
	Org     string `json:"org"`
	Source  string `json:"source"` // v2.3.7：这次归属是哪个源查到的
}

// maskIP IP 默认只显示一部分
func maskIP(ip string) string {
	if strings.Contains(ip, ":") {
		parts := strings.Split(ip, ":")
		if len(parts) >= 2 {
			return parts[0] + ":" + parts[1] + ":*:*:*:*:*:*"
		}
		return ip
	}
	parts := strings.Split(ip, ".")
	if len(parts) == 4 {
		return parts[0] + "." + parts[1] + ".*.*"
	}
	return ip
}

func (a *App) queryEgressViaProxy(rawURL string, timeout time.Duration) ([]byte, error) {
	client := a.proxyClient("出口查询", timeout)
	resp, err := client.Get(rawURL)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("状态码 %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 64*1024))
}

func apiEgress(w http.ResponseWriter, r *http.Request) {
	if !app.running {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "代理未开启"})
		return
	}
	app.mu.Lock()
	if app.egressCache != nil && time.Since(app.egressAt) < 5*time.Minute {
		cached := *app.egressCache
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": true, "egress": cached})
		return
	}
	node := app.state.SelectedNode
	app.mu.Unlock()
	// v2.3.7：第 7 项——照抄 FlClash 的 6 个源轮着查，第一个查到的为准；
	// 都查不到就留空，不报错（界面显示“出口归属未知”）
	res, _, _ := lookupEgressGeo(app.effectiveLanguage(), func(rawURL string) ([]byte, error) {
		return app.queryEgressViaProxy(rawURL, 8*time.Second)
	})
	res.Node = node
	app.mu.Lock()
	app.egressCache = &res
	app.egressAt = time.Now()
	app.mu.Unlock()
	writeJSON(w, map[string]interface{}{"ok": true, "egress": res})
}

// ================= 一键诊断 =================

type diagItem struct {
	Name   string `json:"name"`
	OK     bool   `json:"ok"`
	Detail string `json:"detail"`
}

func errMsgShort(err error) string {
	if err == nil {
		return "失败"
	}
	s := err.Error()
	if len(s) > 40 {
		s = s[:40] + "…"
	}
	return s
}

func (a *App) getViaProxy(rawURL string, timeout time.Duration) (int, int64, error) {
	client := a.proxyClient("诊断", timeout)
	start := time.Now()
	_ = start
	resp, err := client.Get(rawURL)
	if err != nil {
		return 0, 0, err
	}
	defer resp.Body.Close()
	n, _ := io.Copy(io.Discard, resp.Body)
	return resp.StatusCode, n, nil
}

func apiDiag(w http.ResponseWriter, r *http.Request) {
	if !app.running {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "代理未开启"})
		return
	}
	node := app.state.SelectedNode
	results := map[string]diagItem{}
	var mu sync.Mutex
	add := func(it diagItem) {
		mu.Lock()
		results[it.Name] = it
		mu.Unlock()
	}
	var wg sync.WaitGroup
	// 1. 网站连通性
	sites := []struct{ name, url string }{
		{"谷歌", "https://www.google.com/"},
		{"YouTube", "https://www.youtube.com/"},
		{"GitHub", "https://github.com/"},
		{"百度", "https://www.baidu.com/"},
		{"Cloudflare", "https://www.cloudflare.com/"},
	}
	for _, s := range sites {
		wg.Add(1)
		go func(s struct{ name, url string }) {
			defer wg.Done()
			start := time.Now()
			code, _, err := app.getViaProxy(s.url, 10*time.Second)
			ms := time.Since(start).Milliseconds()
			if err != nil {
				add(diagItem{s.name, false, "打不开（" + errMsgShort(err) + "）"})
				return
			}
			if code >= 200 && code < 400 {
				add(diagItem{s.name, true, fmt.Sprintf("能打开（%d，%d ms）", code, ms)})
			} else {
				add(diagItem{s.name, false, fmt.Sprintf("状态码 %d", code)})
			}
		}(s)
	}
	// 2. 流媒体解锁（启发式，只报能测到的，仅供参考）
	streams := []struct{ name, url string }{
		{"Netflix", "https://www.netflix.com/title/70143836"},
		{"Disney+", "https://www.disneyplus.com/"},
	}
	for _, s := range streams {
		wg.Add(1)
		go func(s struct{ name, url string }) {
			defer wg.Done()
			code, _, err := app.getViaProxy(s.url, 10*time.Second)
			if err != nil {
				add(diagItem{s.name + " 解锁", false, "打不开（可能未解锁，仅供参考）"})
				return
			}
			if code == 200 {
				add(diagItem{s.name + " 解锁", true, "能打开内容页，疑似解锁（仅供参考）"})
			} else {
				add(diagItem{s.name + " 解锁", false, fmt.Sprintf("状态码 %d，疑似未解锁（仅供参考）", code)})
			}
		}(s)
	}
	// 3. WebRTC 泄漏：直连 IP 与代理 IP 对比（完整检测需在浏览器里做）
	wg.Add(1)
	go func() {
		defer wg.Done()
		directIP := ""
		func() {
			client := app.directClient("诊断", nil, 8*time.Second)
			resp, err := client.Get("https://ipinfo.io/json")
			if err != nil {
				return
			}
			defer resp.Body.Close()
			var v struct {
				IP string `json:"ip"`
			}
			b, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
			if json.Unmarshal(b, &v) == nil {
				directIP = v.IP
			}
		}()
		proxyIP := ""
		if b, err := app.queryEgressViaProxy("https://ipinfo.io/json", 8*time.Second); err == nil {
			var v struct {
				IP string `json:"ip"`
			}
			if json.Unmarshal(b, &v) == nil {
				proxyIP = v.IP
			}
		}
		switch {
		case directIP == "" || proxyIP == "":
			add(diagItem{"WebRTC 泄漏", false, "查不到 IP 对比，无法判断（浏览器里测更准）"})
		case directIP != proxyIP:
			add(diagItem{"WebRTC 泄漏", true, "直连 IP 与代理 IP 不同，未见泄漏"})
		default:
			add(diagItem{"WebRTC 泄漏", false, "直连 IP 与代理 IP 相同，可能泄漏"})
		}
	}()
	// 4. 当前节点下载测速
	wg.Add(1)
	go func() {
		defer wg.Done()
		start := time.Now()
		_, n, err := app.getViaProxy("https://speed.cloudflare.com/__down?bytes=5242880", 30*time.Second)
		if err != nil || n <= 0 {
			add(diagItem{"下载测速", false, "测速失败（" + errMsgShort(err) + "）"})
			return
		}
		secs := time.Since(start).Seconds()
		mbps := float64(n) / secs / 1024 / 1024
		add(diagItem{"下载测速", true, fmt.Sprintf("%.2f MB/s（5 MB，%.1f 秒）", mbps, secs)})
	}()
	done := make(chan struct{})
	go func() {
		wg.Wait()
		close(done)
	}()
	timedOut := false
	select {
	case <-done:
	case <-time.After(60 * time.Second):
		timedOut = true
	}
	// 按固定顺序出结果
	order := []string{"谷歌", "YouTube", "GitHub", "百度", "Cloudflare", "Netflix 解锁", "Disney+ 解锁", "WebRTC 泄漏", "下载测速"}
	items := make([]diagItem, 0, len(order)+1)
	for _, name := range order {
		if it, ok := results[name]; ok {
			items = append(items, it)
		}
	}
	if timedOut {
		items = append(items, diagItem{"诊断超时", false, "部分检查超过 60 秒未返回"})
	}
	// v2.3.7：第 2 项——订阅 YAML 里被核心忽略的键，在诊断里写出来
	app.mu.Lock()
	ignored := append([]string{}, app.configWarnings...)
	app.mu.Unlock()
	writeJSON(w, map[string]interface{}{"ok": true, "node": node, "items": items, "ignored_config_keys": ignored, "at": time.Now().Format("2006-01-02 15:04:05")})
}

// ================= 看门狗 + 断网保护 =================

// watchdogLoop 每 3 秒看一次核心在不在；核心意外退出就自动重启并恢复代理或 TUN。
// 连续 3 次重启失败就停下来，等用户手动开（避免死循环）。
func (a *App) watchdogLoop() {
	t := time.NewTicker(3 * time.Second)
	defer t.Stop()
	restarts := 0
	for range t.C {
		a.mu.Lock()
		running := a.running
		giveUp := a.watchGiveUp
		a.mu.Unlock()
		if !running || giveUp {
			continue
		}
		if a.ctlOK() {
			a.mu.Lock()
			a.watchFails = 0
			a.mu.Unlock()
			restarts = 0
			continue
		}
		a.mu.Lock()
		a.watchFails++
		fails := a.watchFails
		a.mu.Unlock()
		if fails < 3 {
			continue
		}
		logger.Printf("核心连续 %d 次无响应，尝试自动重启", fails)
		// 先停掉残留核心（会恢复原来的系统代理），再按断网保护决定要不要断网
		a.powerOff()
		a.mu.Lock()
		ks := a.state.KillSwitch
		tun := a.state.TunEnabled
		a.mu.Unlock()
		if ks && !tun {
			_ = setSystemProxy("127.0.0.1:1")
			a.mu.Lock()
			a.killDead = true
			a.mu.Unlock()
			logger.Println("断网保护已生效：系统代理指向死端口")
		} else if ks && tun {
			logger.Println("断网保护：TUN 模式下无法用代理断网，只能等核心重启恢复")
		}
		if _, err := a.powerOnWithFallback(); err != nil {
			restarts++
			logger.Printf("核心自动重启失败（第 %d 次）: %v", restarts, err)
			a.mu.Lock()
			a.lastErr = "核心自动重启失败: " + err.Error()
			if restarts >= 3 {
				a.watchGiveUp = true
				a.lastErr += "（已停止自动重启，请手动开启）"
			}
			a.watchFails = 0
			a.mu.Unlock()
			continue
		}
		a.mu.Lock()
		a.killDead = false
		a.watchFails = 0
		a.mu.Unlock()
		restarts = 0
		logger.Println("核心已自动重启，代理恢复")
	}
}

func apiKillSwitch(w http.ResponseWriter, r *http.Request) {
	var req struct {
		On bool `json:"on"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	app.state.KillSwitch = req.On
	app.mu.Unlock()
	app.saveState()
	if !req.On {
		// 关掉时如果断网保护正生效且核心在跑，恢复正常代理
		app.mu.Lock()
		running := app.running
		killDead := app.killDead
		app.mu.Unlock()
		if running && killDead {
			_ = setSystemProxy(fmt.Sprintf("127.0.0.1:%d", app.mixPort))
			app.mu.Lock()
			app.killDead = false
			app.mu.Unlock()
		}
	}
	writeJSON(w, map[string]interface{}{"ok": true, "kill_switch": req.On})
}

// ================= 自定义分流 =================
//
// v2.3.8：自定义规则已升级成结构化 RuleItem（见 ruleset.go）；下面两个
// 旧函数只留作兼容薄层。动作 "PROXY" 不是真实节点/组名，必须翻译成
// 策略组名再写进配置，否则 mihomo -t 报 "proxy [PROXY] not found"，
// 校验失败退回保底规则，之后每次写配置都被这条坏规则拖垮
// （v2.3.5 e2e 第 32 节 5 次校验失败的病根）。
func customRuleLine(cr CustomRule) string {
	it := customRuleToItem(cr)
	if line, ok := ruleItemLine(it, nil, nil); ok {
		return line
	}
	return ""
}

func validCustomRule(cr CustomRule) error {
	return validRuleItem(customRuleToItem(cr), nil, nil)
}

// rewriteAndRestart 重写核心配置；核心在跑就重启生效。
// v2.7.5：走配置守卫（见 configguard.go）——先备份、mihomo -t 校验、
// 应用后查控制器健康，失败自动恢复旧配置并提示。
func (a *App) rewriteAndRestart() error {
	if len(a.proxyMaps) == 0 {
		return nil
	}
	return a.applyConfigGuarded(func() error {
		return a.writeCoreConfig(a.proxyMaps, a.proxies)
	})
}

func apiCustomRules(w http.ResponseWriter, r *http.Request) {
	// v2.3.8 兼容层：老接口仍可用，底层读写同一份 RuleItems
	// （只认 PROCESS-NAME / DOMAIN-SUFFIX 两种，其他类型走 /api/rules）。
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		var rules []CustomRule
		for _, it := range app.effectiveRuleItemsLocked() {
			if cr, ok := ruleItemToCustomRule(it); ok {
				rules = append(rules, cr)
			}
		}
		if rules == nil {
			rules = []CustomRule{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "rules": rules})
		return
	}
	var req struct {
		Action string     `json:"action"` // add | delete
		Index  int        `json:"index"`
		Rule   CustomRule `json:"rule"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	app.migrateLegacyRulesLocked()
	switch req.Action {
	case "add":
		it := normalizeRuleItem(customRuleToItem(req.Rule))
		if err := validRuleItem(it, app.knownTargetNames(), app.ruleSetNameSet()); err != nil {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		app.state.RuleItems = append(app.state.RuleItems, it)
	case "delete":
		// Index 是旧视图（仅 PROCESS-NAME / DOMAIN-SUFFIX）里的下标，
		// 映射回 RuleItems 里的真实下标再删
		real := -1
		seen := 0
		for i, it := range app.state.RuleItems {
			if _, ok := ruleItemToCustomRule(it); !ok {
				continue
			}
			if seen == req.Index {
				real = i
				break
			}
			seen++
		}
		if real < 0 {
			app.mu.Unlock()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "序号不对"})
			return
		}
		app.state.RuleItems = append(app.state.RuleItems[:real], app.state.RuleItems[real+1:]...)
	default:
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
		return
	}
	var rules []CustomRule
	for _, it := range app.state.RuleItems {
		if cr, ok := ruleItemToCustomRule(it); ok {
			rules = append(rules, cr)
		}
	}
	if rules == nil {
		rules = []CustomRule{}
	}
	app.mu.Unlock()
	app.saveState()
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "重写配置失败: " + err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "rules": rules})
}

// ================= 多订阅 =================

func subNameForURL(rawURL string) string {
	if u, err := url.Parse(rawURL); err == nil && u.Host != "" {
		return u.Host
	}
	return rawURL
}

func (a *App) upsertSubscription(rawURL string) {
	name := subNameForURL(rawURL)
	for i, s := range a.state.Subscriptions {
		if s.URL == rawURL {
			a.state.Subscriptions[i].Name = name
			return
		}
	}
	a.state.Subscriptions = append(a.state.Subscriptions, SubEntry{Name: name, URL: rawURL})
}

// switchToSubscription 切换到另一条已保存的订阅（会重启核心）
// v2.7.5：应用前备份配置；应用失败或应用后起不来时恢复旧配置再起，
// 别让磁盘上那份新配置把“旧配置重启”变成“新配置重启”。
func (a *App) switchToSubscription(rawURL string) error {
	a.refreshMu.Lock()
	defer a.refreshMu.Unlock()
	wasRunning := a.running
	if wasRunning {
		a.powerOff()
	}
	if err := a.backupCoreConfig(); err != nil {
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return fmt.Errorf("备份当前配置失败: %v", err)
	}
	if err := a.applySubscription(rawURL); err != nil {
		a.restoreConfigAfterFailedApply()
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return err
	}
	if wasRunning {
		if _, err := a.powerOnWithFallback(); err != nil {
			// 新配置起不来：恢复旧配置再起一次
			a.restoreConfigAfterFailedApply()
			if _, err2 := a.powerOnWithFallback(); err2 != nil {
				return fmt.Errorf("新订阅应用后启动失败，已恢复旧配置（恢复后启动也失败: %v；原错误: %v）", err2, err)
			}
			return fmt.Errorf("新订阅应用后启动失败，已恢复旧配置: %v", err)
		}
	}
	a.discardCoreConfigBackup()
	return nil
}

// applyAggregated 合并全部已保存订阅的节点（按节点名去重），当作当前节点列表
func (a *App) applyAggregated() (int, int, error) {
	a.refreshMu.Lock()
	defer a.refreshMu.Unlock()
	wasRunning := a.running
	if wasRunning {
		a.powerOff()
	}
	// v2.7.5：应用前备份配置；写配置失败或应用后起不来时恢复旧配置。
	if err := a.backupCoreConfig(); err != nil {
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return 0, 0, fmt.Errorf("备份当前配置失败: %v", err)
	}
	var allMaps []interface{}
	var allNames []string
	seen := map[string]bool{}
	duplicates := 0
	failed := 0
	var failures []subFailErr
	for _, s := range a.state.Subscriptions {
		if s.URL == scannedSubURL {
			// 扫码订阅是本地文件，从 scanned.yaml 载入，不联网拉取
			maps, names, err := a.loadScannedNodes()
			if err != nil || len(names) == 0 {
				reason := "扫码节点是空的"
				if err != nil {
					reason = err.Error()
				}
				failed++
				failures = append(failures, subFailErr{URL: s.URL, Err: reason})
				logger.Printf("聚合订阅失败 %s: %v", s.URL, reason)
				continue
			}
			a.mu.Lock()
			a.recordSubMetaLocked(s.URL, len(names), "")
			a.mu.Unlock()
			for i, n := range names {
				if seen[n] {
					duplicates++
					continue
				}
				seen[n] = true
				allMaps = append(allMaps, maps[i])
				allNames = append(allNames, n)
			}
			continue
		}
		proxies, names, userInfo, err := fetchSubscription(s.URL)
		if err != nil {
			failed++
			failures = append(failures, subFailErr{URL: s.URL, Err: err.Error()})
			logger.Printf("聚合订阅失败 %s: %v", s.URL, err)
			continue
		}
		// v2.9.0：聚合里的每条订阅也各自进节点池（按订阅 URL 分 lock）。
		a.refreshNodePool(s.URL, proxies)
		a.mu.Lock()
		a.recordSubMetaLocked(s.URL, len(names), userInfo)
		a.mu.Unlock()
		for i, n := range names {
			if seen[n] {
				duplicates++
				continue
			}
			seen[n] = true
			allMaps = append(allMaps, proxies[i])
			allNames = append(allNames, n)
		}
	}
	if len(allNames) == 0 {
		a.mu.Lock()
		a.lastAggFailures = failures
		a.mu.Unlock()
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return 0, 0, fmt.Errorf("全部订阅都拉取失败")
	}
	if err := a.writeCoreConfig(allMaps, allNames); err != nil {
		a.restoreConfigAfterFailedApply()
		if wasRunning {
			_, _ = a.powerOnWithFallback()
		}
		return 0, 0, err
	}
	a.mu.Lock()
	a.proxies = allNames
	a.proxyMaps = allMaps
	a.state.SubscriptionURL = ""
	a.state.Aggregated = true
	sel, selErr := defaultSelectedNode(a.state.SelectedNode, allNames)
	if selErr != nil {
		a.mu.Unlock()
		return 0, 0, selErr
	}
	a.state.SelectedNode = sel
	a.state.LastUpdatedAt = time.Now().Unix()
	a.mu.Unlock()
	a.saveState()
	logger.Printf("已聚合 %d 条订阅，共 %d 个节点（去重 %d 个）", len(a.state.Subscriptions)-failed, len(allNames), duplicates)
	if wasRunning {
		if _, err := a.powerOnWithFallback(); err != nil {
			// 新配置起不来：恢复旧配置再起一次
			a.restoreConfigAfterFailedApply()
			if _, err2 := a.powerOnWithFallback(); err2 != nil {
				return len(allNames), duplicates, fmt.Errorf("聚合订阅应用后启动失败，已恢复旧配置（恢复后启动也失败: %v；原错误: %v）", err2, err)
			}
			return len(allNames), duplicates, fmt.Errorf("聚合订阅应用后启动失败，已恢复旧配置: %v", err)
		}
	}
	a.discardCoreConfigBackup()
	return len(allNames), duplicates, nil
}

// refreshOneSubscription 只拉一条订阅、更新它的下拉菜单展示信息（节点数、流量头、
// 上次更新时间），不切换、不重启核心。下拉菜单里“更新”点的就是它。
func (a *App) refreshOneSubscription(rawURL string) (int, error) {
	a.refreshMu.Lock()
	defer a.refreshMu.Unlock()
	if rawURL == scannedSubURL {
		// 扫码订阅是本地文件，不用拉取；返回当前节点数并刷新展示信息。
		// UI 点正在用的扫码行会调 refresh-one，这里报错会弹“更新失败”很误导。
		_, names, err := a.loadScannedNodes()
		if err != nil {
			return 0, err
		}
		a.mu.Lock()
		a.recordSubMetaLocked(rawURL, len(names), "")
		a.mu.Unlock()
		a.saveState()
		return len(names), nil
	}
	_, names, userInfo, err := fetchSubscription(rawURL)
	if err != nil {
		return 0, err
	}
	a.mu.Lock()
	a.recordSubMetaLocked(rawURL, len(names), userInfo)
	a.mu.Unlock()
	a.saveState()
	return len(names), nil
}

func apiSubscriptions(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		list := app.state.Subscriptions
		if list == nil {
			list = []SubEntry{}
		}
		// 下拉菜单用的展示字段：显示名、一行小字、是否正在用、打码链接
		now := time.Now().Unix()
		rows := make([]map[string]interface{}, 0, len(list))
		for _, s := range list {
			active := !app.state.Aggregated && s.URL == app.state.SubscriptionURL
			rows = append(rows, map[string]interface{}{
				"name":           subDisplayName(s.Name, s.URL),
				"url":            s.URL,
				"url_masked":     subMaskURL(s.URL),
				"line":           subBuildLine(s.NodeCount, parseSubUserInfo(s.UserInfo), s.LastUpdatedAt, now),
				"active":         active,
				"node_count":     s.NodeCount,
				"last_updated":   s.LastUpdatedAt,
				"browser_import": s.BrowserImport,
				"needs_reverify": s.NeedsReverify,
			})
		}
		writeJSON(w, map[string]interface{}{
			"ok": true, "list": list, "rows": rows,
			"active_url": app.state.SubscriptionURL, "aggregated": app.state.Aggregated,
		})
		return
	}
	var req struct {
		Action string `json:"action"` // switch | remove | aggregate | refresh-one
		URL    string `json:"url"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	switch req.Action {
	case "refresh-one":
		if req.URL == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有订阅地址"})
			return
		}
		count, err := app.refreshOneSubscription(req.URL)
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "count": count})
	case "switch":
		if req.URL == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有订阅地址"})
			return
		}
		if err := app.switchToSubscription(req.URL); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "count": len(app.proxies)})
	case "remove":
		removedScanned := req.URL == scannedSubURL
		app.mu.Lock()
		kept := app.state.Subscriptions[:0]
		for _, s := range app.state.Subscriptions {
			if s.URL != req.URL {
				kept = append(kept, s)
			}
		}
		// 注意：kept 复用原切片，删完要把尾巴清掉，避免残留
		app.state.Subscriptions = kept
		app.mu.Unlock()
		if removedScanned {
			// 删扫码条目时把本地节点文件一起删掉（正在跑的代理不动，
			// 照普通订阅删除的行为，不杀正在跑的代理）
			_ = os.Remove(app.scannedPath())
		}
		app.saveState()
		writeJSON(w, map[string]interface{}{"ok": true})
	case "aggregate":
		app.mu.Lock()
		n := len(app.state.Subscriptions)
		app.mu.Unlock()
		if n < 2 {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "至少要保存 2 条订阅才能聚合"})
			return
		}
		count, dup, err := app.applyAggregated()
		if err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, map[string]interface{}{"ok": true, "count": count, "duplicates": dup})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
	}
}

// ================= 本机连接记录 =================

type connEntry struct {
	ID        string `json:"id"`
	Host      string `json:"host"`
	Rule      string `json:"rule"`
	Chains    string `json:"chains"`
	Upload    int64  `json:"upload"`
	Download  int64  `json:"download"`
	UpSpeed   int64  `json:"up_speed"`
	DownSpeed int64  `json:"down_speed"`
	Duration  int64  `json:"duration"` // 秒
	Network   string `json:"network"`
}

// connLoop 已搬进 MihomoCore（见 mihomo_core.go，2b 步骤 ②；
// 500ms 轮询、WS 拨失败睡 2 秒、节点流量累计副作用全部原样保留）。

// apiConnections：连接记录取数改调 Core.Connections()（2b 步骤 ②）。
// 注意：coreapi.Connection 没有 network 字段，界面不展示它（见 ui.html
// refreshConnections），这里转回 connEntry 时 network 置空；MCP 的
// /connections 仍直接读适配器维护的缓存（v235.go），字段齐全。
func apiConnections(w http.ResponseWriter, r *http.Request) {
	// DELETE 走断开（全部）：/api/connections/{id} 由 main.go 里注册的
	// 子树路由 /api/connections/ 分给 apiCloseConnection。
	if r.Method == http.MethodDelete {
		apiCloseConnection(w, r)
		return
	}
	app.mu.Lock()
	running := app.running
	app.mu.Unlock()
	if !running {
		writeJSON(w, map[string]interface{}{"ok": true, "running": false, "connections": []connEntry{}})
		return
	}
	conns, err := app.currentCore().Connections(context.Background())
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	now := time.Now()
	list := make([]connEntry, 0, len(conns))
	for _, c := range conns {
		dur := int64(now.Sub(c.StartedAt).Seconds())
		if dur < 0 {
			dur = 0
		}
		list = append(list, connEntry{
			ID: c.ID, Host: c.Host, Rule: c.Rule,
			Chains: strings.Join(c.Chains, " → "),
			Upload: c.Upload, Download: c.Download,
			UpSpeed: c.UpSpeed, DownSpeed: c.DownSpeed,
			Duration: dur,
		})
	}
	writeJSON(w, map[string]interface{}{"ok": true, "running": true, "connections": list})
}

// apiCloseConnection：断开一条或全部连接（2.7.1，参考 Clash Verge 的连接页）。
// DELETE /api/connections/{id} 断开一条，DELETE /api/connections 断开全部。
// 直接调 mihomo 控制器：组合适配器（jc-core 在用时）的 front 就是 mihomo，
// 控制器只要代理在跑就一直在；jc-core 引擎本身没有连接表，不走它。
// closeConnection：关一条连接（id 为空关全部；v2.8.0 MCP close_connection
// 与 REST /api/connections 共用）。代理没开返回错误。
func (a *App) closeConnection(id string) error {
	a.mu.Lock()
	running := a.running
	a.mu.Unlock()
	if !running {
		return fmt.Errorf("代理未开启")
	}
	path := "/connections"
	if id != "" {
		path = "/connections/" + url.PathEscape(id)
	}
	if _, err := a.ctlReq(http.MethodDelete, path, nil); err != nil {
		return err
	}
	return nil
}

func apiCloseConnection(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodDelete {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "仅支持 DELETE"})
		return
	}
	id := strings.Trim(strings.TrimPrefix(r.URL.Path, "/api/connections"), "/")
	if err := app.closeConnection(id); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true})
}
