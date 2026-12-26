//go:build windows

package main

import (
	"fmt"
	"sync"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Windows 系统通知：托盘气球提示（Shell_NotifyIcon，经典 Win32 方式，
// 不依赖 PowerShell、不依赖开始菜单快捷方式，未打包的便携 exe 也能弹）。
// 用一个临时的消息窗口 + 系统信息图标挂气球，留 12 秒再摘掉，保证气球能完整显示。
// 弹不出来只记日志，不影响主流程。
//
// 注意：这条通知是“有人用节点”提醒——按用户要求，不写进任何对外更新日志/发布说明。

var notifyMu sync.Mutex

var (
	shell32DLL = windows.NewLazySystemDLL("shell32.dll")
	user32DLL  = windows.NewLazySystemDLL("user32.dll")

	procShellNotifyIcon = shell32DLL.NewProc("Shell_NotifyIconW")
	procRegisterClassEx = user32DLL.NewProc("RegisterClassExW")
	procCreateWindowEx  = user32DLL.NewProc("CreateWindowExW")
	procDestroyWindow   = user32DLL.NewProc("DestroyWindow")
	procUnregisterClass = user32DLL.NewProc("UnregisterClassW")
	procDefWindowProc   = user32DLL.NewProc("DefWindowProcW")
	procLoadIcon        = user32DLL.NewProc("LoadIconW")
	procGetModuleHandle = windows.NewLazySystemDLL("kernel32.dll").NewProc("GetModuleHandleW")
)

const (
	nimAdd    = 0x0
	nimModify = 0x1
	nimDelete = 0x2

	nifMessage = 0x1
	nifIcon    = 0x2
	nifTip     = 0x4
	nifInfo    = 0x10

	niifInfo = 0x1

	hwndMessage = ^uintptr(2) // HWND_MESSAGE = (HWND)-3
)

func putU32(b []byte, off int, v uint32) {
	b[off] = byte(v)
	b[off+1] = byte(v >> 8)
	b[off+2] = byte(v >> 16)
	b[off+3] = byte(v >> 24)
}

func putU64(b []byte, off int, v uint64) {
	for i := 0; i < 8; i++ {
		b[off+i] = byte(v >> (8 * i))
	}
}

// buildNotifyData 拼 NOTIFYICONDATAW（64 位下 976 字节），只填气球用到的字段。
func buildNotifyData(hwnd uintptr, uid uint32, title, body string) []byte {
	const size = 976
	b := make([]byte, size)
	putUTF16 := func(off, maxChars int, s string) {
		u16, _ := windows.UTF16FromString(s)
		n := len(u16) - 1 // 去掉结尾的 0
		if n > maxChars-1 {
			n = maxChars - 1
		}
		for i := 0; i < n; i++ {
			b[off+i*2] = byte(u16[i])
			b[off+i*2+1] = byte(u16[i] >> 8)
		}
	}
	putU32(b, 0, size)                                 // cbSize
	putU64(b, 8, uint64(hwnd))                         // hWnd
	putU32(b, 16, uid)                                 // uID
	putU32(b, 20, nifIcon|nifTip|nifInfo)              // uFlags
	putU32(b, 24, 0x401)                               // uCallbackMessage（任意私有消息号）
	icon, _, _ := procLoadIcon.Call(0, uintptr(32516)) // IDI_INFORMATION
	putU64(b, 32, uint64(icon))                        // hIcon
	putUTF16(40, 128, "JCGo")                          // szTip
	putUTF16(304, 256, body)                           // szInfo
	putU32(b, 816, 0)                                  // uTimeout（气球默认时长）
	putUTF16(820, 64, title)                           // szInfoTitle
	putU32(b, 948, niifInfo)                           // dwInfoFlags
	return b
}

func notifyFriendEvent(title, body string) {
	notifyUser(title, body)
}

// notifyUser：通用系统通知（断线切备、订阅提醒等都走这里；
// Windows 上是托盘气球，Linux 上只记日志，见 notify_other.go）。
func notifyUser(title, body string) {
	// 通知自己跑一个 goroutine：气球要留 12 秒，不能卡住轮询循环。
	go func() {
		notifyMu.Lock()
		defer notifyMu.Unlock()
		if err := showBalloon("JCGo · "+title, body); err != nil {
			logger.Printf("通知弹出失败: %v", err)
		}
	}()
}

// showBalloon 挂气球并留 12 秒再摘掉；窗口与图标在这 12 秒内必须一直活着，
// 所以清理（删图标、毁窗口、注销类）都在 sleep 之后做，不能用 defer 提前做。
func showBalloon(title, body string) error {
	className, _ := windows.UTF16PtrFromString("JCClashNotify")
	hInstance, _, _ := procGetModuleHandle.Call(0)
	// WNDCLASSEXW（64 位下 80 字节）：cbSize(0)、lpfnWndProc(8)、hInstance(24)、lpszClassName(64)
	wc := make([]byte, 80)
	putU32(wc, 0, 80)
	putU64(wc, 8, uint64(procDefWindowProc.Addr()))
	putU64(wc, 24, uint64(hInstance))
	putU64(wc, 64, uint64(uintptr(unsafe.Pointer(className))))
	r, _, _ := procRegisterClassEx.Call(uintptr(unsafe.Pointer(&wc[0])))
	if r == 0 {
		return fmt.Errorf("注册通知窗口类失败")
	}
	windowName, _ := windows.UTF16PtrFromString("JCGo Notify")
	hwnd, _, _ := procCreateWindowEx.Call(
		0,
		uintptr(unsafe.Pointer(className)),
		uintptr(unsafe.Pointer(windowName)),
		0, 0, 0, 0, 0,
		hwndMessage, 0,
		hInstance, 0,
	)
	if hwnd == 0 {
		procUnregisterClass.Call(uintptr(unsafe.Pointer(className)), hInstance)
		return fmt.Errorf("创建通知窗口失败")
	}
	data := buildNotifyData(hwnd, 1, title, body)
	dataPtr := uintptr(unsafe.Pointer(&data[0]))
	// 先 NIM_ADD 挂图标（已带 NIF_INFO，气球随即弹出），再 NIM_MODIFY 补一次
	r, _, _ = procShellNotifyIcon.Call(nimAdd, dataPtr)
	if r == 0 {
		procDestroyWindow.Call(hwnd)
		procUnregisterClass.Call(uintptr(unsafe.Pointer(className)), hInstance)
		return fmt.Errorf("挂托盘图标失败")
	}
	r, _, _ = procShellNotifyIcon.Call(nimModify, dataPtr)
	if r == 0 {
		procShellNotifyIcon.Call(nimDelete, dataPtr)
		procDestroyWindow.Call(hwnd)
		procUnregisterClass.Call(uintptr(unsafe.Pointer(className)), hInstance)
		return fmt.Errorf("弹出气球失败")
	}
	// 气球自己会在几秒后消失；图标多留 12 秒再摘，保证气球能完整显示
	time.Sleep(12 * time.Second)
	procShellNotifyIcon.Call(nimDelete, dataPtr)
	procDestroyWindow.Call(hwnd)
	procUnregisterClass.Call(uintptr(unsafe.Pointer(className)), hInstance)
	return nil
}
