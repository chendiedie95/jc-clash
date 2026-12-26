// approutes.go：分应用走不同节点（v2.3.1）。
//
// 每个应用可以指定走哪个节点（比如 X 走云悠、视频走圣何塞），不指定的走当前选中的节点。
// 设置放在设置 → 按应用分流里；Windows 用 exe 路径。
// 生成规则时放在最前面（优先于自定义规则与内置规则，首条命中即停）。
// 带 \ 或 / 的当全路径（PROCESS-PATH，只在 Windows 上生效），否则当进程名（PROCESS-NAME）。
package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
)

// AppRoute：一个应用（exe 全路径或进程名）固定走一个节点。
type AppRoute struct {
	App  string `json:"app"`  // exe 全路径（如 C:\Program Files\X\chrome.exe）或进程名（如 chrome.exe）
	Node string `json:"node"` // 节点名
}

// appRouteRule：一条分流规则。
func appRouteRule(r AppRoute) string {
	if strings.Contains(r.App, "\\") || strings.Contains(r.App, "/") {
		return "PROCESS-PATH," + r.App + "," + r.Node
	}
	return "PROCESS-NAME," + r.App + "," + r.Node
}

// validAppRoute：应用非空、节点在当前节点列表里。
func validAppRoute(r AppRoute, known map[string]bool) error {
	if strings.TrimSpace(r.App) == "" {
		return fmt.Errorf("应用不能为空")
	}
	if r.Node == "" || !known[r.Node] {
		return fmt.Errorf("节点 %q 不在当前订阅里", r.Node)
	}
	return nil
}

func apiAppRoutes(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		app.mu.Lock()
		defer app.mu.Unlock()
		routes := app.state.AppRoutes
		if routes == nil {
			routes = []AppRoute{}
		}
		writeJSON(w, map[string]interface{}{"ok": true, "routes": routes})
		return
	}
	var req struct {
		Action string     `json:"action"` // add | delete | 空=整表替换
		Route  AppRoute   `json:"route"`
		Index  int        `json:"index"`
		Routes []AppRoute `json:"routes"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": "参数错误"})
		return
	}
	known := map[string]bool{}
	app.mu.Lock()
	for _, n := range app.proxies {
		known[n] = true
	}
	routes := append([]AppRoute{}, app.state.AppRoutes...)
	app.mu.Unlock()
	switch req.Action {
	case "add":
		rt := req.Route
		rt.App = strings.TrimSpace(rt.App)
		if err := validAppRoute(rt, known); err != nil {
			writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
			return
		}
		for _, old := range routes {
			if strings.EqualFold(old.App, rt.App) {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "应用 " + rt.App + " 已经有了"})
				return
			}
		}
		routes = append(routes, rt)
	case "delete":
		if req.Index < 0 || req.Index >= len(routes) {
			writeJSON(w, map[string]interface{}{"ok": false, "error": "序号不对"})
			return
		}
		routes = append(routes[:req.Index], routes[req.Index+1:]...)
	case "":
		// 整表替换（老接口）：逐条校验，不重复
		seen := map[string]bool{}
		var replaced []AppRoute
		for _, rt := range req.Routes {
			rt.App = strings.TrimSpace(rt.App)
			if err := validAppRoute(rt, known); err != nil {
				writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
				return
			}
			key := strings.ToLower(rt.App)
			if seen[key] {
				writeJSON(w, map[string]interface{}{"ok": false, "error": "应用 " + rt.App + " 重复了"})
				return
			}
			seen[key] = true
			replaced = append(replaced, rt)
		}
		if replaced == nil {
			replaced = []AppRoute{}
		}
		routes = replaced
	default:
		writeJSON(w, map[string]interface{}{"ok": false, "error": "未知操作"})
		return
	}
	if routes == nil {
		routes = []AppRoute{}
	}
	app.mu.Lock()
	app.state.AppRoutes = routes
	app.mu.Unlock()
	app.saveState()
	// 规则变了要重写配置并重启核心才生效（没导入订阅时只保存，不报错）
	if err := app.rewriteAndRestart(); err != nil {
		writeJSON(w, map[string]interface{}{"ok": false, "error": err.Error()})
		return
	}
	writeJSON(w, map[string]interface{}{"ok": true, "routes": routes})
}
