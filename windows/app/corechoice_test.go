// corechoice_test.go：核心选择判定单测（2b 步骤 ③）。
// 判定样例与 jc-core 侧 config 单测同一批（VLESS+Reality / Trojan / SS /
// VMess / TUIC / AnyTLS / Hy2 / TrustTunnel 各自通过；缺凭证、坏 flow、
// network 非 tcp、未知类型不通过）。
package main

import (
	"strings"
	"testing"
)

func vlessRealityMap(name string) map[string]interface{} {
	return map[string]interface{}{
		"type": "vless", "name": name, "server": "example.com", "port": 443,
		"uuid": "9624a82f-00eb-4cd4-ae5a-8470c25e1f9d", "tls": true, "servername": "example.com",
		"flow": "xtls-r-vision", "network": "tcp",
		// 公钥须是 32 字节 base64url、short-id 须是 16 位 hex（与 jc-core
		// 侧 validateVlessNode 的格式校验一致，占位 "pk"/"sid" 通不过）。
		"reality-opts": map[string]interface{}{"public-key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "short-id": "0000000000000000"},
	}
}

func TestIsJcCoreEligible(t *testing.T) {
	cases := []struct {
		name string
		node map[string]interface{}
		want bool
	}{
		{"VLESS+Reality 通过", vlessRealityMap("节点A"), true},
		{"flow 为空也通过", func() map[string]interface{} {
			m := vlessRealityMap("节点A")
			delete(m, "flow")
			return m
		}(), true},
		{"network 为空也通过", func() map[string]interface{} {
			m := vlessRealityMap("节点A")
			delete(m, "network")
			return m
		}(), true},
		{"flow xtls-rprx-vision 通过", func() map[string]interface{} {
			m := vlessRealityMap("节点A")
			m["flow"] = "xtls-rprx-vision"
			return m
		}(), true},
		{"VLESS 无 Reality 不通过", map[string]interface{}{
			"type": "vless", "name": "节点B", "server": "example.com", "port": 443,
			"uuid": "u", "tls": true,
		}, false},
		{"VLESS 有公钥缺 short-id 不通过", func() map[string]interface{} {
			m := vlessRealityMap("节点B")
			m["reality-opts"] = map[string]interface{}{"public-key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}
			return m
		}(), false},
		{"VLESS 没开 TLS 不通过", func() map[string]interface{} {
			m := vlessRealityMap("节点B")
			m["tls"] = false
			return m
		}(), false},
		{"VMess 通过", map[string]interface{}{
			"type": "vmess", "name": "节点C", "server": "example.com", "port": 443, "uuid": "9624a82f-00eb-4cd4-ae5a-8470c25e1f9d", "tls": true,
		}, true},
		{"VMess 坏 UUID 不通过", map[string]interface{}{
			"type": "vmess", "name": "节点C", "server": "example.com", "port": 443, "uuid": "u", "tls": true,
		}, false},
		{"Trojan 通过", map[string]interface{}{
			"type": "trojan", "name": "节点C", "server": "example.com", "port": 443, "password": "p", "tls": true,
		}, true},
		{"SS 通过", map[string]interface{}{
			"type": "ss", "name": "节点C", "server": "example.com", "port": 443, "password": "p", "cipher": "aes-128-gcm",
		}, true},
		{"Hy2 通过", map[string]interface{}{
			"type": "hysteria2", "name": "节点C", "server": "example.com", "port": 443, "password": "p",
		}, true},
		{"Hy2 缺密码不通过", map[string]interface{}{
			"type": "hysteria2", "name": "节点C", "server": "example.com", "port": 443,
		}, false},
		{"TUIC 通过", map[string]interface{}{
			"type": "tuic", "name": "节点C", "server": "example.com", "port": 443, "uuid": "9624a82f-00eb-4cd4-ae5a-8470c25e1f9d", "password": "p",
		}, true},
		{"TrustTunnel 通过", map[string]interface{}{
			"type": "trusttunnel", "name": "节点C", "server": "example.com", "port": 443, "username": "u", "password": "p", "sni": "example.com",
		}, true},
		{"TrustTunnel 缺用户名不通过", map[string]interface{}{
			"type": "trusttunnel", "name": "节点C", "server": "example.com", "port": 443, "password": "p", "sni": "example.com",
		}, false},
		{"TrustTunnel 缺 SNI 不通过", map[string]interface{}{
			"type": "trusttunnel", "name": "节点C", "server": "example.com", "port": 443, "username": "u", "password": "p",
		}, false},
		{"未知类型 snell 不通过", map[string]interface{}{
			"type": "snell", "name": "节点C", "server": "example.com", "port": 443, "password": "p",
		}, false},
		{"flow 非 vision 不通过", func() map[string]interface{} {
			m := vlessRealityMap("节点D")
			m["flow"] = "xtls-r-vision-udp443"
			return m
		}(), false},
		{"network ws 不通过", func() map[string]interface{} {
			m := vlessRealityMap("节点D")
			m["network"] = "ws"
			return m
		}(), false},
	}
	for _, c := range cases {
		if got := IsJcCoreEligible(c.node); got != c.want {
			t.Errorf("%s：应为 %v，得到 %v", c.name, c.want, got)
		}
	}
}

func TestExplainIneligible(t *testing.T) {
	if got := ExplainIneligible(vlessRealityMap("节点A")); got != "" {
		t.Errorf("适用节点原因应为空，得到 %q", got)
	}
	for _, c := range []struct {
		name string
		node map[string]interface{}
		want string
	}{
		{"VMess 缺 UUID", map[string]interface{}{"type": "vmess", "name": "x", "server": "example.com", "port": 443}, "没有填 UUID"},
		{"Hy2 缺密码", map[string]interface{}{"type": "hysteria2", "name": "x", "server": "example.com", "port": 443}, "没有填密码"},
		{"TT 缺用户名", map[string]interface{}{"type": "trusttunnel", "name": "x", "server": "example.com", "port": 443}, "没有填用户名"},
		{"TT 缺 SNI", map[string]interface{}{"type": "trusttunnel", "name": "x", "server": "example.com", "port": 443, "username": "u", "password": "p"}, "没有填 SNI"},
		{"未知类型", map[string]interface{}{"type": "snell", "name": "x", "server": "example.com", "port": 443}, "不支持该协议类型"},
		{"无 TLS", func() map[string]interface{} {
			m := vlessRealityMap("x")
			m["tls"] = false
			return m
		}(), "没有开 TLS"},
		{"无公钥", func() map[string]interface{} {
			m := vlessRealityMap("x")
			m["reality-opts"] = map[string]interface{}{"short-id": "0000000000000000"}
			return m
		}(), "没有 Reality 公钥"},
		{"无 short-id", func() map[string]interface{} {
			m := vlessRealityMap("x")
			m["reality-opts"] = map[string]interface{}{"public-key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}
			return m
		}(), "没有 Reality short-id"},
		{"flow 不支持", func() map[string]interface{} {
			m := vlessRealityMap("x")
			m["flow"] = "other"
			return m
		}(), "不支持该 flow"},
		{"network 不是 TCP", func() map[string]interface{} {
			m := vlessRealityMap("x")
			m["network"] = "grpc"
			return m
		}(), "不支持该传输层"},
	} {
		got := ExplainIneligible(c.node)
		if got == "" {
			t.Errorf("%s：原因不应为空", c.name)
			continue
		}
		if !strings.Contains(got, c.want) {
			t.Errorf("%s：原因应含 %q，得到 %q", c.name, c.want, got)
		}
	}
}

func TestNormalizeCoreChoice(t *testing.T) {
	if got := normalizeCoreChoice(""); got != CoreChoiceMihomo {
		t.Errorf("空应回落 mihomo，得到 %q", got)
	}
	if got := normalizeCoreChoice("jc-core"); got != CoreChoiceJcCore {
		t.Errorf("jc-core 应保留，得到 %q", got)
	}
	if got := normalizeCoreChoice("bogus"); got != CoreChoiceMihomo {
		t.Errorf("非法值应回落 mihomo，得到 %q", got)
	}
}

func TestCoreChoiceNote(t *testing.T) {
	// 默认核心：不提示
	a := &App{state: AppState{CoreChoice: "mihomo", SelectedNode: "节点B"}, proxyMaps: []interface{}{
		map[string]interface{}{"type": "trojan", "name": "节点B", "server": "example.com", "port": 443},
	}}
	a.mu.Lock()
	if got := a.coreChoiceNoteLocked(); got != "" {
		t.Errorf("默认核心不应提示，得到 %q", got)
	}
	a.mu.Unlock()

	// 自研核 + 当前节点适用：不提示
	a.state.CoreChoice = "jc-core"
	a.state.SelectedNode = "节点A"
	a.proxyMaps = append(a.proxyMaps, vlessRealityMap("节点A"))
	a.mu.Lock()
	if got := a.coreChoiceNoteLocked(); got != "" {
		t.Errorf("适用节点不应提示，得到 %q", got)
	}
	a.mu.Unlock()

	// 自研核 + 当前节点不适用：提示（只提示、不切换——设置值仍是 jc-core）
	a.state.SelectedNode = "节点B"
	a.mu.Lock()
	note := a.coreChoiceNoteLocked()
	a.mu.Unlock()
	if note == "" {
		t.Fatal("不适用节点应提示")
	}
	if a.state.CoreChoice != "jc-core" {
		t.Errorf("提示时设置值不应被悄悄改回 mihomo，得到 %q", a.state.CoreChoice)
	}
}

func TestCoreChoiceSettingsRoundTrip(t *testing.T) {
	defer setTestApp(t, &App{state: AppState{Language: "zh"}, dataDir: t.TempDir()})()
	// 非法值拒绝
	rec := postJSON(t, apiSettings, "/api/settings", `{"core_choice":"bogus"}`)
	v := decodeOK(t, rec)
	if v["ok"] != false {
		t.Fatalf("非法核心选择应拒绝，实际：%s", rec.Body.String())
	}
	// 合法值保存 + 回显
	rec = postJSON(t, apiSettings, "/api/settings", `{"core_choice":"jc-core"}`)
	v = decodeOK(t, rec)
	if v["ok"] != true {
		t.Fatalf("保存 jc-core 应 ok，实际：%s", rec.Body.String())
	}
	rec = getJSON(t, apiSettings, "/api/settings")
	v = decodeOK(t, rec)
	if v["core_choice"] != "jc-core" {
		t.Fatalf("GET 应回显 jc-core，实际：%s", rec.Body.String())
	}
	// 没选中节点时不提示（没有“当前节点”可回落）
	if v["core_choice_note"] != "" {
		t.Fatalf("没选中节点时不应提示，实际：%s", rec.Body.String())
	}
}
