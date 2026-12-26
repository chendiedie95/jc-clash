package main

import (
	"encoding/base64"
	"encoding/json"
	"image"
	"image/color"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/makiuchi-d/gozxing"
	"github.com/makiuchi-d/gozxing/qrcode"
	"github.com/makiuchi-d/gozxing/qrcode/decoder"
)

const (
	testVlessURI  = "vless://550e8400-e29b-41d4-a716-446655440000@1.2.3.4:443?security=tls&sni=example.com#VLESS节点"
	testTrojanURI = "trojan://pass123@1.2.3.4:443?sni=example.com#Trojan节点"
	testHy2URI    = "hysteria2://pass123@1.2.3.4:443?sni=example.com#HY2节点"
	testTuicURI   = "tuic://11111111-2222-3333-4444-555555555555:pass123@1.2.3.4:443?sni=example.com#TUIC节点"
	testAnyTLSURI = "anytls://pass123@1.2.3.4:443?sni=example.com#AnyTLS节点"
	testSocksURI  = "socks5://user:pass123@1.2.3.4:1080#SOCKS节点"
	testHTTPURI   = "http://user:pass123@1.2.3.4:8080#HTTP节点"
	testSubURL    = "https://user:pass123@example.com:443/sub.yaml"
)

func testVmessURI(t *testing.T) string {
	t.Helper()
	v := map[string]interface{}{
		"v": "2", "ps": "VMess节点", "add": "1.2.3.4", "port": "443",
		"id": "11111111-2222-3333-4444-555555555555", "aid": "0",
		"net": "ws", "type": "none", "host": "example.com", "path": "/ws", "tls": "tls",
	}
	b, err := json.Marshal(v)
	if err != nil {
		t.Fatalf("vmess JSON 拼不出来: %v", err)
	}
	return "vmess://" + base64.StdEncoding.EncodeToString(b)
}

func testSSURI(t *testing.T, form int) string {
	t.Helper()
	switch form {
	case 1: // base64(method:password@server:port)
		return "ss://" + base64.StdEncoding.EncodeToString([]byte("aes-256-gcm:pass123@1.2.3.4:8388")) + "#SS节点1"
	case 2: // base64(method:password)@server:port
		return "ss://" + base64.StdEncoding.EncodeToString([]byte("aes-256-gcm:pass123")) + "@1.2.3.4:8388#SS节点2"
	default: // 明文 method:password@server:port
		return "ss://aes-256-gcm:pass123@1.2.3.4:8388#SS节点3"
	}
}

func TestClassifyScanned(t *testing.T) {
	vmess := testVmessURI(t)
	cases := []struct {
		name       string
		raw        string
		wantKind   scanKind
		wantNodes  int
		wantReason string // 只在 scanInvalid 时断言
		wantSubURL string
	}{
		{"vless", testVlessURI, scanNodes, 1, "", ""},
		{"vmess", vmess, scanNodes, 1, "", ""},
		{"trojan", testTrojanURI, scanNodes, 1, "", ""},
		{"ss 形式1", testSSURI(t, 1), scanNodes, 1, "", ""},
		{"ss 形式2", testSSURI(t, 2), scanNodes, 1, "", ""},
		{"ss 形式3", testSSURI(t, 3), scanNodes, 1, "", ""},
		{"hy2", testHy2URI, scanNodes, 1, "", ""},
		{"tuic", testTuicURI, scanNodes, 1, "", ""},
		{"anytls", testAnyTLSURI, scanNodes, 1, "", ""},
		{"socks5", testSocksURI, scanNodes, 1, "", ""},
		{"http 带账号密码", testHTTPURI, scanNodes, 1, "", ""},
		{"https 订阅", testSubURL, scanSubscription, 0, "", testSubURL},
		{"http 本地测试订阅", "http://127.0.0.1:18083/sub.yaml", scanSubscription, 0, "", "http://127.0.0.1:18083/sub.yaml"},
		{"http 带账号密码（本地也当节点）", "http://user:pass123@127.0.0.1:8080#HTTP节点", scanNodes, 1, "", ""},
		{"http 无账号密码", "http://example.com/sub.yaml", scanInvalid, 0, "扫到的不是 https 订阅链接，已拒绝导入", ""},
		{"ssr 明确报错", "ssr://xxxx", scanInvalid, 0, "SSR 协议核心不支持，导不进来", ""},
		{"整条 base64 包一层", base64.StdEncoding.EncodeToString([]byte(testVlessURI)), scanNodes, 1, "", ""},
		{"整条 base64 包两层", base64.StdEncoding.EncodeToString([]byte(base64.StdEncoding.EncodeToString([]byte(testTrojanURI)))), scanNodes, 1, "", ""},
		// sub://（小火箭分享订阅，v2.3.3）：剥头解 base64 后递归分类
		{"sub:// 解出 https 订阅", "sub://" + base64.StdEncoding.EncodeToString([]byte(testSubURL)), scanSubscription, 0, "", testSubURL},
		{"SUB:// 大写也认", "SUB://" + base64.StdEncoding.EncodeToString([]byte(testSubURL)), scanSubscription, 0, "", testSubURL},
		{"sub:// URL-safe 缺 padding", "sub://" + base64.RawURLEncoding.EncodeToString([]byte(testSubURL)), scanSubscription, 0, "", testSubURL},
		{"sub:// 解出单节点", "sub://" + base64.StdEncoding.EncodeToString([]byte(testVlessURI)), scanNodes, 1, "", ""},
		{"sub:// 解出多行节点", "sub://" + base64.StdEncoding.EncodeToString([]byte(testVlessURI + "\n" + testTrojanURI)), scanNodes, 2, "", ""},
		{"sub:// 裸 URL 不编码也认", "sub://" + testSubURL, scanSubscription, 0, "", testSubURL},
		{"sub:// 再包一层 base64（套娃两层）", "sub://" + base64.StdEncoding.EncodeToString([]byte(base64.StdEncoding.EncodeToString([]byte(testVlessURI)))), scanNodes, 1, "", ""},
		{"sub:// 坏 base64 明确报错", "sub://!!!坏base64!!!", scanInvalid, 0, "sub:// 订阅码解不开：不是有效的 base64", ""},
		{"sub:// 空内容", "sub://", scanInvalid, 0, "sub:// 订阅码是空的", ""},
		{"sub:// 解出 http 订阅被拒", "sub://" + base64.StdEncoding.EncodeToString([]byte("http://example.com/sub.yaml")), scanInvalid, 0, "扫到的不是 https 订阅链接，已拒绝导入", ""},
		{"多行两好一坏", testVlessURI + "\n" + testTrojanURI + "\n!!!坏行!!!", scanNodes, 2, "", ""},
		{"多行混订阅链接", testVlessURI + "\n" + testSubURL, scanNodes, 1, "", ""},
		{"垃圾内容", "!!!不是节点码!!!", scanInvalid, 0, "这不是节点码/订阅链接", ""},
		{"空内容", "   \n  ", scanInvalid, 0, "没扫到内容", ""},
	}
	for _, c := range cases {
		out := classifyScanned(c.raw)
		if out.kind != c.wantKind {
			t.Fatalf("%s：kind 得到 %v，想要 %v（reason=%q）", c.name, out.kind, c.wantKind, out.reason)
		}
		if len(out.proxies) != c.wantNodes {
			t.Fatalf("%s：节点数得到 %d，想要 %d", c.name, len(out.proxies), c.wantNodes)
		}
		if c.wantReason != "" && out.reason != c.wantReason {
			t.Fatalf("%s：提示得到 %q，想要 %q", c.name, out.reason, c.wantReason)
		}
		if c.wantSubURL != "" && out.url != c.wantSubURL {
			t.Fatalf("%s：订阅链接得到 %q，想要 %q", c.name, out.url, c.wantSubURL)
		}
	}
	// 多行两好一坏：坏行记进 skipped
	out := classifyScanned(testVlessURI + "\n" + testTrojanURI + "\n!!!坏行!!!")
	if len(out.skipped) != 1 {
		t.Fatalf("多行坏行应跳过 1 行，得到 %d 行：%v", len(out.skipped), out.skipped)
	}
	// 多行混订阅链接：订阅链接记进 skipped
	out = classifyScanned(testVlessURI + "\n" + testSubURL)
	if len(out.skipped) != 1 || !strings.Contains(out.skipped[0], "订阅链接不能和节点码混在一起") {
		t.Fatalf("混订阅链接应跳过并记原因，得到 %v", out.skipped)
	}
	// 节点名：vless 的 # 后名字应保留
	out = classifyScanned(testVlessURI)
	if got := proxyName(out.proxies[0]); got != "VLESS节点" {
		t.Fatalf("vless 节点名得到 %q，想要 VLESS节点", got)
	}
	// vmess 的 ps 应作为名字
	out = classifyScanned(vmess)
	if got := proxyName(out.proxies[0]); got != "VMess节点" {
		t.Fatalf("vmess 节点名得到 %q，想要 VMess节点", got)
	}
}

func TestDecodeBase64Loose(t *testing.T) {
	plain := "vless://uuid@1.2.3.4:443#节点"
	std := base64.StdEncoding.EncodeToString([]byte(plain))
	if got, ok := decodeBase64Loose(std); !ok || got != plain {
		t.Fatalf("标准 base64 解不出来：ok=%v got=%q", ok, got)
	}
	rawURL := base64.RawURLEncoding.EncodeToString([]byte(plain))
	if got, ok := decodeBase64Loose(rawURL); !ok || got != plain {
		t.Fatalf("URL-safe 缺 padding 解不出来：ok=%v got=%q", ok, got)
	}
	if _, ok := decodeBase64Loose("abc"); ok {
		t.Fatalf("太短的串不应解出来")
	}
	if _, ok := decodeBase64Loose("!!!不是base64!!!"); ok {
		t.Fatalf("含非法字符的串不应解出来")
	}
}

// renderQRToImage：把二维码 BitMatrix 画成 image.Gray（测试用编码器，
// 照安卓 QrScan.roundTrip 的教训：带 CHARACTER_SET=UTF-8，中文节点名才不会变 ??）。
func renderQRToImage(t *testing.T, content string) image.Image {
	t.Helper()
	w := qrcode.NewQRCodeWriter()
	hints := map[gozxing.EncodeHintType]interface{}{
		gozxing.EncodeHintType_CHARACTER_SET:      "UTF-8",
		gozxing.EncodeHintType_ERROR_CORRECTION:   decoder.ErrorCorrectionLevel_M,
	}
	matrix, err := w.Encode(content, gozxing.BarcodeFormat_QR_CODE, 300, 300, hints)
	if err != nil {
		t.Fatalf("二维码生成失败: %v", err)
	}
	scale, margin := 4, 4
	wm, hm := matrix.GetWidth(), matrix.GetHeight()
	img := image.NewGray(image.Rect(0, 0, (wm+margin*2)*scale, (hm+margin*2)*scale))
	for y := 0; y < img.Bounds().Dy(); y++ {
		for x := 0; x < img.Bounds().Dx(); x++ {
			img.SetGray(x, y, color.Gray{Y: 255})
		}
	}
	for my := 0; my < hm; my++ {
		for mx := 0; mx < wm; mx++ {
			if matrix.Get(mx, my) {
				for dy := 0; dy < scale; dy++ {
					for dx := 0; dx < scale; dx++ {
						img.SetGray((mx+margin)*scale+dx, (my+margin)*scale+dy, color.Gray{Y: 0})
					}
				}
			}
		}
	}
	return img
}

// TestQRScanRoundTrip：六种内容生成二维码图 → decodeQR → classify，
// 逐种验证（vless、vmess、trojan、ss、hy2、订阅链接）。
func TestQRScanRoundTrip(t *testing.T) {
	contents := []struct {
		name     string
		content  string
		wantKind scanKind
		wantName string
		wantURL  string // 订阅类：解出的订阅链接（sub:// 条目是内层 URL，不是原串）
	}{
		{"vless", testVlessURI, scanNodes, "VLESS节点", ""},
		{"vmess", testVmessURI(t), scanNodes, "VMess节点", ""},
		{"trojan", testTrojanURI, scanNodes, "Trojan节点", ""},
		{"ss", testSSURI(t, 1), scanNodes, "SS节点1", ""},
		{"hy2", testHy2URI, scanNodes, "HY2节点", ""},
		{"订阅链接", testSubURL, scanSubscription, "", testSubURL},
		// sub:// 二维码往返（v2.3.3）：小火箭分享订阅的二维码
		{"sub:// 订阅", "sub://" + base64.StdEncoding.EncodeToString([]byte(testSubURL)), scanSubscription, "", testSubURL},
		{"sub:// 单节点", "sub://" + base64.StdEncoding.EncodeToString([]byte(testVlessURI)), scanNodes, "VLESS节点", ""},
	}
	for _, c := range contents {
		img := renderQRToImage(t, c.content)
		text, err := decodeQR(img)
		if err != nil {
			t.Fatalf("%s：二维码解不出来: %v", c.name, err)
		}
		out := classifyScanned(strings.TrimSpace(text))
		if out.kind != c.wantKind {
			t.Fatalf("%s：分类得到 %v，想要 %v（reason=%q）", c.name, out.kind, c.wantKind, out.reason)
		}
		if c.wantKind == scanNodes {
			if len(out.proxies) != 1 {
				t.Fatalf("%s：节点数得到 %d，想要 1", c.name, len(out.proxies))
			}
			if got := proxyName(out.proxies[0]); got != c.wantName {
				t.Fatalf("%s：节点名得到 %q，想要 %q（中文名编错会变 ??）", c.name, got, c.wantName)
			}
		}
		if c.wantKind == scanSubscription && out.url != c.wantURL {
			t.Fatalf("订阅链接解出来是 %q，想要 %q", out.url, c.wantURL)
		}
	}
}

func TestMergeScannedNodes(t *testing.T) {
	existing := []interface{}{
		map[string]interface{}{"name": "A", "port": 1},
		map[string]interface{}{"name": "B", "port": 2},
	}
	fresh := []interface{}{
		map[string]interface{}{"name": "B", "port": 3},
		map[string]interface{}{"name": "C", "port": 4},
	}
	merged, names := mergeScannedNodes(existing, fresh)
	if len(names) != 3 || names[0] != "A" || names[1] != "B" || names[2] != "C" {
		t.Fatalf("合并后名字得到 %v，想要 [A B C]", names)
	}
	if got := merged[1].(map[string]interface{})["port"]; got != 3 {
		t.Fatalf("同名 B 应被新值覆盖，port 得到 %v，想要 3", got)
	}
}

// newTestScanApp：扫码导入测试用的 App（临时数据目录，mode=global 避开地理库下载）。
func newTestScanApp(t *testing.T) (*App, string) {
	t.Helper()
	dir := t.TempDir()
	if err := os.MkdirAll(filepath.Join(dir, "core"), 0755); err != nil {
		t.Fatalf("建 core 目录失败: %v", err)
	}
	app := &App{dataDir: dir}
	app.state.Mode = "global"
	return app, dir
}

func TestImportScannedNodes(t *testing.T) {
	app, dir := newTestScanApp(t)
	// 第一批：vless + trojan
	out := classifyScanned(testVlessURI + "\n" + testTrojanURI)
	count, selected, warn, err := app.importScannedNodes(out.proxies, out.skipped)
	if err != nil {
		t.Fatalf("第一次导入失败: %v", err)
	}
	if count != 2 || selected != "VLESS节点" {
		t.Fatalf("第一次导入 count=%d selected=%q，想要 2/VLESS节点", count, selected)
	}
	if warn != "" {
		t.Fatalf("第一次导入不应有警告，得到 %q", warn)
	}
	if app.state.SubscriptionURL != scannedSubURL {
		t.Fatalf("当前订阅得到 %q，想要 %q", app.state.SubscriptionURL, scannedSubURL)
	}
	if len(app.proxies) != 2 || app.proxies[0] != "VLESS节点" || app.proxies[1] != "Trojan节点" {
		t.Fatalf("当前节点列表得到 %v", app.proxies)
	}
	if _, err := os.Stat(filepath.Join(dir, "scanned.yaml")); err != nil {
		t.Fatalf("scanned.yaml 没写出来: %v", err)
	}
	// 第二批：同名 VLESS（端口改成 8443，应覆盖）+ 一个新节点
	out2 := classifyScanned("vless://550e8400-e29b-41d4-a716-446655440000@1.2.3.4:8443?security=tls&sni=example.com#VLESS节点\n" + testHy2URI)
	count, selected, _, err = app.importScannedNodes(out2.proxies, out2.skipped)
	if err != nil {
		t.Fatalf("第二次导入失败: %v", err)
	}
	if count != 3 {
		t.Fatalf("第二次导入后总数得到 %d，想要 3（同名覆盖不重复）", count)
	}
	if selected != "VLESS节点" {
		t.Fatalf("第二次导入选中得到 %q，想要 VLESS节点（刚扫的第一个）", selected)
	}
	maps, names, err := app.loadScannedNodes()
	if err != nil || len(names) != 3 {
		t.Fatalf("重读 scanned.yaml 得到 %v/%v", names, err)
	}
	for _, m := range maps {
		if proxyName(m) == "VLESS节点" {
			if port, _ := m.(map[string]interface{})["port"].(int); port != 8443 {
				t.Fatalf("同名 VLESS 端口得到 %v，想要 8443（应被新值覆盖）", port)
			}
		}
	}
	// 切换路径：清掉内存里的列表，applyScannedCurrent 应从文件恢复
	app.proxies = nil
	app.proxyMaps = nil
	if err := app.applyScannedCurrent(); err != nil {
		t.Fatalf("applyScannedCurrent 失败: %v", err)
	}
	if len(app.proxies) != 3 || app.state.SubscriptionURL != scannedSubURL {
		t.Fatalf("切回扫码订阅后列表得到 %v，订阅 %q", app.proxies, app.state.SubscriptionURL)
	}
	// 全坏的节点码：报错，且文件不动
	before, _ := os.ReadFile(filepath.Join(dir, "scanned.yaml"))
	out3 := classifyScanned("!!!坏行!!!")
	_, _, _, err = app.importScannedNodes(out3.proxies, out3.skipped)
	if err == nil {
		t.Fatalf("全坏的节点码应报错")
	}
	after, _ := os.ReadFile(filepath.Join(dir, "scanned.yaml"))
	if string(before) != string(after) {
		t.Fatalf("全坏导入不应改动 scanned.yaml")
	}
}
