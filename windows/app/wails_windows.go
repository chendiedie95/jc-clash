//go:build windows

package main

// Wails 版桌面入口（v2.4.1）：把原来“exe + 浏览器界面”改成原生窗口。
// 选的路子是最小改动：后端（HTTP 服务、mihomo/jc-core、系统代理、订阅更新）
// 一行不改、继续跑在进程内；Wails 窗口只承载现成的网页界面。
// 界面怎么来：AssetServer 的 Assets 是内嵌的 ui.html，/api/* 这些接口
// 在 Assets 里找不到就回落到 Handler——Handler 就是 main 里那套现成的 mux，
// 所以界面里的相对路径 fetch('/api/...') 直接打到本进程的 handler，不用走
// 127.0.0.1:18080 那台服务器。18080 的服务器照样起着（快捷动作转发、
// 跳转列表、看门狗还靠它），只是界面不再用浏览器打开它。
// 托盘：Wails v2.17 没有能用的内置托盘 API（menumanager 里的托盘代码没接线），
// 继续用现成的 getlantern/systray，但它要和 Wails 各占一个消息循环：
// Wails 占主线程，systray 放 goroutine 跑（Wails 官方文档推荐的就是这套组合）。

import (
	"context"
	"embed"
	"net/http"

	"github.com/wailsapp/wails/v2"
	"github.com/wailsapp/wails/v2/pkg/options"
	"github.com/wailsapp/wails/v2/pkg/options/assetserver"
	"github.com/wailsapp/wails/v2/pkg/runtime"
)

//go:embed ui.html
var wailsAssets embed.FS

// wailsCtx 是 OnStartup 交出来的上下文，托盘菜单回调靠它调窗口
// （WindowShow/Quit 只能拿这个 ctx）。托盘在 OnStartup 之后才起，
// 所以回调触发时它一定已经有了。
var wailsCtx context.Context

// wailsMode 标记这是 Wails 版：界面走原生窗口，不再打开浏览器。
const wailsMode = true

// runDesktop 启动原生窗口（Windows 上阻塞到退出；托盘在 OnStartup 里起）。
func runDesktop(mux *http.ServeMux) {
	// 2.7.1：先查 WebView2 在不在——缺了 Wails 只会静默退出，
	// 用户看到的就是“双击没反应”。缺了就弹提示、问要不要去下载。
	ensureWebView2OrExit()
	// 浏览器导入用主窗口的 WebView2（见 cfimport.go 的评估结论）。
	cfNav = wailsCFNavigator{}
	err := wails.Run(&options.App{
		Title:     "JCGo",
		Width:     1120,
		Height:    780,
		MinWidth:  900,
		MinHeight: 600,
		AssetServer: &assetserver.Options{
			Assets:  wailsAssets,
			Handler: mux,
		},
		// 关窗口只隐藏到托盘，不退出（和原来“关掉浏览器窗口不退出”一致）
		HideWindowOnClose: true,
		// 每次导航完成都调：浏览器导入进行中时，给当前页重注 watcher 脚本
		// （验证页会多次跳转，每次都要重注；脚本自己有幂等保护）。
		OnDomReady: func(ctx context.Context) {
			cfImportOnDomReady()
		},
		OnStartup: func(ctx context.Context) {
			wailsCtx = ctx
			go startTrayAsync()
		},
		OnShutdown: func(ctx context.Context) {
			// 和托盘退出同一套清理：停核心、恢复系统代理、删崩溃标记
			trayExit()
		},
	})
	if err != nil {
		logger.Fatalf("Wails 窗口启动失败: %v", err)
	}
}

// wailsShowWindow 把窗口显示出来（托盘“打开界面”用；窗口已在前台时就是聚焦）。
// 浏览器导入进行中时，点它等于“回来”：取消本次导入、回到主界面。
func wailsShowWindow() {
	if wailsCtx != nil {
		if cfCancelActiveSession() {
			runtime.WindowReloadApp(wailsCtx)
		}
		runtime.WindowShow(wailsCtx)
		runtime.WindowUnminimise(wailsCtx)
	}
}

// wailsQuit 走 Wails 退出（托盘“退出”用；OnShutdown 里做清理）。
func wailsQuit() {
	if wailsCtx != nil {
		runtime.Quit(wailsCtx)
	}
}
