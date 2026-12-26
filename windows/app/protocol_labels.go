// protocol_labels.go：节点协议徽章文案（v2.3.1；原协议筛选胶囊已撤，见下）。
//
// 2026-12-21 15:15 用户定：主界面上的协议筛选胶囊（全部/VLESS/Hy2/SS/Trojan
// 那一行）撤掉，协议不用单独筛；选节点时看节点卡片上的协议徽章就行。
// 本文件只剩徽章用的三个函数：protoLabelFor、protoTypeOf、proxyTypes
// （/api/proxies 返回 types，界面在节点卡片上画徽章）。
// 已删的死代码：presentProtocols、protoMatches、validProtoFilter、
// protoFilterOrder、protoFilterAll、protoFilterOther。
//
// 标签用短写法：Hy2（不是 Hysteria2）、SS（不是 Shadowsocks）。
package main

import "strings"

// protoLabelFor：订阅里 type 字段（小写）→ 徽章文案。
// 标签用短写法：Hy2（不是 Hysteria2）、SS（不是 Shadowsocks）、TT、VMess、AnyTLS。
func protoLabelFor(typ string) string {
	switch strings.ToLower(strings.TrimSpace(typ)) {
	case "vless":
		return "VLESS"
	case "hysteria2":
		return "Hy2"
	case "ss", "shadowsocks":
		return "SS"
	case "trojan":
		return "Trojan"
	case "tuic":
		return "TUIC"
	case "socks5", "socks":
		return "SOCKS5"
	case "http":
		return "HTTP"
	case "trusttunnel":
		return "TT"
	case "vmess":
		return "VMess"
	case "anytls":
		return "AnyTLS"
	default:
		return "其他"
	}
}

// protoTypeOf 取一条代理节点（proxyMaps 里的 map）的 type 字段（小写）。
func protoTypeOf(proxy interface{}) string {
	m, ok := proxy.(map[string]interface{})
	if !ok {
		return ""
	}
	t, _ := m["type"].(string)
	return strings.ToLower(strings.TrimSpace(t))
}

// proxyTypes：节点名 → 协议徽章文案（/api/proxies 返回给界面画协议徽章用）。
func proxyTypes(proxies []interface{}) map[string]string {
	out := map[string]string{}
	for _, p := range proxies {
		m, ok := p.(map[string]interface{})
		if !ok {
			continue
		}
		name, _ := m["name"].(string)
		if name == "" {
			continue
		}
		out[name] = protoLabelFor(protoTypeOf(p))
	}
	return out
}
