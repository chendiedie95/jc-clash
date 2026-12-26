//go:build windows

package main

import "github.com/getlantern/systray"

// applyIconVariant：换托盘图标（B2；Windows）。
func applyIconVariant(variant string) {
	shift, ok := iconHueShift[variant]
	if !ok || shift == 0 {
		systray.SetIcon(trayIcon)
		return
	}
	tinted, err := tintIconPNG(trayIcon, shift)
	if err != nil {
		logger.Printf("图标变体换色失败，用默认图标: %v", err)
		systray.SetIcon(trayIcon)
		return
	}
	systray.SetIcon(tinted)
}
