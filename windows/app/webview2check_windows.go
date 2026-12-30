//go:build windows

package main

// WebView2 启动前检查（2.7.1）：Wails 窗口依赖 WebView2 运行时，
// 没装时 wails.Run 只在日志里记一句就静默退出（windowsgui 没有控制台，
// 用户什么都看不到）。启动前先查注册表，缺了就弹一个看得见的提示框，
// 问要不要现在去微软官网下安装包——把“打不开、没反应”变成一句话能解决的事。
//
// 检测办法与 go-webview2 loader（wails 用的那套）一致：
// HKLM/HKCU\Software\Microsoft\EdgeUpdate\ClientState\{渠道 UUID}
// 的 EBWebView 值 + 对应目录下 EBWebView\<arch>\EmbeddedBrowserWebView.dll
// 存在。4 个渠道（正式/beta/dev/canary）任一命中即算有。

import (
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

// webView2DownloadURL 微软 WebView2 Evergreen 运行时独立安装包（官方短链）。
const webView2DownloadURL = "https://go.microsoft.com/fwlink/p/?LinkId=2124703"

var webView2ChannelUUIDs = []string{
	"{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}", // 正式版
	"{2CD8A007-E189-409D-A2C8-9AF4EF3C72AA}", // beta
	"{0D50BFEC-CD6A-4F9A-964C-C7416E3ACB10}", // dev
	"{65C35B14-6C1D-4122-AC46-7148CC9D6497}", // canary
}

// webView2Available 按 loader 的办法查 WebView2 运行时在不在。
func webView2Available() bool {
	for _, uuid := range webView2ChannelUUIDs {
		subKey := `Software\Microsoft\EdgeUpdate\ClientState\` + uuid
		for _, root := range []registry.Key{registry.LOCAL_MACHINE, registry.CURRENT_USER} {
			k, err := registry.OpenKey(root, subKey, registry.QUERY_VALUE|registry.WOW64_32KEY)
			if err != nil {
				continue
			}
			folder, _, err := k.GetStringValue("EBWebView")
			k.Close()
			if err != nil || folder == "" {
				continue
			}
			arch := "x64"
			switch os.Getenv("PROCESSOR_ARCHITECTURE") {
			case "ARM64":
				arch = "arm64"
			case "x86":
				arch = "x86"
			}
			dll := filepath.Join(folder, "EBWebView", arch, "EmbeddedBrowserWebView.dll")
			if _, err := os.Stat(dll); err == nil {
				return true
			}
		}
	}
	return false
}

// MessageBox 返回值（x/sys/windows 里没有这组常量，按 Win32 API 取值）。
const (
	msgBoxIDYES = 6
	msgBoxIDNO  = 7
)

// messageBoxYesNo 弹一个系统消息框（Yes/No），返回 true 表示点了“是”。
func messageBoxYesNo(title, text string) bool {
	titlePtr, _ := syscall.UTF16PtrFromString(title)
	textPtr, _ := syscall.UTF16PtrFromString(text)
	ret, _, _ := syscall.NewLazyDLL("user32.dll").NewProc("MessageBoxW").Call(
		0,
		uintptr(unsafe.Pointer(textPtr)),
		uintptr(unsafe.Pointer(titlePtr)),
		uintptr(windows.MB_YESNO|windows.MB_ICONWARNING),
	)
	return ret == msgBoxIDYES
}

// ensureWebView2OrExit 启动前检查 WebView2，缺了就弹提示并退出。
// 有就不动（零行为变化）。runDesktop 开头调。
func ensureWebView2OrExit() {
	if webView2Available() {
		return
	}
	const title = "JCGo 需要 WebView2 运行时"
	const text = "JCGo 的界面需要微软 WebView2 运行时才能打开，\n" +
		"这台电脑上没有找到它。\n\n" +
		"点“是”打开微软官网下载安装（免费，约 2 分钟），\n" +
		"装好后再双击 JCGo 就能打开了。\n" +
		"点“否”直接退出。\n\n" +
		"下载地址：\n" + webView2DownloadURL
	if messageBoxYesNo(title, text) {
		_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", webView2DownloadURL).Start()
	}
	logger.Printf("启动中止：未找到 WebView2 运行时，已提示用户下载")
	os.Exit(1)
}
