//go:build windows

package main

import (
	"errors"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	"golang.org/x/sys/windows"
)

// errorCancelled 是 Win32 的 ERROR_CANCELLED（1223）：用户在 UAC 授权窗口点了“否”
const errorCancelled = 1223

// relaunchElevated 用 runas 方式以管理员身份重新启动自身。
// UAC 一定会弹出来由用户点“是”确认——绝不绕过 UAC，也不静默提权。
// 用户点了“否”会返回错误，调用方据此撤回操作并提示手动右键提权。
func relaunchElevated(extraArgs ...string) error {
	exe, err := os.Executable()
	if err != nil {
		return fmt.Errorf("取自身路径失败: %w", err)
	}
	args := make([]string, 0, len(extraArgs))
	for _, a := range extraArgs {
		args = append(args, quoteCmdArg(a))
	}
	verb, _ := windows.UTF16PtrFromString("runas")
	file, _ := windows.UTF16PtrFromString(exe)
	params, _ := windows.UTF16PtrFromString(strings.Join(args, " "))
	// ShellExecute 返回值 <=32 即失败，x/sys 的封装在失败时返回 syscall.Errno
	if err := windows.ShellExecute(0, verb, file, params, nil, windows.SW_SHOWNORMAL); err != nil {
		var errno windows.Errno
		if errors.As(err, &errno) && int(errno) == errorCancelled {
			return errors.New("已取消管理员授权")
		}
		return fmt.Errorf("请求管理员权限失败: %w", err)
	}
	return nil
}

// quoteCmdArg 把单个参数包成命令行里安全的一段
// （Go 子进程按 CommandLineToArgvW 规则解析，strconv.Quote 的转义与之兼容）
func quoteCmdArg(s string) string {
	if s == "" {
		return `""`
	}
	if !strings.ContainsAny(s, " \t\"") {
		return s
	}
	return strconv.Quote(s)
}

// waitForParentExit 等旧进程退出（最多等 timeout），让它先释放 18080/7890/9090 端口；
// 进程已不存在、打不开都按“已退出”处理。返回是否确认已退出。
func waitForParentExit(pid int, timeout time.Duration) bool {
	if pid <= 0 {
		return true
	}
	h, err := windows.OpenProcess(windows.SYNCHRONIZE, false, uint32(pid))
	if err != nil {
		return true // 打不开一般就是已经退出了
	}
	defer windows.CloseHandle(h)
	ev, err := windows.WaitForSingleObject(h, uint32(timeout/time.Millisecond))
	return err == nil && ev == windows.WAIT_OBJECT_0
}
