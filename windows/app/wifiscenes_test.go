package main

import (
	"testing"
	"time"
)

func TestMatchWifiScene(t *testing.T) {
	scenes := []WifiScene{
		{ID: "1", Name: "家里", SSID: "Home-WiFi", Mode: "direct"},
		{ID: "2", Name: "公司", SSID: "Office-5G", Mode: "rule"},
	}
	if got := matchWifiScene(scenes, "home-wifi"); got == nil || got.Name != "家里" {
		t.Fatal("SSID 匹配应忽略大小写")
	}
	if got := matchWifiScene(scenes, "Office-5G"); got == nil || got.Name != "公司" {
		t.Fatal("应命中公司规则")
	}
	if got := matchWifiScene(scenes, "咖啡厅"); got != nil {
		t.Fatal("没配的 Wi-Fi 不应命中")
	}
	if got := matchWifiScene(scenes, ""); got != nil {
		t.Fatal("空 SSID 不应命中")
	}
	if got := matchWifiScene(nil, "Home-WiFi"); got != nil {
		t.Fatal("没规则不应命中")
	}
}

func TestValidWifiScene(t *testing.T) {
	if err := validWifiScene(WifiScene{SSID: "Home", Mode: "direct", Power: "off"}); err != nil {
		t.Fatalf("合法规则应通过：%v", err)
	}
	if err := validWifiScene(WifiScene{SSID: "Home"}); err != nil {
		t.Fatal("只填 SSID 也合法（其余字段不动）")
	}
	if err := validWifiScene(WifiScene{}); err == nil {
		t.Fatal("SSID 为空应不通过")
	}
	if err := validWifiScene(WifiScene{SSID: "Home", Mode: "tun"}); err == nil {
		t.Fatal("模式写错应不通过")
	}
	if err := validWifiScene(WifiScene{SSID: "Home", Power: "toggle"}); err == nil {
		t.Fatal("开关写错应不通过")
	}
}

func TestWifiSceneManualCooldown(t *testing.T) {
	a := &App{}
	if a.wifiSceneCoolingDown() {
		t.Fatal("没手动动过不应在冷却中")
	}
	a.noteManualAction()
	if !a.wifiSceneCoolingDown() {
		t.Fatal("刚手动动过应在冷却中")
	}
	a.mu.Lock()
	a.manualActionAt = time.Now().Add(-11 * time.Minute)
	a.mu.Unlock()
	if a.wifiSceneCoolingDown() {
		t.Fatal("10 分钟前动过手，冷却应已过")
	}
}
