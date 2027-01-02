//go:build !windows

// wifiscenes_other.go：v2.9.0 Wi-Fi 场景的 Linux 桩。
// Linux 测试版只存规则（设置里能配），不监听 Wi-Fi、不自动执行。
package main

import (
	"net/http"
)

// currentWifiSSID：Linux 桩，不取 SSID。
func currentWifiSSID() string { return "" }

// wifiSceneLoop：Linux 桩，不轮询。
func (a *App) wifiSceneLoop() {}

// applyWifiScene：Linux 桩，不执行。
func (a *App) applyWifiScene(sc WifiScene) error {
	return errWifiSceneUnsupported
}

// apiWifiScenes：Linux 桩，只读规则，执行不支持。
func apiWifiScenes(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		scenes := append([]WifiScene{}, app.state.WifiScenes...)
		enabled := app.state.WifiScenesEnabled
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{
			"ok": true, "enabled": enabled, "scenes": scenes,
			"current_ssid": "", "unsupported": true,
		})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": false, "error": "Wi-Fi 场景只在 Windows 上执行"})
}
