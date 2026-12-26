// gamemode.go：游戏加速模式（v2.3.1）。
//
// 入口在设置 → 分流规则里（不摆主界面）。一点就切到当前延迟最低的节点，
// 分流改成全局代理（全部流量走最快节点，游戏流量不绕直连）；
// 再点一次恢复原来的节点和规则。切过去时发一条通知。
package main

import (
	"encoding/json"
	"fmt"
	"net/http"
)

// pickFastestNode：从一轮测速结果里挑延迟最低的可用节点（delay<0 的不算）。
func pickFastestNode(delays map[string]int, candidates []string) string {
	best := ""
	bestMs := 0
	for _, n := range candidates {
		d, ok := delays[n]
		if !ok || d < 0 {
			continue
		}
		if best == "" || d < bestMs {
			best, bestMs = n, d
		}
	}
	return best
}

// apiGameMode：游戏加速开关。POST {on: bool}。
func apiGameMode(w http.ResponseWriter, r *http.Request) {
	var req struct {
		On bool `json:"on"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	app.mu.Lock()
	on := app.state.GameMode
	curNode := app.state.SelectedNode
	curMode := app.state.Mode
	savedNode := app.state.GameSavedNode
	savedMode := app.state.GameSavedMode
	app.mu.Unlock()
	if req.On == on {
		writeJSON(w, map[string]interface{}{"ok": true, "game_mode": on})
		return
	}
	if req.On {
		if !app.running {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "代理未开启"})
			return
		}
		delays, _, _ := app.measureAllDelays()
		best := pickFastestNode(delays, app.proxies)
		if best == "" {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "没有能用的节点（都测不通）"})
			return
		}
		app.mu.Lock()
		app.state.GameMode = true
		app.state.GameSavedNode = curNode
		app.state.GameSavedMode = curMode
		app.mu.Unlock()
		app.saveState()
		// 切节点（内部切，不动手动选择记录）；分流改全局代理（全部流量走最快节点）
		if err := app.selectNodeInternal(best); err != nil {
			app.mu.Lock()
			app.state.GameMode = false
			app.state.GameSavedNode = ""
			app.state.GameSavedMode = ""
			app.mu.Unlock()
			app.saveState()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "切节点失败：" + err.Error()})
			return
		}
		app.mu.Lock()
		app.state.Mode = "global"
		app.mu.Unlock()
		app.saveState()
		// 分流改全局代理要重写配置并重启核心（只调控制器改 mode 的话，配置里的地理库规则还在，
		// 核心重启后还会加载；重写后配置里不写地理库规则，地理库文件也会删掉，才真的省内存）
		if err := app.rewriteAndRestart(); err != nil {
			app.mu.Lock()
			app.state.GameMode = false
			app.state.GameSavedNode = ""
			app.state.GameSavedMode = ""
			app.mu.Unlock()
			app.saveState()
			writeJSON(w, map[string]interface{}{"ok": false, "error": "切换分流失败：" + err.Error()})
			return
		}
		notifyUser("游戏加速已开启", fmt.Sprintf("已切到延迟最低的节点 %s（%dms），全部流量走该节点", best, delays[best]))
		writeJSON(w, map[string]interface{}{"ok": true, "game_mode": true, "node": best, "delay": delays[best]})
		return
	}
	// 关：恢复记下的节点和规则
	if savedMode == "" {
		savedMode = "rule"
	}
	app.mu.Lock()
	app.state.GameMode = false
	app.state.GameSavedNode = ""
	app.state.GameSavedMode = ""
	app.mu.Unlock()
	app.saveState()
	if savedNode != "" {
		_ = app.selectNode(savedNode)
	}
	app.mu.Lock()
	app.state.Mode = savedMode
	app.mu.Unlock()
	app.saveState()
	// 恢复规则要重写配置并重启核心（只调控制器改 mode 的话，切回懒人规则时核心手里还是
	// 全局模式下写的兜底规则，国内直连和广告拦截都不会生效）
	if app.running {
		if err := app.rewriteAndRestart(); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "恢复分流失败：" + err.Error()})
			return
		}
	}
	notifyUser("游戏加速已关闭", fmt.Sprintf("已恢复节点 %s 与%s", savedNode, modeLabel(savedMode)))
	writeJSON(w, map[string]interface{}{"ok": true, "game_mode": false, "node": savedNode, "mode": savedMode})
}
