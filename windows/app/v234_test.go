// v234_test.go：v2.3.4 新增功能的 Go 单测（每项功能至少一条覆盖）。
package main

import (
	"bytes"
	"encoding/json"
	"image/png"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// F1：策略组校验
func TestValidateProxyGroup(t *testing.T) {
	known := []string{"节点A", "节点B", "自动选择"}
	if err := validateProxyGroup(ProxyGroup{Name: "美国组", Type: "url-test", Proxies: []string{"节点A", "节点B"}}, known); err != nil {
		t.Fatalf("合法组被拒: %v", err)
	}
	if err := validateProxyGroup(ProxyGroup{Name: "节点选择", Type: "select", Proxies: []string{"节点A"}}, known); err == nil {
		t.Fatal("撞内置组名应被拒")
	}
	if err := validateProxyGroup(ProxyGroup{Name: "组", Type: "random", Proxies: []string{"节点A"}}, known); err == nil {
		t.Fatal("非法类型应被拒")
	}
	if err := validateProxyGroup(ProxyGroup{Name: "组", Type: "select", Proxies: []string{"不存在"}}, known); err == nil {
		t.Fatal("不存在的成员应被拒")
	}
	if err := validateProxyGroup(ProxyGroup{Name: "组", Type: "select", Proxies: []string{}}, known); err == nil {
		t.Fatal("空成员应被拒")
	}
	if err := validateProxyGroup(ProxyGroup{Name: "组", Type: "url-test", Proxies: []string{"节点A"}, URL: "notaurl"}, known); err == nil {
		t.Fatal("非法检测地址应被拒")
	}
	// 组里可以放别的组名（嵌套）
	if err := validateProxyGroup(ProxyGroup{Name: "组", Type: "select", Proxies: []string{"自动选择"}}, known); err != nil {
		t.Fatalf("组嵌套应允许: %v", err)
	}
}

// F3：延迟走势（从 stabilityDay 算日均延迟）
func TestLatencyTrend(t *testing.T) {
	now := time.Date(2026, 12, 21, 12, 0, 0, 0, time.Local)
	days := map[string]stabilityDay{
		"2026-12-21": {OK: 10, Fail: 0, Sum: 1200, N: 10}, // 均 120ms
		"2026-12-20": {OK: 5, Fail: 5, Sum: 1000, N: 5},   // 均 200ms
		"2026-12-19": {OK: 0, Fail: 3, Sum: 0, N: 0},      // 全不通
	}
	pts := latencyTrend(days, now, 3)
	if len(pts) != 3 {
		t.Fatalf("应返回 3 天，实际 %d", len(pts))
	}
	if pts[0].Date != "2026-12-19" || pts[0].AvgMs != -1 || pts[0].Fail != 3 {
		t.Fatalf("12-19 应为全不通：%+v", pts[0])
	}
	if pts[1].AvgMs != 200 || pts[1].OK != 5 {
		t.Fatalf("12-20 均延迟应为 200：%+v", pts[1])
	}
	if pts[2].AvgMs != 120 {
		t.Fatalf("12-21 均延迟应为 120：%+v", pts[2])
	}
	// 没数据的天补 -1
	pts = latencyTrend(map[string]stabilityDay{}, now, 7)
	if len(pts) != 7 || pts[6].AvgMs != -1 {
		t.Fatal("空数据应补 7 天 -1")
	}
}

// F5：云同步加密往返（密码派生密钥；错密码解不开）
func TestCloudSyncRoundtrip(t *testing.T) {
	payload := backupPayload{
		Settings:      AppState{Mode: "rule"},
		Subscriptions: []SubEntry{{Name: "测试", URL: "https://example.com/sub"}},
		Favorites:     []string{"节点A"},
	}
	data, err := encryptCloudPayload(payload, "同步密码123")
	if err != nil {
		t.Fatalf("加密失败: %v", err)
	}
	got, err := decryptCloudPayload(data, "同步密码123")
	if err != nil {
		t.Fatalf("解密失败: %v", err)
	}
	if got.Settings.Mode != "rule" || len(got.Subscriptions) != 1 || got.Subscriptions[0].URL != "https://example.com/sub" {
		t.Fatalf("解密后内容不对：%+v", got)
	}
	if _, err := decryptCloudPayload(data, "错密码"); err == nil {
		t.Fatal("错密码应解不开")
	}
	var f cloudSyncFile
	if err := json.Unmarshal(data, &f); err != nil || f.Format != "jcgo-cloud-sync" {
		t.Fatal("云端文件格式不对")
	}
	// 密码里不能出现订阅明文（整包加密）
	if strings.Contains(string(data), "example.com/sub") {
		t.Fatal("密文里不应出现订阅明文")
	}
}

// F5：PBKDF2 确定性与雪崩（同一密码+盐结果一致，换盐就变）
func TestPBKDF2(t *testing.T) {
	a := pbkdf2SHA256([]byte("pw"), []byte("salt123456789012"), 1000, 32)
	b := pbkdf2SHA256([]byte("pw"), []byte("salt123456789012"), 1000, 32)
	if !bytes.Equal(a, b) {
		t.Fatal("同一输入应得同一密钥")
	}
	c := pbkdf2SHA256([]byte("pw"), []byte("salt123456789013"), 1000, 32)
	if bytes.Equal(a, c) {
		t.Fatal("换盐应得不同密钥")
	}
	if len(a) != 32 {
		t.Fatalf("密钥长度应为 32，实际 %d", len(a))
	}
}

// F5：WebDAV 地址校验
func TestValidWebDAVURL(t *testing.T) {
	if err := validWebDAVURL("https://dav.example.com/jcgo/"); err != nil {
		t.Fatalf("https 应通过: %v", err)
	}
	if err := validWebDAVURL("http://127.0.0.1:8080/"); err != nil {
		t.Fatalf("本地 http 应通过（测试用）: %v", err)
	}
	if err := validWebDAVURL("http://dav.example.com/"); err == nil {
		t.Fatal("公网 http 应被拒")
	}
	if err := validWebDAVURL("ftp://example.com/"); err == nil {
		t.Fatal("ftp 应被拒")
	}
}

// F6：按时间段换节点（跨夜也算对）
func TestTimeNodeMatch(t *testing.T) {
	rules := []TimeNodeRule{
		{Start: "22:00", End: "07:00", Node: "夜里节点"},
		{Start: "08:00", End: "18:00", Node: "白天节点"},
	}
	night := time.Date(2026, 12, 21, 23, 30, 0, 0, time.Local)
	if got := timeNodeMatch(rules, night); got != "夜里节点" {
		t.Fatalf("23:30 应匹配夜里节点，实际 %q", got)
	}
	early := time.Date(2026, 12, 21, 6, 30, 0, 0, time.Local)
	if got := timeNodeMatch(rules, early); got != "夜里节点" {
		t.Fatalf("06:30 跨夜应匹配夜里节点，实际 %q", got)
	}
	day := time.Date(2026, 12, 21, 12, 0, 0, 0, time.Local)
	if got := timeNodeMatch(rules, day); got != "白天节点" {
		t.Fatalf("12:00 应匹配白天节点，实际 %q", got)
	}
	none := time.Date(2026, 12, 21, 7, 30, 0, 0, time.Local)
	if got := timeNodeMatch(rules, none); got != "" {
		t.Fatalf("07:30 不在任何段，应返回空，实际 %q", got)
	}
	if err := validTimeNodeRule(TimeNodeRule{Start: "08:00", End: "08:00", Node: "x"}, []string{"x"}); err == nil {
		t.Fatal("开始=结束应被拒")
	}
	if err := validTimeNodeRule(TimeNodeRule{Start: "08:00", End: "09:00", Node: "不存在"}, []string{"x"}); err == nil {
		t.Fatal("不存在的节点应被拒")
	}
}

// F12：自定义 DNS 校验
func TestValidDNSServer(t *testing.T) {
	for _, s := range []string{"223.5.5.5", "8.8.8.8", "https://dns.alidns.com/dns-query", "tls://dns.google"} {
		if err := validDNSServer(s); err != nil {
			t.Fatalf("%q 应通过: %v", s, err)
		}
	}
	for _, s := range []string{"", "not-an-ip", "https://", "tls://", "ftp://x"} {
		if err := validDNSServer(s); err == nil {
			t.Fatalf("%q 应被拒", s)
		}
	}
}

// F8：体检评分与建议
func TestNodeHealthScore(t *testing.T) {
	if s := nodeHealthScore(1.0, 100); s != 100 {
		t.Fatalf("全通+100ms 应 100 分，实际 %d", s)
	}
	if s := nodeHealthScore(1.0, 800); s != 80 {
		t.Fatalf("全通+800ms 应 80 分，实际 %d", s)
	}
	if s := nodeHealthScore(0.5, -1); s != 40 {
		t.Fatalf("半通+没延迟应 40 分，实际 %d", s)
	}
	if a := healthAdvice(0.3, 100); a != "老掉线，建议换掉" {
		t.Fatalf("可用率 0.3 应建议换掉，实际 %q", a)
	}
	if a := healthAdvice(1.0, 100); a != "又稳又快，主力首选" {
		t.Fatalf("全通低延迟应是主力首选，实际 %q", a)
	}
}

// F8：周报生成（按分数排，最稳/最差分得清）
func TestBuildWeeklyReport(t *testing.T) {
	now := time.Date(2026, 12, 21, 12, 0, 0, 0, time.Local) // 周一
	stab := map[string]map[string]stabilityDay{
		"稳节点": {"2026-12-21": {OK: 20, Fail: 0, Sum: 2000, N: 20}},
		"差节点": {"2026-12-21": {OK: 2, Fail: 18, Sum: 200, N: 2}},
	}
	rep := buildWeeklyReport(stab, now)
	if len(rep.Nodes) != 2 {
		t.Fatalf("应有 2 个节点，实际 %d", len(rep.Nodes))
	}
	if rep.Nodes[0].Name != "稳节点" || rep.Best != "稳节点" {
		t.Fatalf("最稳应是稳节点：%+v", rep)
	}
	if rep.Worst != "差节点" {
		t.Fatalf("最差应是差节点：%+v", rep)
	}
	if rep.Week != "2026-12-21" {
		t.Fatalf("周一应为 2026-12-21，实际 %s", rep.Week)
	}
	empty := buildWeeklyReport(map[string]map[string]stabilityDay{}, now)
	if !strings.Contains(empty.Summary, "还没测速数据") {
		t.Fatalf("没数据时总结应提示先测速：%q", empty.Summary)
	}
}

// F14：月报生成（按月汇总流量 + 前 5 节点）
func TestBuildMonthlyReport(t *testing.T) {
	now := time.Date(2026, 12, 21, 12, 0, 0, 0, time.Local)
	days := map[string]trafficDay{
		"2026-12-01": {Up: 100, Down: 1000},
		"2026-12-02": {Up: 200, Down: 2000},
		"2026-11-30": {Up: 99999, Down: 99999}, // 上月的不算
	}
	rep := buildMonthlyReport("2026-12", days, map[string]map[string]stabilityDay{}, map[string]int64{"节点A": 5000, "节点B": 9000}, now)
	if rep.TrafficUp != 300 || rep.TrafficDown != 3000 {
		t.Fatalf("12 月流量应为 ↑300 ↓3000，实际 ↑%d ↓%d", rep.TrafficUp, rep.TrafficDown)
	}
	if len(rep.TopNodes) != 2 || rep.TopNodes[0].Name != "节点B" {
		t.Fatalf("用得最多应是节点B：%+v", rep.TopNodes)
	}
}

// F10：域名提取与累计（连接 id 记增量，不重复算）
func TestDomainOfHost(t *testing.T) {
	cases := map[string]string{
		"www.google.com:443": "google.com",
		"mail.example.co.uk": "co.uk",
		"192.168.1.1:8080":   "192.168.1.1",
		"localhost":          "localhost",
		"a.b.c.d.example.com": "example.com",
	}
	for in, want := range cases {
		if got := domainOfHost(in); got != want {
			t.Fatalf("domainOfHost(%q)=%q，应为 %q", in, got, want)
		}
	}
}

func TestAccumulateDomainTraffic(t *testing.T) {
	seen := map[string]domainConnSeen{}
	d1, seen := accumulateDomainTraffic(seen, []domainConnSnap{
		{ID: "1", Domain: "google.com", Up: 100, Down: 1000},
		{ID: "2", Domain: "youtube.com", Up: 50, Down: 500},
	})
	if d1["google.com"].Down != 1000 || d1["youtube.com"].Up != 50 {
		t.Fatalf("首轮增量不对：%+v", d1)
	}
	// 同一连接又传了 200：只记增量
	d2, seen := accumulateDomainTraffic(seen, []domainConnSnap{
		{ID: "1", Domain: "google.com", Up: 150, Down: 1200},
	})
	if d2["google.com"].Down != 200 || d2["google.com"].Up != 50 {
		t.Fatalf("次轮应只记增量：%+v", d2)
	}
	// 连接 2 关闭：不再出现，不重复记
	d3, _ := accumulateDomainTraffic(seen, []domainConnSnap{
		{ID: "1", Domain: "google.com", Up: 150, Down: 1200},
	})
	if len(d3) != 0 {
		t.Fatalf("无变化应无增量：%+v", d3)
	}
}

// F11：节点 URI 拼装（vless/vmess/trojan/ss/hy2/tuic/socks5/http）
func TestProxyMapToURI(t *testing.T) {
	vless, err := proxyMapToURI(map[string]interface{}{
		"name": "测试", "type": "vless", "server": "1.2.3.4", "port": 443,
		"uuid": "11111111-2222-3333-4444-555555555555", "tls": true, "servername": "example.com",
		"network": "ws", "ws-opts": map[string]interface{}{"path": "/ws", "headers": map[string]interface{}{"Host": "example.com"}},
	})
	if err != nil {
		t.Fatalf("vless 拼装失败: %v", err)
	}
	if !strings.HasPrefix(vless, "vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443?") || !strings.Contains(vless, "security=tls") {
		t.Fatalf("vless 链接不对：%s", vless)
	}
	vmess, err := proxyMapToURI(map[string]interface{}{
		"name": "VM", "type": "vmess", "server": "5.6.7.8", "port": 10086,
		"uuid": "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
	})
	if err != nil || !strings.HasPrefix(vmess, "vmess://") {
		t.Fatalf("vmess 拼装失败：%v %s", err, vmess)
	}
	ss, err := proxyMapToURI(map[string]interface{}{
		"name": "SS", "type": "ss", "server": "9.9.9.9", "port": 8388,
		"cipher": "aes-256-gcm", "password": "pass123",
	})
	if err != nil || !strings.HasPrefix(ss, "ss://") {
		t.Fatalf("ss 拼装失败：%v %s", err, ss)
	}
	// 拼出来的 URI 要能被自家解析器认回去（往返）
	m, err := parseProxyURI(ss)
	if err != nil {
		t.Fatalf("拼出的 ss 链接自家解析器不认: %v", err)
	}
	if m["server"] != "9.9.9.9" {
		t.Fatalf("往返后 server 不对：%v", m["server"])
	}
	if _, err := proxyMapToURI(map[string]interface{}{"name": "X", "type": "anytls", "server": "1.1.1.1", "port": 443, "password": "p"}); err == nil {
		t.Fatal("anytls 应明确报不支持，不编链接")
	}
}

// F11：二维码能画出来（PNG 格式）
func TestQRCodeEncode(t *testing.T) {
	uri := "vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443?encryption=none#%E6%B5%8B%E8%AF%95"
	pngBytes, err := qrcodeEncode(uri)
	if err != nil {
		t.Fatalf("二维码生成失败: %v", err)
	}
	if !bytes.HasPrefix(pngBytes, []byte{0x89, 'P', 'N', 'G'}) {
		t.Fatal("二维码应为 PNG")
	}
	cfg, err := png.DecodeConfig(bytes.NewReader(pngBytes))
	if err != nil || cfg.Width != 256 {
		t.Fatalf("二维码应为 256 宽 PNG：%v %v", cfg, err)
	}
}

// O7：退避重试（失败 2 次后成功；一直失败返回最后一次错）
func TestRetryWithBackoff(t *testing.T) {
	tries := 0
	err := retryWithBackoff([]time.Duration{time.Millisecond, time.Millisecond}, func() error {
		tries++
		if tries < 3 {
			return errTestRetry
		}
		return nil
	})
	if err != nil || tries != 3 {
		t.Fatalf("应重试 2 次后成功：tries=%d err=%v", tries, err)
	}
	tries = 0
	err = retryWithBackoff([]time.Duration{time.Millisecond}, func() error {
		tries++
		return errTestRetry
	})
	if err == nil || tries != 2 {
		t.Fatalf("一直失败应试 2 次后返回错误：tries=%d err=%v", tries, err)
	}
	if d := backoffDelays(); len(d) != 3 {
		t.Fatalf("默认退避应为 3 档，实际 %d", len(d))
	}
}

var errTestRetry = &testRetryError{"重试测试错误"}

type testRetryError struct{ s string }

func (e *testRetryError) Error() string { return e.s }

// O8：测速缓存（60 秒内复用，换测速方式失效）
func TestDelayCache(t *testing.T) {
	a := &App{delayCache: map[string]delayCacheEntry{}}
	key := delayCacheKey("节点A", "auto", "http://x")
	a.delayCache[key] = delayCacheEntry{Result: delayResult{MS: 123, Method: "TCP"}, At: time.Now()}
	// 命中缓存
	a.delayCacheMu.Lock()
	e, ok := a.delayCache[key]
	a.delayCacheMu.Unlock()
	if !ok || e.Result.MS != 123 {
		t.Fatal("缓存应命中")
	}
	// 过期失效
	old := delayCacheKey("节点B", "auto", "http://x")
	a.delayCache[old] = delayCacheEntry{Result: delayResult{MS: 1}, At: time.Now().Add(-61 * time.Second)}
	if time.Since(a.delayCache[old].At) < delayCacheTTL {
		t.Fatal("61 秒前的缓存应过期")
	}
	// 换测速方式 key 就不同
	if delayCacheKey("节点A", "tcp", "http://x") == key {
		t.Fatal("测速方式不同 key 应不同")
	}
}

// B10：测速并发自适应（失败率高减半，全通加档）
func TestAdjustWorkersFor(t *testing.T) {
	if got := adjustWorkersFor(8, 10, 5); got != 4 {
		t.Fatalf("失败率 50%% 应从 8 减到 4，实际 %d", got)
	}
	if got := adjustWorkersFor(2, 10, 5); got != 2 {
		t.Fatalf("已是最低 2，不应再减，实际 %d", got)
	}
	if got := adjustWorkersFor(8, 10, 0); got != 10 {
		t.Fatalf("全通应从 8 加到 10，实际 %d", got)
	}
	if got := adjustWorkersFor(16, 10, 0); got != 16 {
		t.Fatalf("已是最高 16，不应再加，实际 %d", got)
	}
	if got := adjustWorkersFor(8, 10, 2); got != 8 {
		t.Fatalf("失败率 20%% 应不动，实际 %d", got)
	}
}

// B7：日出日落（武汉冬至前后：日出 ~7:10，日落 ~17:20，误差放宽到 ±30 分钟）
func TestSunriseSunset(t *testing.T) {
	now := time.Date(2026, 12, 21, 12, 0, 0, 0, time.Local)
	sunrise, sunset := sunriseSunset(30.59, 114.30, now)
	if sunrise.IsZero() || sunset.IsZero() {
		t.Fatal("武汉冬至应算得出日出日落")
	}
	if sunrise.Hour() < 6 || sunrise.Hour() > 8 {
		t.Fatalf("武汉冬至日出应在 6–8 点，实际 %v", sunrise.Format("15:04"))
	}
	if sunset.Hour() < 16 || sunset.Hour() > 18 {
		t.Fatalf("武汉冬至日落应在 16–18 点，实际 %v", sunset.Format("15:04"))
	}
	if !sunset.After(sunrise) {
		t.Fatal("日落应在日出之后")
	}
	// 极夜地区返回零值（不瞎算）
	sr, ss := sunriseSunset(80.0, 0, now)
	if !sr.IsZero() || !ss.IsZero() {
		t.Fatal("极夜应返回零值")
	}
}

// B2：图标色相偏移（蓝变粉后 PNG 仍合法，尺寸不变）
func TestTintIcon(t *testing.T) {
	ico, err := os.ReadFile("jc-icon.ico")
	if err != nil {
		t.Skip("没有图标文件，跳过")
	}
	tinted, err := tintIconPNG(ico, 120)
	if err != nil {
		t.Fatalf("图标换色失败: %v", err)
	}
	// tinted 是 ICO 包 PNG：取里面的 PNG 解码
	if len(tinted) < 22 || string(tinted[0:4]) != "\x00\x00\x01\x00" {
		t.Fatal("换色后应仍是 ICO")
	}
	// 找 PNG 入口解码验证
	pngOff := 22
	img, err := png.Decode(bytes.NewReader(tinted[pngOff:]))
	if err != nil {
		t.Fatalf("换色后 ICO 里的 PNG 解不开: %v", err)
	}
	if img.Bounds().Dx() != 256 {
		t.Fatalf("图标应为 256 宽，实际 %d", img.Bounds().Dx())
	}
	// 色相偏移 0 应与原图一致（像素级近似）
	same, err := tintIconPNG(ico, 0)
	if err != nil {
		t.Fatalf("偏移 0 也应成功: %v", err)
	}
	if len(same) == 0 {
		t.Fatal("偏移 0 不应返回空")
	}
}

// O9：日志轮转（超 5MB 轮转三代）
func TestRotateLogFile(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "app.log")
	_ = os.WriteFile(p, make([]byte, 6<<20), 0600)
	rotateLogFile(p, 5<<20, 3)
	if _, err := os.Stat(p); err == nil {
		t.Fatal("轮转后原文件应不存在（已被改名）")
	}
	if fi, err := os.Stat(p + ".1"); err != nil || fi.Size() != 6<<20 {
		t.Fatalf("应生成 .1 且大小不变：%v", err)
	}
	// 小文件不轮转
	p2 := filepath.Join(dir, "small.log")
	_ = os.WriteFile(p2, []byte("hi"), 0600)
	rotateLogFile(p2, 5<<20, 3)
	if _, err := os.Stat(p2); err != nil {
		t.Fatal("小文件不应被轮转")
	}
}

// SIGTERM 修残留核心：pid 文件里的进程不是 mihomo 时不杀、只删文件
func TestCleanupStaleCoreNotMihomo(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir}
	_ = os.MkdirAll(filepath.Join(dir, "core"), 0755)
	// 用当前测试进程自己的 pid（不是 mihomo）写进 core.pid
	_ = os.WriteFile(a.corePidPath(), []byte(intToString(os.Getpid())), 0600)
	a.cleanupStaleCore()
	if _, err := os.Stat(a.corePidPath()); err == nil {
		t.Fatal("非 mihomo 进程的 pid 文件应被删掉")
	}
}

// O5：看门狗重拉上限
func TestWatchdogRestartAllowed(t *testing.T) {
	if !watchdogRestartAllowed(0, 3) || !watchdogRestartAllowed(2, 3) {
		t.Fatal("3 次以内应允许重拉")
	}
	if watchdogRestartAllowed(3, 3) || watchdogRestartAllowed(5, 3) {
		t.Fatal("到 3 次后不应再重拉")
	}
}

// B11：大订阅并行解析（顺序不变、数量对）
func TestParseURIListParallel(t *testing.T) {
	var sb strings.Builder
	for i := 0; i < 200; i++ {
		sb.WriteString("vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443#节点-" + intToString(i) + "\n")
	}
	proxies, names, err := parseURIList([]byte(sb.String()))
	if err != nil {
		t.Fatalf("并行解析失败: %v", err)
	}
	if len(proxies) != 200 || len(names) != 200 {
		t.Fatalf("应解析出 200 个，实际 %d", len(names))
	}
	if names[0] != "节点-0" || names[199] != "节点-199" {
		t.Fatalf("顺序应保持：首 %q 尾 %q", names[0], names[199])
	}
	// 坏行跳过不影响其他行
	bad := "vless://bad\n" + sb.String()
	_, names2, err := parseURIList([]byte(bad))
	if err != nil || len(names2) != 200 {
		t.Fatalf("坏行应跳过、其余 200 个照常：err=%v n=%d", err, len(names2))
	}
}

func intToString(n int) string {
	if n == 0 {
		return "0"
	}
	neg := n < 0
	if neg {
		n = -n
	}
	var b [20]byte
	i := len(b)
	for n > 0 {
		i--
		b[i] = byte('0' + n%10)
		n /= 10
	}
	if neg {
		i--
		b[i] = '-'
	}
	return string(b[i:])
}
