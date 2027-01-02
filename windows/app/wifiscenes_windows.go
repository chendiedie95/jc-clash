//go:build windows

// wifiscenes_windows.go：v2.9.0 Wi-Fi 场景（Windows 先行）。
// 按当前 Wi-Fi 网络（SSID）自动切换配置/模式/开关，例如在家直连、
// 在公司走代理。规则放设置里、用户自己配；默认关闭，不自动执行
// 任何用户没配过的动作。安卓先不做（取 SSID 要位置权限）。
//
// 实现：每 30 秒 netsh wlan show interfaces 看一次 SSID，变了才
// 匹配规则（精确名、忽略大小写）；用户手动切模式/节点/开关后
// 10 分钟冷却（镜像安卓 SsidAuto），冷却内不自动动作。
// 只执行规则里填了的字段（空字段不动）。
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"os/exec"
	"strings"
	"time"
)

const wifiScenePollInterval = 30 * time.Second

// parseNetshSSID：解析 `netsh wlan show interfaces` 的输出，取第一
// 个接口的 SSID。netsh 的字段名各语言基本仍是 "SSID"（中文系统也是
// "SSID : xxx"），解析失败返回 ""（不动作，不报错）。
func parseNetshSSID(out string) string {
	for _, line := range strings.Split(out, "\n") {
		line = strings.TrimSpace(line)
		if !strings.HasPrefix(line, "SSID") {
			continue
		}
		rest := strings.TrimSpace(strings.TrimPrefix(line, "SSID"))
		if !strings.HasPrefix(rest, ":") {
			continue
		}
		ssid := strings.TrimSpace(strings.TrimPrefix(rest, ":"))
		if ssid != "" {
			return ssid
		}
	}
	return ""
}

// currentWifiSSID：当前连上的 Wi-Fi 名（没连 Wi-Fi / 解析失败返回 ""）。
func currentWifiSSID() string {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "netsh", "wlan", "show", "interfaces")
	var stdout bytes.Buffer
	cmd.Stdout = &stdout
	if err := cmd.Run(); err != nil {
		return ""
	}
	return parseNetshSSID(stdout.String())
}

// wifiSceneLoop：30 秒轮询一次，SSID 变化才匹配并应用规则。
func (a *App) wifiSceneLoop() {
	t := time.NewTicker(wifiScenePollInterval)
	defer t.Stop()
	for range t.C {
		a.mu.Lock()
		enabled := a.state.WifiScenesEnabled
		scenes := append([]WifiScene{}, a.state.WifiScenes...)
		lastSSID := a.lastWifiSSID
		a.mu.Unlock()
		if !enabled || len(scenes) == 0 {
			continue
		}
		ssid := currentWifiSSID()
		a.mu.Lock()
		a.lastWifiSSID = ssid
		a.mu.Unlock()
		if ssid == lastSSID {
			continue // 没变不动作
		}
		sc := matchWifiScene(scenes, ssid)
		if sc == nil {
			continue // 没配这条 Wi-Fi 的规则，不动作
		}
		if a.wifiSceneCoolingDown() {
			logger.Printf("Wi-Fi 场景：连上 %q，命中规则 %q，但用户 10 分钟内手动动过，先不自动切换", ssid, sc.Name)
			continue
		}
		logger.Printf("Wi-Fi 场景：连上 %q，执行规则 %q", ssid, sc.Name)
		if err := a.applyWifiScene(*sc); err != nil {
			logger.Printf("Wi-Fi 场景规则 %q 执行失败：%v", sc.Name, err)
		}
	}
}

// applyWifiScene：执行一条规则（只执行填了的字段）。
func (a *App) applyWifiScene(sc WifiScene) error {
	if sc.Power == "on" {
		if _, err := a.powerOnWithFallback(); err != nil {
			return fmt.Errorf("开代理失败：%v", err)
		}
	} else if sc.Power == "off" {
		a.powerOff()
	}
	if sc.Mode != "" {
		a.mu.Lock()
		a.state.Mode = sc.Mode
		a.mu.Unlock()
		a.saveState()
		if err := a.rewriteAndRestart(); err != nil {
			return fmt.Errorf("切模式失败：%v", err)
		}
	}
	if sc.Node != "" {
		if err := a.selectNode(sc.Node); err != nil {
			return fmt.Errorf("切节点失败：%v", err)
		}
	}
	return nil
}

// apiWifiScenes：GET 查规则+开关+当前 SSID；POST 增/改/删/启停。
func apiWifiScenes(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		scenes := append([]WifiScene{}, app.state.WifiScenes...)
		enabled := app.state.WifiScenesEnabled
		app.mu.Unlock()
		writeJSON(w, map[string]interface{}{
			"ok": true, "enabled": enabled, "scenes": scenes,
			"current_ssid": currentWifiSSID(),
		})
		return
	}
	var req struct {
		Action  string    `json:"action"` // add | update | delete | enable | disable
		Scene   WifiScene `json:"scene"`
		ID      string    `json:"id"`
		Enabled bool      `json:"enabled"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	defer app.mu.Unlock()
	switch req.Action {
	case "enable", "disable":
		app.state.WifiScenesEnabled = req.Action == "enable"
		app.saveState()
		writeJSON(w, map[string]interface{}{"ok": true, "enabled": app.state.WifiScenesEnabled})
	case "add", "update":
		if err := validWifiScene(req.Scene); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		if req.Action == "add" {
			if len(app.state.WifiScenes) >= wifiSceneMaxRules {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "Wi-Fi 场景最多 16 条"})
				return
			}
			for _, s := range app.state.WifiScenes {
				if strings.EqualFold(s.SSID, req.Scene.SSID) {
					writeJSON(w, map[string]interface{}{"ok": false, "error": "这个 Wi-Fi 已有规则了"})
					return
				}
			}
			if req.Scene.ID == "" {
				req.Scene.ID = "ws-" + fmt.Sprint(time.Now().UnixMilli())
			}
			app.state.WifiScenes = append(app.state.WifiScenes, req.Scene)
		} else {
			found := false
			for i := range app.state.WifiScenes {
				if app.state.WifiScenes[i].ID == req.Scene.ID {
					app.state.WifiScenes[i] = req.Scene
					found = true
					break
				}
			}
			if !found {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "找不到这条规则"})
				return
			}
		}
		app.saveState()
		writeJSON(w, map[string]interface{}{"ok": true, "scenes": app.state.WifiScenes})
	case "delete":
		kept := app.state.WifiScenes[:0]
		for _, s := range app.state.WifiScenes {
			if s.ID != req.ID {
				kept = append(kept, s)
			}
		}
		app.state.WifiScenes = kept
		app.saveState()
		writeJSON(w, map[string]interface{}{"ok": true, "scenes": app.state.WifiScenes})
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知动作"})
	}
}
