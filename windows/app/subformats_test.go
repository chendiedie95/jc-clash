package main

import (
	"encoding/base64"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const subformatsSingBoxJSON = `{
  "outbounds": [
    {"type":"vless","tag":"SB-VLESS","server":"1.2.3.4","server_port":443,"uuid":"550e8400-e29b-41d4-a716-446655440000","flow":"xtls-rprx-vision","tls":{"enabled":true,"server_name":"example.com","alpn":["h2"],"reality":{"enabled":true,"public_key":"pk123","short_id":"sid1"}},"transport":{"type":"ws","path":"/ws","headers":{"Host":"example.com"}}},
    {"type":"shadowsocks","tag":"SB-SS","server":"1.2.3.5","server_port":8388,"method":"aes-256-gcm","password":"sspass"},
    {"type":"trojan","tag":"SB-Trojan","server":"example.org","server_port":443,"password":"trojpass","tls":{"enabled":true,"server_name":"example.org"}},
    {"type":"vmess","tag":"SB-VMess","server":"example.net","server_port":443,"uuid":"550e8400-e29b-41d4-a716-446655440000","alter_id":0,"tls":{"enabled":true,"server_name":"example.net"}},
    {"type":"selector","tag":"SB-Select","outbounds":["SB-VLESS"]},
    {"type":"vless","tag":"SB-Bad","server":"","server_port":443,"uuid":"550e8400-e29b-41d4-a716-446655440000"}
  ]
}`

const subformatsSurgeConf = `# 注释行
[Proxy]
US-1 = ss, 1.2.3.4, 8388, encrypt-method=aes-256-gcm, password=sspass
JP-1 = vmess, example.jp, 443, username=550e8400-e29b-41d4-a716-446655440000, tls=true, ws=true, ws-path=/ws, ws-headers=Host: example.jp, sni=example.jp
HK-1 = trojan, example.hk, 443, password=trojpass, sni=example.hk
TW-1 = vless, example.tw, 443, uuid=550e8400-e29b-41d4-a716-446655440000, tls=true, flow=xtls-rprx-vision, sni=example.tw
SG-1 = hysteria2, example.sg, 443, password=hy2pass, sni=example.sg, obfs=salamander, obfs-password=obfspass
KR-1 = tuic, example.kr, 443, uuid=550e8400-e29b-41d4-a716-446655440000, password=tuicpass, sni=example.kr, alpn=h3
MY-1 = socks5, 1.2.3.5, 1080, username=u1, password=p1
MY-2 = http, 1.2.3.6, 8080, username=u2, password=p2
DIRECT = direct
BAD-1 = ss, 1.2.3.7
[Rule]
FINAL,DIRECT
`

func proxyByName(proxies []interface{}, name string) map[string]interface{} {
	for _, p := range proxies {
		if m, ok := p.(map[string]interface{}); ok && m["name"] == name {
			return m
		}
	}
	return nil
}

func TestParseSingBoxJSON(t *testing.T) {
	proxies, names, err := parseSingBoxJSON([]byte(subformatsSingBoxJSON))
	if err != nil {
		t.Fatalf("parseSingBoxJSON: %v", err)
	}
	// selector 出站与缺 server 的坏节点跳过，只剩 4 个
	if len(names) != 4 {
		t.Fatalf("names = %v, want 4 个节点", names)
	}
	want := []string{"SB-VLESS", "SB-SS", "SB-Trojan", "SB-VMess"}
	for i, n := range want {
		if names[i] != n {
			t.Errorf("names[%d] = %q, want %q", i, names[i], n)
		}
	}
	vless := proxyByName(proxies, "SB-VLESS")
	if vless == nil {
		t.Fatal("找不到 SB-VLESS")
	}
	if vless["type"] != "vless" || vless["server"] != "1.2.3.4" || vless["flow"] != "xtls-rprx-vision" {
		t.Errorf("SB-VLESS 字段不对: %v", vless)
	}
	if vless["tls"] != true || vless["servername"] != "example.com" {
		t.Errorf("SB-VLESS TLS 不对: %v", vless)
	}
	ro, _ := vless["reality-opts"].(map[string]interface{})
	if ro["public-key"] != "pk123" || ro["short-id"] != "sid1" {
		t.Errorf("SB-VLESS reality-opts 不对: %v", ro)
	}
	ws, _ := vless["ws-opts"].(map[string]interface{})
	if ws["path"] != "/ws" {
		t.Errorf("SB-VLESS ws-opts 不对: %v", ws)
	}
	ss := proxyByName(proxies, "SB-SS")
	if ss == nil || ss["cipher"] != "aes-256-gcm" || ss["password"] != "sspass" {
		t.Errorf("SB-SS 字段不对: %v", ss)
	}
}

func TestParseSingBoxJSONBad(t *testing.T) {
	for _, in := range []string{
		``,
		`不是 JSON`,
		`{}`,
		`{"outbounds":[]}`,
		`{"outbounds":[{"type":"selector","tag":"S"}]}`,
		`{"outbounds":[{"type":"vless","tag":"坏","server":"","server_port":443,"uuid":"x"}]}`,
	} {
		if _, _, err := parseSingBoxJSON([]byte(in)); err == nil {
			t.Errorf("parseSingBoxJSON(%q) 应该报错", in)
		}
	}
}

func TestParseSurgeProxySection(t *testing.T) {
	proxies, names, err := parseSurgeProxySection([]byte(subformatsSurgeConf))
	if err != nil {
		t.Fatalf("parseSurgeProxySection: %v", err)
	}
	// DIRECT 与 BAD-1 跳过，剩 8 个
	if len(names) != 8 {
		t.Fatalf("names = %v, want 8 个节点", names)
	}
	ss := proxyByName(proxies, "US-1")
	if ss == nil || ss["type"] != "ss" || ss["cipher"] != "aes-256-gcm" || ss["password"] != "sspass" {
		t.Errorf("US-1 字段不对: %v", ss)
	}
	vmess := proxyByName(proxies, "JP-1")
	if vmess == nil || vmess["uuid"] != "550e8400-e29b-41d4-a716-446655440000" || vmess["tls"] != true {
		t.Errorf("JP-1 字段不对: %v", vmess)
	}
	ws, _ := vmess["ws-opts"].(map[string]interface{})
	if ws["path"] != "/ws" {
		t.Errorf("JP-1 ws-opts 不对: %v", ws)
	}
	vless := proxyByName(proxies, "TW-1")
	if vless == nil || vless["flow"] != "xtls-rprx-vision" || vless["servername"] != "example.tw" {
		t.Errorf("TW-1 字段不对: %v", vless)
	}
	hy2 := proxyByName(proxies, "SG-1")
	if hy2 == nil || hy2["obfs"] != "salamander" || hy2["obfs-password"] != "obfspass" {
		t.Errorf("SG-1 字段不对: %v", hy2)
	}
	tuic := proxyByName(proxies, "KR-1")
	if tuic == nil || tuic["uuid"] != "550e8400-e29b-41d4-a716-446655440000" {
		t.Errorf("KR-1 字段不对: %v", tuic)
	}
	if alpn, _ := tuic["alpn"].([]string); len(alpn) != 1 || alpn[0] != "h3" {
		t.Errorf("KR-1 alpn 不对: %v", tuic["alpn"])
	}
	socks := proxyByName(proxies, "MY-1")
	if socks == nil || socks["username"] != "u1" || socks["password"] != "p1" {
		t.Errorf("MY-1 字段不对: %v", socks)
	}
}

func TestParseSurgeProxySectionBad(t *testing.T) {
	for _, in := range []string{
		``,
		`proxies:
  - {name: A, type: vless}`,
		`[Proxy]`,
		"[Proxy]\nDIRECT = direct\n",
		"[Proxy]\nBAD = ss, 1.2.3.4\n",
	} {
		if _, _, err := parseSurgeProxySection([]byte(in)); err == nil {
			t.Errorf("parseSurgeProxySection(%q) 应该报错", in)
		}
	}
}

func sip008Link(t *testing.T, servers []map[string]interface{}) string {
	t.Helper()
	doc := map[string]interface{}{"version": 1, "servers": servers}
	b, err := json.Marshal(doc)
	if err != nil {
		t.Fatal(err)
	}
	return "ss://" + base64.StdEncoding.EncodeToString(b)
}

func TestParseSIP008(t *testing.T) {
	link := sip008Link(t, []map[string]interface{}{
		{"server": "1.2.3.4", "server_port": 8388, "method": "aes-256-gcm", "password": "p1", "remarks": "SIP-1"},
		{"server": "1.2.3.5", "server_port": 8389, "method": "chacha20-ietf-poly1305", "password": "p2", "remarks": "SIP-2"},
		{"server": "", "server_port": 8390, "method": "aes-256-gcm", "password": "p3", "remarks": "SIP-Bad"},
	})
	proxies, names, err := parseSIP008([]byte(link))
	if err != nil {
		t.Fatalf("parseSIP008: %v", err)
	}
	// 缺 server 的坏节点跳过，剩 2 个
	if len(names) != 2 || names[0] != "SIP-1" || names[1] != "SIP-2" {
		t.Fatalf("names = %v, want [SIP-1 SIP-2]", names)
	}
	m := proxyByName(proxies, "SIP-2")
	if m == nil || m["cipher"] != "chacha20-ietf-poly1305" || m["port"] != 8389 {
		t.Errorf("SIP-2 字段不对: %v", m)
	}
}

func TestParseSIP008Bad(t *testing.T) {
	for _, in := range []string{
		``,
		`vless://uuid@1.2.3.4:443#X`,
		`ss://aGVsbG8=`,            // 解出来不是 JSON
		`ss://` + base64.StdEncoding.EncodeToString([]byte(`{"version":1}`)),
		`ss://` + base64.StdEncoding.EncodeToString([]byte(`{"version":1,"servers":[]}`)),
	} {
		if _, _, err := parseSIP008([]byte(in)); err == nil {
			t.Errorf("parseSIP008(%q) 应该报错", in)
		}
	}
}

func TestParseSubscriptionBytesNewFormats(t *testing.T) {
	// 明文 sing-box JSON
	if _, names, err := parseSubscriptionBytes([]byte(subformatsSingBoxJSON)); err != nil || len(names) != 4 {
		t.Errorf("sing-box 明文：names=%v err=%v", names, err)
	}
	// base64 包一层的 sing-box JSON
	b64 := base64.StdEncoding.EncodeToString([]byte(subformatsSingBoxJSON))
	if _, names, err := parseSubscriptionBytes([]byte(b64)); err != nil || len(names) != 4 {
		t.Errorf("sing-box base64：names=%v err=%v", names, err)
	}
	// 明文 Surge 配置
	if _, names, err := parseSubscriptionBytes([]byte(subformatsSurgeConf)); err != nil || len(names) != 8 {
		t.Errorf("Surge 明文：names=%v err=%v", names, err)
	}
	// SIP008
	link := sip008Link(t, []map[string]interface{}{
		{"server": "1.2.3.4", "server_port": 8388, "method": "aes-256-gcm", "password": "p1", "remarks": "SIP-1"},
	})
	if _, names, err := parseSubscriptionBytes([]byte(link)); err != nil || len(names) != 1 {
		t.Errorf("SIP008：names=%v err=%v", names, err)
	}
	// 空输入与垃圾输入仍报错（三种新格式都认不出）
	for _, in := range []string{``, `hello world`, "[]"} {
		if _, _, err := parseSubscriptionBytes([]byte(in)); err == nil {
			t.Errorf("parseSubscriptionBytes(%q) 应该报错", in)
		}
	}
	// 老格式不受影响：Clash YAML 与链接列表仍走老路
	yamlDoc := "proxies:\n  - {name: Y1, type: vless, server: 1.2.3.4, port: 443, uuid: 550e8400-e29b-41d4-a716-446655440000}\n"
	if _, names, err := parseSubscriptionBytes([]byte(yamlDoc)); err != nil || len(names) != 1 {
		t.Errorf("Clash YAML：names=%v err=%v", names, err)
	}
	if _, names, err := parseSubscriptionBytes([]byte("vless://550e8400-e29b-41d4-a716-446655440000@1.2.3.4:443#U1\n")); err != nil || len(names) != 1 {
		t.Errorf("链接列表：names=%v err=%v", names, err)
	}
}

func TestLooksLikeClashYAML(t *testing.T) {
	if !looksLikeClashYAML([]byte("proxies:\n  - {name: A, type: vless}\n")) {
		t.Error("Clash YAML 应该认出来")
	}
	if looksLikeClashYAML([]byte(subformatsSingBoxJSON)) {
		t.Error("sing-box JSON 不应该当成 Clash YAML")
	}
	if looksLikeClashYAML([]byte(subformatsSurgeConf)) {
		t.Error("Surge 配置不应该当成 Clash YAML")
	}
}

func TestLoadStateFreshInstallDefaultAutoUpdate(t *testing.T) {
	// 隔离旧目录迁移路径（loadState 会读 ~/.config/miniclash/app.json）
	t.Setenv("HOME", t.TempDir())
	// 全新安装：没有 app.json，默认每天自动更新
	a := &App{dataDir: t.TempDir()}
	a.loadState()
	if a.state.AutoUpdateHours != 24 {
		t.Errorf("全新安装 AutoUpdateHours = %d, want 24", a.state.AutoUpdateHours)
	}
	// 已存过设置的用户不受影响：0（关闭）保持 0
	dir := t.TempDir()
	raw, _ := json.Marshal(map[string]interface{}{"auto_update_hours": 0})
	if err := os.WriteFile(filepath.Join(dir, "app.json"), raw, 0600); err != nil {
		t.Fatal(err)
	}
	b := &App{dataDir: dir}
	b.loadState()
	if b.state.AutoUpdateHours != 0 {
		t.Errorf("已存 0 的用户 AutoUpdateHours = %d, want 0", b.state.AutoUpdateHours)
	}
	// 已存 6 的用户保持 6
	dir2 := t.TempDir()
	raw, _ = json.Marshal(map[string]interface{}{"auto_update_hours": 6})
	if err := os.WriteFile(filepath.Join(dir2, "app.json"), raw, 0600); err != nil {
		t.Fatal(err)
	}
	c := &App{dataDir: dir2}
	c.loadState()
	if c.state.AutoUpdateHours != 6 {
		t.Errorf("已存 6 的用户 AutoUpdateHours = %d, want 6", c.state.AutoUpdateHours)
	}
	// 空输入的错误文案提到新格式（回归：报错信息与支持的格式一致）
	if _, _, err := parseSubscriptionBytes([]byte("")); err == nil || !strings.Contains(err.Error(), "sing-box") {
		t.Errorf("空输入报错应提到 sing-box，实际：%v", err)
	}
}

func BenchmarkParseSingBoxJSON(b *testing.B) {
	data := []byte(subformatsSingBoxJSON)
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, _, err := parseSingBoxJSON(data); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkParseSurgeProxySection(b *testing.B) {
	data := []byte(subformatsSurgeConf)
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, _, err := parseSurgeProxySection(data); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkParseSIP008(b *testing.B) {
	doc := map[string]interface{}{"version": 1, "servers": []map[string]interface{}{
		{"server": "1.2.3.4", "server_port": 8388, "method": "aes-256-gcm", "password": "p1", "remarks": "SIP-1"},
	}}
	jb, _ := json.Marshal(doc)
	data := []byte("ss://" + base64.StdEncoding.EncodeToString(jb))
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, _, err := parseSIP008(data); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkParseSubscriptionBytesSingBox(b *testing.B) {
	data := []byte(subformatsSingBoxJSON)
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, _, err := parseSubscriptionBytes(data); err != nil {
			b.Fatal(err)
		}
	}
}
