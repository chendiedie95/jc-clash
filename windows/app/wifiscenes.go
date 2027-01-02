// wifiscenes.go：v2.9.0 Wi-Fi 场景的平台无关部分（规则结构、匹配、
// 校验、手动冷却）。取 SSID 与轮询执行在 wifiscenes_windows.go，
// Linux 桩在 wifiscenes_other.go。
package main

import (
	"errors"
	"fmt"
	"strings"
	"time"
)

const (
	wifiSceneManualCooldown = 10 * time.Minute
	wifiSceneMaxRules       = 16
)

// errWifiSceneUnsupported：非 Windows 平台不支持执行 Wi-Fi 场景。
var errWifiSceneUnsupported = errors.New("Wi-Fi 场景只在 Windows 上执行")

// WifiScene：一条 Wi-Fi 场景规则。Mode/Node/Power 留空表示不动。
type WifiScene struct {
	ID    string `json:"id"`
	Name  string `json:"name"`  // 规则名（界面显示用）
	SSID  string `json:"ssid"`  // Wi-Fi 名（精确匹配，忽略大小写）
	Mode  string `json:"mode"`  // "" 不动 | rule | global | direct
	Node  string `json:"node"`  // "" 不动 | 节点名
	Power string `json:"power"` // "" 不动 | on | off
}

// matchWifiScene：按 SSID 精确匹配（忽略大小写），第一条命中为准。
func matchWifiScene(scenes []WifiScene, ssid string) *WifiScene {
	if ssid == "" {
		return nil
	}
	for i := range scenes {
		if scenes[i].SSID == "" {
			continue
		}
		if strings.EqualFold(scenes[i].SSID, ssid) {
			return &scenes[i]
		}
	}
	return nil
}

// validWifiScene：规则校验（SSID 必须填；模式/开关只认合法值；
// 节点名只校验非空，应用时不存在再报错）。
func validWifiScene(s WifiScene) error {
	if strings.TrimSpace(s.SSID) == "" {
		return fmt.Errorf("Wi-Fi 名（SSID）不能为空")
	}
	switch s.Mode {
	case "", "rule", "global", "direct":
	default:
		return fmt.Errorf("模式只能是 rule、global 或 direct")
	}
	switch s.Power {
	case "", "on", "off":
	default:
		return fmt.Errorf("开关只能是 on 或 off")
	}
	return nil
}

// noteManualAction：用户手动切模式/节点/开关时记一笔，10 分钟内
// Wi-Fi 场景不自动动作（apiSelect/apiPower/apiMode 里调）。
func (a *App) noteManualAction() {
	a.mu.Lock()
	a.manualActionAt = time.Now()
	a.mu.Unlock()
}

// wifiSceneCoolingDown：手动冷却中（用户 10 分钟内动过手）。
func (a *App) wifiSceneCoolingDown() bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	return !a.manualActionAt.IsZero() && time.Since(a.manualActionAt) < wifiSceneManualCooldown
}
