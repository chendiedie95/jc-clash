// quickaction.go：快捷动作（v2.3.5 修）。
//
// 背景：v2.3.5 之前，开始菜单快捷方式（“开关代理”--toggle、“切换到最快节点”
// --fastest）建出来了，但 main.go 里根本没有处理这两个参数的代码，点了
// 等于白点——快捷方式是死的，跳转列表的任务点了也会一样死。这里补上：
//
//   - 主程序已在跑：新起的进程探到已在跑的实例（127.0.0.1:18080~18089 的
//     /api/status），把动作转发过去，自己直接退出，不抢端口、不重复起核心；
//   - 主程序没在跑：新进程正常启动，界面就绪后自己执行一次该动作，继续常驻。
//
// 转发只走本机回环地址，不出本机。toggle 读 /api/status 的 running 字段再
// 反着调 /api/power；fastest 调新增的 /api/select-fastest（测一轮延迟，
// 挑最快的切过去，不满足 50ms 差距也切——用户亲手点的，别替他犹豫）。

package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"time"
)

// quickActionPorts：已在跑的实例可能占的界面端口（freePort 从 18080 起漂）。
const (
	quickActionPortStart = 18080
	quickActionPortEnd   = 18089
)

// probeRunningInstance：探一个端口是不是已在跑的 JCGo 实例，
// 是就返回它的 /api/status 里的 running 状态。
func probeRunningInstance(port int) (bool, bool) {
	client := &http.Client{Timeout: 2 * time.Second}
	resp, err := client.Get(fmt.Sprintf("http://127.0.0.1:%d/api/status", port))
	if err != nil {
		return false, false
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return false, false
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return false, false
	}
	var st struct {
		OK      bool `json:"ok"`
		Running bool `json:"running"`
	}
	if err := json.Unmarshal(body, &st); err != nil || !st.OK {
		return false, false
	}
	return true, st.Running
}

// postJSONToInstance：向已在跑的实例 POST 一个 JSON 请求，返回是否成功。
func postJSONToInstance(port int, path string, reqBody interface{}) (map[string]interface{}, error) {
	b, _ := json.Marshal(reqBody)
	client := &http.Client{Timeout: 35 * time.Second}
	resp, err := client.Post(fmt.Sprintf("http://127.0.0.1:%d%s", port, path), "application/json", bytes.NewReader(b))
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	var out map[string]interface{}
	if err := json.Unmarshal(body, &out); err != nil {
		return nil, fmt.Errorf("实例返回的不是 JSON：%s", string(body))
	}
	if ok, _ := out["ok"].(bool); !ok {
		if msg, _ := out["error"].(string); msg != "" {
			return out, fmt.Errorf("%s", msg)
		}
		return out, fmt.Errorf("实例返回 ok=false")
	}
	return out, nil
}

// forwardQuickAction：把快捷动作转发给已在跑的实例。转发成功返回 true
// （调用方直接退出）；没有实例在跑返回 false（调用方正常启动、
// 自己执行动作）。
func forwardQuickAction(action string) bool {
	for port := quickActionPortStart; port <= quickActionPortEnd; port++ {
		found, running := probeRunningInstance(port)
		if !found {
			continue
		}
		var err error
		switch action {
		case "toggle":
			_, err = postJSONToInstance(port, "/api/power", map[string]bool{"on": !running})
		case "fastest":
			_, err = postJSONToInstance(port, "/api/select-fastest", map[string]interface{}{})
		default:
			return false
		}
		if err != nil {
			logger.Printf("快捷动作转发给端口 %d 的实例失败: %v", port, err)
			return false
		}
		logger.Printf("快捷动作 %q 已转发给正在运行的实例（端口 %d）", action, port)
		return true
	}
	return false
}

// selectFastestNow：测一轮全部节点延迟，挑最快的切过去（用户亲手点的，
// 不设 50ms 门槛）。返回切到的节点名与延迟。
func (a *App) selectFastestNow() (string, int, error) {
	if !a.running {
		return "", 0, fmt.Errorf("代理未开启，先开代理再切最快节点")
	}
	delays, _, _ := a.measureAllDelaysForce(true)
	best := pickFastestNode(delays, a.proxies)
	if best == "" {
		return "", 0, fmt.Errorf("没有能用的节点（都测不通）")
	}
	if err := a.selectNode(best); err != nil {
		return "", 0, fmt.Errorf("切节点失败：%v", err)
	}
	return best, delays[best], nil
}

// apiSelectFastest：POST /api/select-fastest，测一轮、切到最快节点。
func apiSelectFastest(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "只支持 POST"})
		return
	}
	node, ms, err := app.selectFastestNow()
	if err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	notifyUser("JCGo", fmt.Sprintf("已切到最快节点“%s”（%dms）", node, ms))
	writeJSON(w, map[string]interface{}{"ok": true, "node": node, "delay_ms": ms})
}

// runQuickAction：本进程执行快捷动作（主程序没在跑、新进程自己启动时走这里）。
// 在 goroutine 里跑，别堵住托盘/界面启动。
func (a *App) runQuickAction(action string) {
	switch action {
	case "toggle":
		a.mu.Lock()
		wasRunning := a.running
		a.mu.Unlock()
		if wasRunning {
			a.powerOff()
			a.playToggleSound(false)
			logger.Println("快捷动作：已关闭代理")
		} else {
			if _, err := a.powerOnWithFallback(); err != nil {
				a.lastErr = err.Error()
				logger.Printf("快捷动作：开启代理失败: %v", err)
				return
			}
			a.playToggleSound(true)
			logger.Println("快捷动作：已开启代理")
		}
	case "fastest":
		node, ms, err := a.selectFastestNow()
		if err != nil {
			logger.Printf("快捷动作：切最快节点失败: %v", err)
			return
		}
		logger.Printf("快捷动作：已切到最快节点 %q（%dms）", node, ms)
	}
}
