//go:build windows

package main

import (
	"os"

	"golang.org/x/sys/windows/registry"
)

// 开机自启走 Windows 注册表启动项（HKCU\...\Run），只影响当前用户，不用管理员权限。
const autostartRegKey = `Software\Microsoft\Windows\CurrentVersion\Run`
const autostartRegName = "JCClash"

func autostartSupported() bool { return true }

func autostartEnabled() (bool, error) {
	k, err := registry.OpenKey(registry.CURRENT_USER, autostartRegKey, registry.QUERY_VALUE)
	if err != nil {
		return false, nil // 读不到就当没开
	}
	defer k.Close()
	_, _, err = k.GetStringValue(autostartRegName)
	if err != nil {
		return false, nil
	}
	return true, nil
}

func setAutostart(on bool) error {
	k, err := registry.OpenKey(registry.CURRENT_USER, autostartRegKey, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer k.Close()
	if !on {
		_ = k.DeleteValue(autostartRegName) // 本来就没有也不报错
		return nil
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	return k.SetStringValue(autostartRegName, `"`+exe+`"`)
}

// syncAutostartState 启动时把注册表里的实际状态同步进内存（用户在外面删了启动项，界面也不至于显示错）
func syncAutostartState() {
	on, err := autostartEnabled()
	if err != nil {
		return
	}
	app.mu.Lock()
	app.state.Autostart = on
	app.mu.Unlock()
}
