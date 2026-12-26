//go:build !windows

package main

import "fmt"

// shortcut_linux.go：非 Windows 下桌面快捷方式不支持（.lnk 是 Windows 专属）。
func createDesktopShortcut() error {
	return fmt.Errorf("桌面快捷方式只在 Windows 上支持")
}

// createQuickShortcuts：Linux 下任务栏跳转列表/快捷方式不支持。
func createQuickShortcuts() error {
	return fmt.Errorf("快捷方式只在 Windows 上支持")
}
