//go:build windows

package main

// 浏览器导入的 Wails 实现（Windows 专属）：复用已有的主窗口 WebView2，
// 不开第二窗口、不引新原生依赖。
//  - navigateTo：主窗口导航到订阅 URL（Wails v2 没有 WindowSetURL，
//    只能 ExecJS 改 window.location.href）。
//  - execJS：在当前页执行 JS（给远程页重注 watcher 脚本）。
//  - reloadApp：回到主界面（重新加载内嵌的 ui.html）。

import (
	"strconv"

	"github.com/wailsapp/wails/v2/pkg/runtime"
)

type wailsCFNavigator struct{}

func (wailsCFNavigator) navigateTo(url string) {
	if wailsCtx != nil {
		runtime.WindowExecJS(wailsCtx, "window.location.href = "+strconv.Quote(url)+";")
	}
}

func (wailsCFNavigator) execJS(js string) {
	if wailsCtx != nil {
		runtime.WindowExecJS(wailsCtx, js)
	}
}

func (wailsCFNavigator) reloadApp() {
	if wailsCtx != nil {
		runtime.WindowReloadApp(wailsCtx)
	}
}
