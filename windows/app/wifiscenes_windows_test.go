//go:build windows

package main

import "testing"

func TestParseNetshSSID(t *testing.T) {
	// 中文 Windows 的 netsh wlan show interfaces 输出片段
	out := `
    名称                   : WLAN
    描述                   : Intel(R) Wi-Fi 6 AX201
    GUID                   : 00000000-0000-0000-0000-000000000000
    物理地址               : aa:bb:cc:dd:ee:ff
    状态                   : 已连接
    SSID                   : Home-WiFi
    BSSID                  : 11:22:33:44:55:66
    网络类型               : 结构
`
	if got := parseNetshSSID(out); got != "Home-WiFi" {
		t.Fatalf("应解析出 Home-WiFi，实际 %q", got)
	}
	// 英文输出
	en := "    Name                   : Wi-Fi\n    SSID                   : Office-5G\n    BSSID                  : 11:22:33:44:55:66\n"
	if got := parseNetshSSID(en); got != "Office-5G" {
		t.Fatalf("英文输出应解析出 Office-5G，实际 %q", got)
	}
	// 没连 Wi-Fi
	if got := parseNetshSSID("    状态 : 已断开连接\n"); got != "" {
		t.Fatalf("没连 Wi-Fi 应返回空，实际 %q", got)
	}
	// 只有 BSSID 没有 SSID（别把 BSSID 当 SSID）
	if got := parseNetshSSID("    BSSID : 11:22:33:44:55:66\n"); got != "" {
		t.Fatalf("只有 BSSID 时应返回空，实际 %q", got)
	}
	// SSID 带空格
	if got := parseNetshSSID("    SSID : My Home Wifi\n"); got != "My Home Wifi" {
		t.Fatalf("SSID 带空格应原样保留，实际 %q", got)
	}
}
