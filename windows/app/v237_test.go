package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

// ================= 多语言 =================

func TestNormalizeLanguage(t *testing.T) {
	cases := map[string]string{
		"": "system", "system": "system", "SYSTEM": "system",
		"zh": "zh", "en": "en", "ja": "ja", "es": "es",
		"EN": "en", "JA": "ja", "xx": "system", "de": "system",
	}
	for in, want := range cases {
		if got := normalizeLanguage(in); got != want {
			t.Errorf("normalizeLanguage(%q) = %q, want %q", in, got, want)
		}
	}
}

// TestSystemLanguageMapping：跟随系统语言的映射表（四种语言 + 回落中文）。
func TestSystemLanguageMapping(t *testing.T) {
	// Windows 主语言 ID
	idCases := map[uint16]string{
		0x09: "en", 0x0409: "en", // 英文（0x0409 是 en-US 的完整 LANGID）
		0x04: "zh", 0x0804: "zh", // 中文
		0x11: "ja", 0x0411: "ja", // 日文
		0x0a: "es", 0x040a: "es", // 西班牙文
		0x07: "zh", 0x0407: "zh", // 德文 → 默认中文
		0x0c: "zh", // 法文 → 默认中文
	}
	for id, want := range idCases {
		if got := mapSystemLanguage(id, ""); got != want {
			t.Errorf("mapSystemLanguage(0x%x) = %q, want %q", id, got, want)
		}
	}
	// 环境变量/语言标记前缀（沙箱与 Linux 走这条）
	tagCases := map[string]string{
		"en-US": "en", "en_US.UTF-8": "en", "en": "en",
		"zh-CN": "zh", "zh_CN.UTF-8": "zh", "zh-TW": "zh",
		"ja-JP": "ja", "ja_JP.UTF-8": "ja",
		"es-ES": "es", "es_MX.UTF-8": "es",
		"de-DE": "zh", "fr_FR.UTF-8": "zh", "": "zh",
	}
	for tag, want := range tagCases {
		if got := mapSystemLanguage(0, tag); got != want {
			t.Errorf("mapSystemLanguage(0, %q) = %q, want %q", tag, got, want)
		}
	}
}

// TestLangPackComplete：四套语言包的 key 必须完全一致、没有空串，
// 界面文案全进语言包（缺 key 会在界面上露出来）。
func TestLangPackComplete(t *testing.T) {
	langs := []string{"zh", "en", "ja", "es"}
	base := langPack["zh"]
	for _, lang := range langs {
		pack, ok := langPack[lang]
		if !ok {
			t.Fatalf("缺少 %s 语言包", lang)
		}
		if len(pack) != len(base) {
			t.Errorf("%s 语言包 %d 条，中文包 %d 条，key 数量不一致", lang, len(pack), len(base))
		}
		for k, v := range base {
			got, ok := pack[k]
			if !ok {
				t.Errorf("%s 语言包缺 key %q", lang, k)
				continue
			}
			if strings.TrimSpace(got) == "" {
				t.Errorf("%s 语言包 key %q 是空串", lang, k)
			}
			_ = v
		}
	}
	// 红线：语言包里不许出现“有人用节点提醒”相关文案（任何语言）
	for lang, pack := range langPack {
		for k, v := range pack {
			if strings.Contains(v, "有人用") {
				t.Errorf("%s 语言包 key %q 含禁用文案：%q", lang, k, v)
			}
		}
	}
}

// TestEffectiveLanguage：手动选了就按手动的；跟随系统时按系统语言。
func TestEffectiveLanguage(t *testing.T) {
	a := &App{state: AppState{Language: "ja"}}
	if got := a.effectiveLanguage(); got != "ja" {
		t.Errorf("手动 ja 应生效 ja，得到 %q", got)
	}
	a.state.Language = "es"
	if got := a.effectiveLanguage(); got != "es" {
		t.Errorf("手动 es 应生效 es，得到 %q", got)
	}
	// 跟随系统：LANG 决定
	t.Setenv("LC_ALL", "")
	t.Setenv("LANG", "ja_JP.UTF-8")
	t.Setenv("LANGUAGE", "")
	a.state.Language = "system"
	if got := a.effectiveLanguage(); got != "ja" {
		t.Errorf("系统日文时跟随系统应为 ja，得到 %q", got)
	}
	t.Setenv("LANG", "es_ES.UTF-8")
	if got := a.effectiveLanguage(); got != "es" {
		t.Errorf("系统西语时跟随系统应为 es，得到 %q", got)
	}
	t.Setenv("LANG", "de_DE.UTF-8")
	if got := a.effectiveLanguage(); got != "zh" {
		t.Errorf("系统德文时应回落中文，得到 %q", got)
	}
	// t() 回落：缺 key 返回中文，再缺返回 key 本身
	if got := a.t("proxy_on"); got != langPack["zh"]["proxy_on"] {
		t.Errorf("系统德文下 t(proxy_on) 应为中文，得到 %q", got)
	}
}

func TestAPILanguage(t *testing.T) {
	old := app
	app = &App{state: AppState{Language: "system"}}
	defer func() { app = old }()

	// POST 手动选日语 → 生效 ja，且设置被记住
	body, _ := json.Marshal(map[string]string{"language": "ja"})
	req := httptest.NewRequest(http.MethodPost, "/api/language", bytes.NewReader(body))
	rec := httptest.NewRecorder()
	apiLanguage(rec, req)
	var res map[string]interface{}
	if err := json.Unmarshal(rec.Body.Bytes(), &res); err != nil {
		t.Fatalf("解析失败：%v", err)
	}
	if res["ok"] != true || res["effective"] != "ja" {
		t.Fatalf("POST ja 后应生效 ja，得到 %v", res)
	}
	if app.state.Language != "ja" {
		t.Fatalf("手动选择应持久化到 state.Language，得到 %q", app.state.Language)
	}
	// POST 非法值 → 回落跟随系统
	body, _ = json.Marshal(map[string]string{"language": "xx"})
	req = httptest.NewRequest(http.MethodPost, "/api/language", bytes.NewReader(body))
	rec = httptest.NewRecorder()
	apiLanguage(rec, req)
	if err := json.Unmarshal(rec.Body.Bytes(), &res); err != nil {
		t.Fatalf("解析失败：%v", err)
	}
	if res["language"] != "system" {
		t.Fatalf("非法语言应回落 system，得到 %v", res)
	}
}

// ================= 第 1 项：RPC =================

func TestRPCMethodTable(t *testing.T) {
	seen := map[string]bool{}
	for _, m := range rpcMethodTable {
		if seen[m.Method] {
			t.Errorf("方法表重复：%s", m.Method)
		}
		seen[m.Method] = true
		if m.Category == "" || m.Status == "" {
			t.Errorf("方法 %s 缺 category/status", m.Method)
		}
		// mesh.* / mitm.* 是另一个人的活，v2.3.7 的表里不许出现（不编造）
		if strings.HasPrefix(m.Method, "mesh.") || strings.HasPrefix(m.Method, "mitm.") {
			t.Errorf("方法表不应含 %s（Tailscale/MITM 另有人做）", m.Method)
		}
	}
	for _, want := range []string{"core.hello", "config.validate", "convert.subscription", "convert.encodeLinks", "convert.decodeLinks", "delay.test", "geo.update", "traffic.watch", "engine.state"} {
		if !seen[want] {
			t.Errorf("方法表缺 %s", want)
		}
	}
}

func TestDispatchRPC(t *testing.T) {
	old := app
	app = &App{state: AppState{Language: "zh"}}
	defer func() { app = old }()
	res, err := app.dispatchRPC("core.hello", nil)
	if err != nil {
		t.Fatalf("core.hello 失败：%v", err)
	}
	m, ok := res.(map[string]interface{})
	if !ok || m["version"] != "v"+appVersion {
		t.Fatalf("core.hello 应返回当前版本，得到 %v", res)
	}
	if _, err := app.dispatchRPC("mesh.status", nil); err == nil {
		t.Error("未注册的方法应报错")
	} else if !strings.Contains(err.Error(), "未知") {
		t.Errorf("未知方法错误应含“未知”，得到 %v", err)
	}
	// dns.clearCache：核心没有这接口，应明确报不支持，而不是假装成功
	if _, err := app.dispatchRPC("dns.clearCache", nil); err == nil {
		t.Error("dns.clearCache 应报核心不支持")
	}
}

// ================= 第 2 项：配置兼容 =================

func TestScanConfigYAML(t *testing.T) {
	yamlText := `mixed-port: 7890
mode: rule
proxies:
  - {name: A, type: socks5, server: 127.0.0.1, port: 1080}
some-unknown-key: 123
another-weird-key:
  nested: true
`
	warnings := scanConfigYAML([]byte(yamlText), "zh")
	if len(warnings) != 2 {
		t.Fatalf("应检出 2 个未知键，得到 %v", warnings)
	}
	joined := strings.Join(warnings, " ")
	if !strings.Contains(joined, "some-unknown-key") || !strings.Contains(joined, "another-weird-key") {
		t.Errorf("警告应逐条点名未知键，得到 %v", warnings)
	}
	if strings.Contains(joined, "mixed-port") || strings.Contains(joined, "proxies") {
		t.Errorf("已知键不应出现在警告里：%v", warnings)
	}
	// 不是 YAML 的内容不报错（调用方另行报错），只返回空
	if w := scanConfigYAML([]byte("not yaml at all {{{"), "zh"); len(w) != 0 {
		t.Errorf("非 YAML 应返回空警告，得到 %v", w)
	}
}

// ================= 第 4 项：转换 =================

func TestEncodeDecodeRoundTrip(t *testing.T) {
	// 节点 map 用真实形状（tls bool、servername、reality-opts、ws-opts、
	// alpn 列表等，与订阅解析出来的 map 一致；旧测试用的 "security"
	// 字段不是节点 map 的真实字段，已改掉）。
	proxies := []interface{}{
		map[string]interface{}{"name": "节点-VLESS", "type": "vless", "server": "1.2.3.4", "port": 443, "uuid": "11111111-2222-3333-4444-555555555555", "encryption": "none", "flow": "xtls-rprx-vision", "tls": true, "servername": "example.com", "fingerprint": "chrome", "alpn": []interface{}{"h2", "http/1.1"}, "network": "ws", "ws-opts": map[string]interface{}{"path": "/ws", "headers": map[string]interface{}{"Host": "example.com"}}},
		map[string]interface{}{"name": "节点-VLESS-Reality", "type": "vless", "server": "2001:db8::1", "port": 443, "uuid": "22222222-3333-4444-5555-666666666666", "tls": true, "servername": "www.microsoft.com", "reality-opts": map[string]interface{}{"public-key": "abc123", "short-id": "def456"}},
		map[string]interface{}{"name": "节点-VMess", "type": "vmess", "server": "5.6.7.8", "port": 443, "uuid": "33333333-4444-5555-6666-777777777777", "alterId": 0, "cipher": "auto", "network": "ws", "tls": true, "servername": "vm.example.com", "fingerprint": "firefox", "ws-opts": map[string]interface{}{"path": "/vm", "headers": map[string]interface{}{"Host": "vm.example.com"}}},
		map[string]interface{}{"name": "节点-Trojan", "type": "trojan", "server": "5.6.7.8", "port": 443, "password": "secret123", "sni": "example.org", "alpn": []interface{}{"h2"}, "skip-cert-verify": true, "network": "grpc", "grpc-opts": map[string]interface{}{"grpc-service-name": "trojan-grpc"}},
		map[string]interface{}{"name": "节点-SS", "type": "ss", "server": "9.9.9.9", "port": 8388, "cipher": "aes-128-gcm", "password": "sspass", "plugin": "obfs-local", "plugin-opts": map[string]interface{}{"mode": "http", "host": "cdn.example.com"}},
		map[string]interface{}{"name": "节点-Hy2", "type": "hysteria2", "server": "2.3.4.5", "port": 8443, "password": "hy2pass", "sni": "example.net", "alpn": []interface{}{"h3"}, "obfs": "salamander", "obfs-password": "obfspass"},
		map[string]interface{}{"name": "节点-TUIC", "type": "tuic", "server": "6.7.8.9", "port": 8443, "uuid": "44444444-5555-6666-7777-888888888888", "password": "tuicpass", "sni": "tuic.example.com", "congestion-controller": "bbr", "udp-relay-mode": "native"},
		map[string]interface{}{"name": "节点-AnyTLS", "type": "anytls", "server": "7.8.9.0", "port": 443, "password": "anylpass", "sni": "any.example.com", "skip-cert-verify": true},
		map[string]interface{}{"name": "节点-SOCKS", "type": "socks5", "server": "3.4.5.6", "port": 1080, "username": "socksuser", "password": "sockspass"},
		map[string]interface{}{"name": "节点-HTTP", "type": "http", "server": "4.5.6.7", "port": 8080, "username": "httpuser", "password": "httppass"},
	}
	links, failed, err := encodeShareLinks(proxies, "zh")
	if err != nil {
		t.Fatalf("编码失败：%v", err)
	}
	if len(failed) != 0 {
		t.Fatalf("应全部编出来，失败：%v", failed)
	}
	if len(links) != len(proxies) {
		t.Fatalf("应编出 %d 条链接，得到 %d：%v", len(proxies), len(links), links)
	}
	decoded, names, err := parseURIList([]byte(strings.Join(links, "\n")))
	if err != nil {
		t.Fatalf("解码失败：%v", err)
	}
	if len(decoded) != len(proxies) {
		t.Fatalf("解码后应有 %d 个节点，得到 %d（%v）", len(proxies), len(decoded), names)
	}
	for i, p := range decoded {
		m, ok := p.(map[string]interface{})
		if !ok {
			t.Fatalf("第 %d 个解码结果不是 map", i)
		}
		want := proxies[i].(map[string]interface{})
		if m["name"] != want["name"] || m["type"] != want["type"] || m["server"] != want["server"] {
			t.Errorf("第 %d 个节点往返不一致：want %v，got name=%v type=%v server=%v", i, want, m["name"], m["type"], m["server"])
		}
		// 关键字段往返（与安卓 LinkConvert 往返单测同一口径）
		for _, k := range []string{"uuid", "password", "cipher", "sni", "servername", "fingerprint", "obfs", "obfs-password", "congestion-controller", "udp-relay-mode", "username", "flow", "encryption"} {
			if want[k] != nil && fmt.Sprint(m[k]) != fmt.Sprint(want[k]) {
				t.Errorf("第 %d 个节点字段 %s 往返不一致：want %v，got %v（链接 %s）", i, k, want[k], m[k], links[i])
			}
		}
		if want["alpn"] != nil && fmt.Sprint(m["alpn"]) != fmt.Sprint(want["alpn"]) {
			t.Errorf("第 %d 个节点 alpn 往返不一致：want %v，got %v", i, want["alpn"], m["alpn"])
		}
		if want["tls"] == true && m["tls"] != true {
			t.Errorf("第 %d 个节点 tls 应往返为 true，得到 %v（链接 %s）", i, m["tls"], links[i])
		}
		if ro, ok := want["reality-opts"].(map[string]interface{}); ok {
			got, _ := m["reality-opts"].(map[string]interface{})
			if fmt.Sprint(got["public-key"]) != fmt.Sprint(ro["public-key"]) || fmt.Sprint(got["short-id"]) != fmt.Sprint(ro["short-id"]) {
				t.Errorf("第 %d 个节点 reality-opts 往返不一致：want %v，got %v", i, ro, got)
			}
		}
		if ws, ok := want["ws-opts"].(map[string]interface{}); ok {
			got, _ := m["ws-opts"].(map[string]interface{})
			if fmt.Sprint(got["path"]) != fmt.Sprint(ws["path"]) {
				t.Errorf("第 %d 个节点 ws path 往返不一致：want %v，got %v", i, ws["path"], got["path"])
			}
		}
	}
	// 不支持的类型应明确报错，不静默跳过（trusttunnel 无标准分享链接格式）
	if _, err := encodeShareLink(map[string]interface{}{"name": "X", "type": "ssr", "server": "1.1.1.1", "port": 1234}, "zh"); err == nil {
		t.Error("ssr 编码应报错（核心不支持）")
	}
	if _, err := encodeShareLink(map[string]interface{}{"name": "TT", "type": "trusttunnel", "server": "1.1.1.1", "port": 443, "password": "x"}, "zh"); err == nil {
		t.Error("trusttunnel 编码应报错（没有标准分享链接格式）")
	}
	// http 节点没有账号密码时编不出来（照安卓）
	if _, err := encodeShareLink(map[string]interface{}{"name": "H", "type": "http", "server": "1.1.1.1", "port": 8080}, "zh"); err == nil {
		t.Error("无账号密码的 http 节点编码应报错")
	}
}

// TestDecodeLinksAndroidParity：decodeLinks 与安卓 decodeLinks 的行为对齐。
func TestDecodeLinksAndroidParity(t *testing.T) {
	// 1. 整段 base64 订阅 → 按订阅处理
	yamlText := "proxies:\n  - {name: 解码测试, type: socks5, server: 127.0.0.1, port: 1080}\n"
	b64 := base64.StdEncoding.EncodeToString([]byte(yamlText))
	proxies, names, skipped, err := decodeLinks(b64, "zh")
	if err != nil {
		t.Fatalf("整段 base64 订阅解码失败：%v", err)
	}
	if len(proxies) != 1 || names[0] != "解码测试" {
		t.Fatalf("整段 base64 订阅应解出 1 个节点，得到 %v", names)
	}
	if len(skipped) != 0 {
		t.Errorf("不应有跳过，得到 %v", skipped)
	}
	// 2. 订阅 YAML 行混在链接里 → 整段按订阅（YAML）处理；YAML 本身
	// 是坏的（vless 行混进来），与安卓一致报“订阅解析失败”，链接行
	// 不会被“抢救”出来
	mixed := "proxies:\n  - {name: 混合测试, type: socks5, server: 127.0.0.1, port: 1080}\nvless://11111111-2222-3333-4444-555555555555@1.2.3.4:443#忽略我\n"
	_, _, skipped, err = decodeLinks(mixed, "zh")
	if err == nil {
		t.Error("YAML 行混进链接且 YAML 本身是坏的，应报订阅解析失败")
	}
	if len(skipped) == 0 || !strings.Contains(skipped[0], "订阅解析失败") {
		t.Errorf("应跳过并记“订阅解析失败”，得到 %v", skipped)
	}
	// 2b. 干净的 YAML 订阅文本走 decode 也能解（YAML 分支正常路径）
	cleanYAML := "proxies:\n  - {name: 干净测试, type: socks5, server: 127.0.0.1, port: 1080}\n"
	proxies, names, _, err = decodeLinks(cleanYAML, "zh")
	if err != nil {
		t.Fatalf("干净 YAML 订阅解码失败：%v", err)
	}
	if len(proxies) != 1 || names[0] != "干净测试" {
		t.Fatalf("干净 YAML 应解出 1 个节点，得到 %v", names)
	}
	// 3. 坏行只跳过那行，原因记进 skipped
	links := "vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443#好节点\nnot-a-link\nss://bad@@@\n"
	proxies, names, skipped, err = decodeLinks(links, "zh")
	if err != nil {
		t.Fatalf("含坏行的链接解码不应整体失败：%v", err)
	}
	if len(proxies) != 1 || names[0] != "好节点" {
		t.Fatalf("应解出 1 个好节点，得到 %v", names)
	}
	if len(skipped) != 2 {
		t.Errorf("应跳过 2 行，得到 %v", skipped)
	}
	// 4. https 链接是订阅，不是节点码
	if _, _, _, err := decodeLinks("https://example.com/sub#订阅\n", "zh"); err == nil {
		t.Error("https 链接 decode 应报错（是订阅，不是节点码）")
	}
}

// TestParseAndroidEncodedLinks：安卓 encode 出来的链接（URL-safe base64、
// 整个 urlEncode 的 userinfo）Go 端必须原样解析回来。
func TestParseAndroidEncodedLinks(t *testing.T) {
	// tuic：安卓把 "uuid:密码" 整个 urlEncode（冒号 → %3A）
	m, err := parseProxyURI("tuic://uuid-1111%3Atuicpass@6.7.8.9:8443#TUIC")
	if err != nil {
		t.Fatalf("安卓式 tuic 链接（%%3A userinfo）解析失败：%v", err)
	}
	if m["uuid"] != "uuid-1111" || m["password"] != "tuicpass" {
		t.Errorf("tuic userinfo 应拆出 uuid/password，得到 uuid=%v password=%v", m["uuid"], m["password"])
	}
	// socks5：同样是整个 urlEncode 的 "账号:密码"（冒号 → %3A）
	m, err = parseProxyURI("socks5://user1%3Apass1@3.4.5.6:1080#SOCKS")
	if err != nil {
		t.Fatalf("安卓式 socks5 链接解析失败：%v", err)
	}
	if m["username"] != "user1" || m["password"] != "pass1" {
		t.Errorf("socks5 userinfo 应拆出账号/密码，得到 %v/%v", m["username"], m["password"])
	}
	// vmess：URL-safe 无 padding 的 base64 JSON（含 scy / fp / ws）
	vmessJSON := `{"v":"2","ps":"VM","add":"5.6.7.8","port":443,"id":"33333333-4444-5555-6666-777777777777","aid":0,"scy":"auto","net":"ws","type":"none","tls":"tls","sni":"vm.example.com","fp":"firefox","path":"/vm","host":"vm.example.com"}`
	vmessLink := "vmess://" + base64.RawURLEncoding.EncodeToString([]byte(vmessJSON))
	m, err = parseProxyURI(vmessLink)
	if err != nil {
		t.Fatalf("安卓式 vmess 链接解析失败：%v", err)
	}
	if m["cipher"] != "auto" || m["fingerprint"] != "firefox" {
		t.Errorf("vmess 应解析出 scy/fp，得到 cipher=%v fp=%v", m["cipher"], m["fingerprint"])
	}
	if m["alterId"] != 0 {
		t.Errorf("vmess aid=0 应保留，得到 %v", m["alterId"])
	}
	// ss 第 2 种写法：整段 base64(方式:密码@host:port)
	ssRaw := "aes-256-gcm:mypass@9.9.9.9:8388"
	ssLink := "ss://" + base64.StdEncoding.EncodeToString([]byte(ssRaw)) + "#SS2"
	m, err = parseProxyURI(ssLink)
	if err != nil {
		t.Fatalf("ss 第 2 种写法解析失败：%v", err)
	}
	if m["cipher"] != "aes-256-gcm" || m["password"] != "mypass" || m["server"] != "9.9.9.9" {
		t.Errorf("ss 第 2 种写法字段不对：%v", m)
	}
	// vless：encryption + fp + http 传输
	m, err = parseProxyURI("vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443?encryption=none&security=tls&sni=example.com&fp=chrome&type=http&path=%2Fh&host=example.com#VHTTP")
	if err != nil {
		t.Fatalf("vless http 传输解析失败：%v", err)
	}
	if m["encryption"] != "none" || m["fingerprint"] != "chrome" {
		t.Errorf("vless 应解析出 encryption/fp，得到 %v/%v", m["encryption"], m["fingerprint"])
	}
	if _, ok := m["http-opts"]; !ok {
		t.Errorf("vless type=http 应解析出 http-opts，得到 %v", m)
	}
	// hy2：alpn
	m, err = parseProxyURI("hysteria2://hy2pass@2.3.4.5:8443?sni=example.net&alpn=h3&obfs=salamander&obfs-password=obfspass#HY2")
	if err != nil {
		t.Fatalf("hy2 链接解析失败：%v", err)
	}
	if fmt.Sprint(m["alpn"]) != "[h3]" {
		t.Errorf("hy2 应解析出 alpn=[h3]，得到 %v", m["alpn"])
	}
}

func TestConvertSubscriptionRPC(t *testing.T) {
	old := app
	app = &App{state: AppState{Language: "zh"}}
	defer func() { app = old }()
	yamlText := "proxies:\n  - {name: 转换测试, type: socks5, server: 127.0.0.1, port: 1080}\n"
	res, err := app.dispatchRPC("convert.subscription", map[string]interface{}{"content": yamlText})
	if err != nil {
		t.Fatalf("convert.subscription 失败：%v", err)
	}
	m := res.(map[string]interface{})
	names, _ := m["names"].([]string)
	if len(names) != 1 || names[0] != "转换测试" {
		t.Fatalf("订阅转换应得到 1 个节点，得到 %v", m)
	}
	// 与安卓 convertSubscription 一致：必须返回 ignored_keys（哪怕为空）
	if _, ok := m["ignored_keys"]; !ok {
		t.Errorf("convert.subscription 应返回 ignored_keys，得到 %v", m)
	}
	// 含未知键时 ignored_keys 要点名
	yamlText2 := "proxies:\n  - {name: 转换测试2, type: socks5, server: 127.0.0.1, port: 1080}\nsome-unknown-key: 1\n"
	res, err = app.dispatchRPC("convert.subscription", map[string]interface{}{"content": yamlText2})
	if err != nil {
		t.Fatalf("含未知键的订阅转换失败：%v", err)
	}
	m = res.(map[string]interface{})
	ignored, _ := m["ignored_keys"].([]string)
	if len(ignored) != 1 || !strings.Contains(ignored[0], "some-unknown-key") {
		t.Errorf("ignored_keys 应点名 some-unknown-key，得到 %v", ignored)
	}
}

// TestDispatchRPCDecodeLinks：RPC 的 convert.decodeLinks 必须走新实现
// decodeLinks（与安卓镜像），不用旧的 parseURIList。
func TestDispatchRPCDecodeLinks(t *testing.T) {
	old := app
	app = &App{state: AppState{Language: "zh"}}
	defer func() { app = old }()
	// 整段 base64 订阅：parseURIList 解不出来，decodeLinks 可以
	yamlText := "proxies:\n  - {name: RPC解码, type: socks5, server: 127.0.0.1, port: 1080}\n"
	b64 := base64.StdEncoding.EncodeToString([]byte(yamlText))
	res, err := app.dispatchRPC("convert.decodeLinks", map[string]interface{}{"content": b64})
	if err != nil {
		t.Fatalf("整段 base64 订阅经 RPC decode 应成功：%v", err)
	}
	m := res.(map[string]interface{})
	names, _ := m["names"].([]string)
	if len(names) != 1 || names[0] != "RPC解码" {
		t.Fatalf("应解出 1 个节点，得到 %v", m)
	}
	// 坏行只跳过那行，skipped 要记原因
	res, err = app.dispatchRPC("convert.decodeLinks", map[string]interface{}{"content": "vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443#好节点\nnot-a-link\n"})
	if err != nil {
		t.Fatalf("含坏行的链接经 RPC decode 不应整体失败：%v", err)
	}
	m = res.(map[string]interface{})
	skipped, _ := m["skipped"].([]string)
	if len(skipped) != 1 {
		t.Errorf("应跳过 1 行记进 skipped，得到 %v", m["skipped"])
	}
}

// ================= 第 5 项：测速队列 =================

func TestDelayQueue(t *testing.T) {
	q := newDelayQueue(&App{})
	ids := q.enqueue([]string{"A", "B", "C"})
	if len(ids) != 3 {
		t.Fatalf("应入队 3 项，得到 %v", ids)
	}
	// 重复入队应跳过
	if dup := q.enqueue([]string{"A", "B"}); len(dup) != 0 {
		t.Errorf("已在队列里的节点不应重复入队，得到 %v", dup)
	}
	if n := q.pendingCount(); n != 3 {
		t.Errorf("待测应为 3，得到 %d", n)
	}
	// 取消一项
	if !q.cancel(ids[1]) {
		t.Error("取消已入队项应成功")
	}
	if q.cancel(9999) {
		t.Error("取消不存在的项应返回 false")
	}
	st := q.status()
	if st[1].Phase != "cancelled" {
		t.Errorf("被取消项阶段应为 cancelled，得到 %q", st[1].Phase)
	}
	if st[0].Phase != "queued" {
		t.Errorf("未取消项应仍为 queued，得到 %q", st[0].Phase)
	}
	// 全部取消
	if n := q.cancelAll(); n != 2 {
		t.Errorf("cancelAll 应取消 2 项，得到 %d", n)
	}
	if n := q.pendingCount(); n != 0 {
		t.Errorf("全部取消后待测应为 0，得到 %d", n)
	}
	// 取消后可重新入队
	if ids2 := q.enqueue([]string{"A"}); len(ids2) != 1 {
		t.Errorf("取消后应能重新入队，得到 %v", ids2)
	}
	// 阶段文案四语都有
	for _, lang := range []string{"zh", "en", "ja", "es"} {
		for _, k := range []string{"delay_phase_queued", "delay_phase_running", "delay_phase_done", "delay_phase_cancelled"} {
			if langPack[lang][k] == "" {
				t.Errorf("%s 缺测速阶段文案 %s", lang, k)
			}
		}
	}
}

// ================= 第 6 项：内存看门狗 =================

func TestMemWatchdogLevel(t *testing.T) {
	cases := []struct {
		ui, core int64
		want     string
	}{
		{50, 40, "ok"},       // 合计 90：v2.3.5 的 100MB 目标线内
		{100, 100, "ok"},     // 合计 200
		{200, 101, "warn"},   // 合计 301
		{300, 200, "warn"},   // 合计 500 整：warn，不触发 action
		{300, 201, "action"}, // 合计 501
		{-1, -1, "ok"},       // 都读不到：不误报
		{-1, 600, "action"},  // 只有核心读数也算
		{0, 0, "ok"},
	}
	for _, c := range cases {
		if got := memWatchdogLevel(c.ui, c.core); got != c.want {
			t.Errorf("memWatchdogLevel(%d, %d) = %q, want %q", c.ui, c.core, got, c.want)
		}
	}
	if memWatchdogWarnMB != 300 || memWatchdogActionMB != 500 {
		t.Errorf("阈值应为 warn 300 / action 500，得到 %d / %d", memWatchdogWarnMB, memWatchdogActionMB)
	}
}

// ================= 第 7 项：出口归属多源回落 =================

func TestParseEgressGeoJSON(t *testing.T) {
	cases := []struct {
		name, body, wantIP, wantCountry, wantOrg string
	}{
		{"ip-api.com", `{"status":"success","query":"1.2.3.4","country":"United States","isp":"Example ISP"}`, "1.2.3.4", "United States", "Example ISP"},
		{"ip-api 失败", `{"status":"fail","message":"reserved range"}`, "", "", ""},
		{"api.country.is", `{"ip":"5.6.7.8","country":"JP"}`, "5.6.7.8", "JP", ""},
		{"api.ip.sb", `{"ip":"9.9.9.9","country":"Germany","isp":"Hetzner"}`, "9.9.9.9", "Germany", "Hetzner"},
		{"api.ipapi.is", `{"ip":"2.2.2.2","country_name":"France","country_code":"FR"}`, "2.2.2.2", "France", ""},
		{"api.ipquery.io 嵌套", `{"ip":"3.3.3.3","isp":{"isp":"Cloud ISP"},"location":{"country":"Singapore","country_code":"SG"}}`, "3.3.3.3", "Singapore", "Cloud ISP"},
		{"get.geojs.io", `{"ip":"4.4.4.4","country":"Canada","organization":"AS123 Example"}`, "4.4.4.4", "Canada", "AS123 Example"},
	}
	for _, c := range cases {
		ip, country, org, ok := parseEgressGeoJSON([]byte(c.body))
		if c.wantIP == "" {
			if ok {
				t.Errorf("%s 应解析失败，得到 ip=%q", c.name, ip)
			}
			continue
		}
		if !ok || ip != c.wantIP || country != c.wantCountry || org != c.wantOrg {
			t.Errorf("%s 解析不对：got ip=%q country=%q org=%q ok=%v", c.name, ip, country, org, ok)
		}
	}
}

func TestLookupEgressGeoFallback(t *testing.T) {
	// 前两个源失败，第三个成功 → 应回落到 api.ip.sb
	calls := 0
	fetch := func(rawURL string) ([]byte, error) {
		calls++
		if strings.Contains(rawURL, "ip-api.com") || strings.Contains(rawURL, "country.is") {
			return nil, fmt.Errorf("模拟失败")
		}
		return []byte(`{"ip":"9.9.9.9","country":"Germany","isp":"Hetzner"}`), nil
	}
	res, src, err := lookupEgressGeo("zh", fetch)
	if err != nil {
		t.Fatalf("回落查询失败：%v", err)
	}
	if src != "api.ip.sb" {
		t.Errorf("应用到 api.ip.sb，得到 %q", src)
	}
	if !res.OK || res.Country != "Germany" {
		t.Errorf("回落结果不对：%+v", res)
	}
	if calls != 3 {
		t.Errorf("应恰好查 3 个源，查了 %d 个", calls)
	}
	// 全部失败 → 报错
	_, _, err = lookupEgressGeo("zh", func(string) ([]byte, error) { return nil, fmt.Errorf("全挂") })
	if err == nil {
		t.Error("6 个源全失败应报错")
	}
	// 源顺序与 FlClash 报告一致
	wantOrder := []string{"ip-api.com", "api.country.is", "api.ip.sb", "api.ipapi.is", "api.ipquery.io", "get.geojs.io"}
	if len(egressGeoSources) != len(wantOrder) {
		t.Fatalf("应有 6 个源，得到 %d", len(egressGeoSources))
	}
	for i, w := range wantOrder {
		if egressGeoSources[i].Name != w {
			t.Errorf("第 %d 个源应为 %s，得到 %s", i, w, egressGeoSources[i].Name)
		}
	}
}

// ================= 第 3 项：地理数据库 =================

func TestGeodataEmbeddedInfo(t *testing.T) {
	a := &App{dataDir: t.TempDir()}
	info := a.geodataEmbeddedInfo()
	if info["embedded"] != true {
		t.Error("地理数据库应为内嵌")
	}
	if info["geosite_bytes"].(int) <= 0 || info["geoip_bytes"].(int) <= 0 {
		t.Errorf("内嵌数据库大小应 >0：%v", info)
	}
	if !strings.Contains(info["source"].(string), "MetaCubeX/meta-rules-dat") {
		t.Errorf("自动更新源应为 MetaCubeX/meta-rules-dat，得到 %v", info["source"])
	}
	if info["variant"] != "lite" {
		t.Errorf("没下过完整版时版本应为 lite，得到 %v", info["variant"])
	}
}

// TestAPISettingsNoDeadlock：回归测试——apiSettings GET 持 app.mu 回显，
// 里面算 language_effective 时不许再加锁（v2.3.7 曾调会加锁的
// effectiveLanguage() 自锁，导致全量单测 8 分钟超时；真死锁时这个
// 用例会跟着挂住，被 go test -timeout 拦下）。
func TestAPISettingsNoDeadlock(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{Language: "system"}, dataDir: t.TempDir()})()
	rec := getJSON(t, apiSettings, "/api/settings")
	v := decodeOK(t, rec)
	if v["ok"] != true {
		t.Fatalf("GET /api/settings 应 ok，实际：%s", rec.Body.String())
	}
	if _, ok := v["language_effective"]; !ok {
		t.Errorf("应回显 language_effective，实际：%s", rec.Body.String())
	}
}

// TestEffectiveLanguageLocked：持锁版与不持锁版结果一致。
func TestEffectiveLanguageLocked(t *testing.T) {
	a := &App{state: AppState{Language: "ja"}}
	if got := a.effectiveLanguage(); got != "ja" {
		t.Errorf("手动 ja 应生效 ja，得到 %q", got)
	}
	if got := effectiveLanguageLocked("ja"); got != "ja" {
		t.Errorf("持锁版手动 ja 应生效 ja，得到 %q", got)
	}
	if got := effectiveLanguageLocked("system"); got != detectSystemLanguage() {
		t.Errorf("持锁版 system 应跟随系统，得到 %q", got)
	}
}
// TestI18nMigratedErrors：v2.3.7 迁移进语言包的报错文案——英文/西语下
// 不应出现 CJK，日文下应是日文（与中文不同、含假名；日文本来就含汉字，
// 不能按 CJK 一刀切——与安卓“切语言仍显示中文”的缺口对照）。
func TestI18nMigratedErrors(t *testing.T) {
	hasCJK := func(s string) bool {
		for _, r := range s {
			if r >= 0x4e00 && r <= 0x9fff {
				return true
			}
		}
		return false
	}
	hasKana := func(s string) bool {
		for _, r := range s {
			if (r >= 0x3040 && r <= 0x309f) || (r >= 0x30a0 && r <= 0x30ff) {
				return true
			}
		}
		return false
	}
	for _, lang := range []string{"en", "es"} {
		for _, key := range []string{"err_param", "err_missing_node_name", "err_missing_uuid", "err_missing_password", "err_unsupported_encode", "err_bad_yaml", "err_no_nodes_in_links", "mem_watchdog_warn_title", "err_egress_all_failed", "node_default", "key_ignored"} {
			got := tLangf(lang, key, "X", 1)
			if hasCJK(got) {
				t.Errorf("%s 语言包 key %q 仍含中文：%q", lang, key, got)
			}
		}
	}
	for _, key := range []string{"err_param", "err_missing_node_name", "err_missing_uuid", "err_missing_password", "err_unsupported_encode", "err_bad_yaml", "err_no_nodes_in_links", "mem_watchdog_warn_title", "err_egress_all_failed", "node_default", "key_ignored"} {
		got := tLangf("ja", key, "X", 1)
		if got == tLangf("zh", key, "X", 1) {
			t.Errorf("日文 key %q 与中文完全相同，未翻译：%q", key, got)
		}
		if !hasKana(got) {
			t.Errorf("日文 key %q 不含假名，疑似中文原文：%q", key, got)
		}
	}
	// 编码报错也跟语言走（en 下应为英文，ja 下应为日文）
	if _, err := encodeShareLink(map[string]interface{}{"name": "X", "type": "ssr", "server": "1.1.1.1", "port": 1234}, "en"); err == nil || hasCJK(err.Error()) {
		t.Errorf("英文下 ssr 编码报错应为英文，得到 %v", err)
	}
	if _, err := encodeShareLink(map[string]interface{}{"name": "H", "type": "http", "server": "1.1.1.1", "port": 8080}, "ja"); err == nil || !hasKana(err.Error()) {
		t.Errorf("日文下无账号 http 编码报错应为日文，得到 %v", err)
	}
}

// 解压后 geosite 207,592 字节、geoip 409,779 字节；
// xz 合计约 141KB（完整版 5,639,930），否则 UPX 后超 25 MiB。
func TestGeodataLiteSizes(t *testing.T) {
	if geositeDecompressedSize != 207592 {
		t.Errorf("内嵌 geosite 应为精简版 207592 字节，得到 %d", geositeDecompressedSize)
	}
	if geoipDecompressedSize != 409779 {
		t.Errorf("内嵌 geoip 应为精简版 409779 字节，得到 %d", geoipDecompressedSize)
	}
	if got := len(xzDecompressAll(t, geositeDataXz)); int64(got) != geositeDecompressedSize {
		t.Errorf("geosite 解压后 %d 字节，与常量不一致", got)
	}
	if got := len(xzDecompressAll(t, geoipDataXz)); int64(got) != geoipDecompressedSize {
		t.Errorf("geoip 解压后 %d 字节，与常量不一致", got)
	}
	// xz 合计必须 < 1MB（完整版是 5.6MB）；超了 UPX 后一定超 25 MiB
	total := len(geositeDataXz) + len(geoipDataXz)
	if total > 1<<20 {
		t.Errorf("精简版 xz 合计 %d 字节，超过 1MB 上限", total)
	}
	t.Logf("精简版 xz 合计 %d 字节（完整版 5639930，省 %d）", total, 5639930-total)
}

// TestGeodataVariant：版本标记读写；没有/坏了都算 lite。
func TestGeodataVariant(t *testing.T) {
	dir := t.TempDir()
	if got := geodataVariant(dir); got != "lite" {
		t.Errorf("无标记时应为 lite，得到 %q", got)
	}
	writeGeodataVariant(dir, "full")
	if got := geodataVariant(dir); got != "full" {
		t.Errorf("写 full 后应读出 full，得到 %q", got)
	}
	writeGeodataVariant(dir, "lite")
	if got := geodataVariant(dir); got != "lite" {
		t.Errorf("写 lite 后应读出 lite，得到 %q", got)
	}
	if err := os.WriteFile(filepath.Join(dir, "geodata-variant.json"), []byte("{坏掉"), 0644); err != nil {
		t.Fatal(err)
	}
	if got := geodataVariant(dir); got != "lite" {
		t.Errorf("标记坏了应回落 lite，得到 %q", got)
	}
}

// TestEnsureGeoDataKeepsFull：完整版在位时不许精简版覆盖回去；
// 完整版丢了就回落精简版（不拦启动）。
func TestEnsureGeoDataKeepsFull(t *testing.T) {
	dir := t.TempDir()
	a := &App{dataDir: dir}
	coreDir := a.coreWorkDir()
	if err := os.MkdirAll(coreDir, 0755); err != nil {
		t.Fatal(err)
	}
	// 模拟完整版在位（>1MB 的假文件）+ full 标记
	for _, name := range []string{"geosite.dat", "geoip.metadb"} {
		if err := os.WriteFile(filepath.Join(coreDir, name), make([]byte, 2<<20), 0644); err != nil {
			t.Fatal(err)
		}
	}
	writeGeodataVariant(coreDir, "full")
	if !a.ensureGeoData() {
		t.Error("完整版在位时 ensureGeoData 应返回 true")
	}
	for _, name := range []string{"geosite.dat", "geoip.metadb"} {
		if fi, _ := os.Stat(filepath.Join(coreDir, name)); fi.Size() != 2<<20 {
			t.Errorf("完整版 %s 不应被精简版覆盖，大小变为 %d", name, fi.Size())
		}
	}
	// 完整版丢了一个文件 → 回落精简版（写回内嵌 lite 的大小）
	_ = os.Remove(filepath.Join(coreDir, "geoip.metadb"))
	if !a.ensureGeoData() {
		t.Error("回落精简版时 ensureGeoData 应返回 true")
	}
	if fi, _ := os.Stat(filepath.Join(coreDir, "geoip.metadb")); fi.Size() != geoipDecompressedSize {
		t.Errorf("回落后 geoip.metadb 应为精简版 %d 字节，得到 %d", geoipDecompressedSize, fi.Size())
	}
	if got := geodataVariant(coreDir); got != "lite" {
		t.Errorf("回落后标记应清掉，得到 %q", got)
	}
}

// ================= 第 3 项：地理库后台下载（测试隔离） =================
//
// geoFullDownloadOnce / geoFullDownloadOnStartup 本来直接调
// updateGeoDataV2（真下 13MB）还要先睡 60 秒，单测没法跑；
// v2.3.7 收尾把下载步骤抽成 geoFullDownloadFunc、延迟抽成
// geoFullStartupDelay，单测换桩 + 改延迟，不碰网络。

// stubGeoFullDownload：把下载步骤换成桩，用完恢复；桩里模拟一次成功的
// 下载（写 full 标记），调用次数可数。
func stubGeoFullDownload(t *testing.T, fail error) *int {
	t.Helper()
	old := geoFullDownloadFunc
	calls := 0
	geoFullDownloadFunc = func(a *App) error {
		calls++
		if fail != nil {
			return fail
		}
		_ = os.MkdirAll(a.coreWorkDir(), 0755)
		writeGeodataVariant(a.coreWorkDir(), "full")
		return nil
	}
	t.Cleanup(func() { geoFullDownloadFunc = old })
	return &calls
}

func TestGeoFullDownloadOnceSuccess(t *testing.T) {
	calls := stubGeoFullDownload(t, nil)
	a := &App{dataDir: t.TempDir()}
	a.geoFullDownloadOnce()
	if *calls != 1 {
		t.Fatalf("应恰好下载 1 次，实际 %d 次", *calls)
	}
	if a.state.GeoFullAt == 0 {
		t.Error("下载成功后应记 GeoFullAt")
	}
	if got := geodataVariant(a.coreWorkDir()); got != "full" {
		t.Errorf("下载成功后标记应为 full，得到 %q", got)
	}
}

func TestGeoFullDownloadOnceFailureKeepsLite(t *testing.T) {
	calls := stubGeoFullDownload(t, fmt.Errorf("模拟断网"))
	a := &App{dataDir: t.TempDir()}
	a.geoFullDownloadOnce()
	if *calls != 1 {
		t.Fatalf("失败也应尝试 1 次，实际 %d 次", *calls)
	}
	if a.state.GeoFullAt != 0 {
		t.Error("下载失败不应记 GeoFullAt")
	}
	if got := geodataVariant(a.coreWorkDir()); got != "lite" {
		t.Errorf("下载失败应继续用精简版，得到 %q", got)
	}
}

func TestGeoFullDownloadOnceSkipsWhenGeoLite(t *testing.T) {
	calls := stubGeoFullDownload(t, nil)
	a := &App{dataDir: t.TempDir(), state: AppState{GeoLite: true}}
	a.geoFullDownloadOnce()
	if *calls != 0 {
		t.Errorf("GeoLite 开着时不应下完整版，实际下了 %d 次", *calls)
	}
}

func TestGeoFullDownloadOnceReentrant(t *testing.T) {
	// 桩在第一调用里堵住；第二个并发调用应立刻返回、不重复下载。
	old := geoFullDownloadFunc
	release := make(chan struct{})
	started := make(chan struct{})
	var once sync.Once
	calls := 0
	geoFullDownloadFunc = func(a *App) error {
		calls++
		once.Do(func() { close(started) })
		<-release
		return nil
	}
	t.Cleanup(func() { geoFullDownloadFunc = old })
	a := &App{dataDir: t.TempDir()}
	done := make(chan struct{})
	go func() { a.geoFullDownloadOnce(); close(done) }()
	select {
	case <-started:
	case <-time.After(5 * time.Second):
		t.Fatal("第一次下载没开始")
	}
	a.geoFullDownloadOnce() // 并发第二次：应被防重入拦住
	if calls != 1 {
		t.Fatalf("防重入应只下载 1 次，实际 %d 次", calls)
	}
	close(release)
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("第一次下载没结束")
	}
}

func TestGeoFullDownloadOnStartup(t *testing.T) {
	oldDelay := geoFullStartupDelay
	geoFullStartupDelay = 0
	t.Cleanup(func() { geoFullStartupDelay = oldDelay })

	// 已下过（GeoFullAt != 0）：不下载
	calls := stubGeoFullDownload(t, nil)
	a := &App{dataDir: t.TempDir(), state: AppState{GeoFullAt: 123456}}
	a.geoFullDownloadOnStartup()
	if *calls != 0 {
		t.Errorf("已下过时启动后不应再下，实际 %d 次", *calls)
	}

	// 标记是 full、时间没记（旧版本升上来的）：补记时间，不重下
	calls = stubGeoFullDownload(t, nil)
	a = &App{dataDir: t.TempDir()}
	_ = os.MkdirAll(a.coreWorkDir(), 0755)
	writeGeodataVariant(a.coreWorkDir(), "full")
	a.geoFullDownloadOnStartup()
	if *calls != 0 {
		t.Errorf("标记已是 full 时不应重下，实际 %d 次", *calls)
	}
	if a.state.GeoFullAt == 0 {
		t.Error("标记已是 full 时应补记 GeoFullAt")
	}

	// 精简版在位、没下过：启动后应下一次
	calls = stubGeoFullDownload(t, nil)
	a = &App{dataDir: t.TempDir()}
	a.geoFullDownloadOnStartup()
	if *calls != 1 {
		t.Errorf("精简版在位时启动后应下 1 次，实际 %d 次", *calls)
	}
}

func TestAppUpdateReleaseURL(t *testing.T) {
	// 用当前版本 tag 变量拼，不写死版本号
	tag := "v" + appVersion
	u := appUpdateReleaseURL(tag)
	if !strings.HasSuffix(u, "/releases/tag/"+tag) {
		t.Errorf("release 链接应以 /releases/tag/%s 结尾，得到 %s", tag, u)
	}
	if strings.Contains(u, "2.3.6") {
		t.Error("链接里不应写死旧版本号")
	}
	note := appUpdateManualNote(tag)
	if !strings.Contains(note, u) {
		t.Errorf("兜底文案应含 release 链接，得到 %q", note)
	}
}
