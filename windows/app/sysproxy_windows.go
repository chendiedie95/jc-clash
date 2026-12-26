//go:build windows

package main

import (
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

const internetSettingsKey = `Software\Microsoft\Windows\CurrentVersion\Internet Settings`

var (
	wininet            = windows.NewLazySystemDLL("wininet.dll")
	procInternetSetOpt = wininet.NewProc("InternetSetOptionW")
)

func applyProxySettings() {
	// INTERNET_OPTION_SETTINGS_CHANGED = 39, INTERNET_OPTION_REFRESH = 37
	_, _, _ = procInternetSetOpt.Call(0, 39, 0, 0)
	_, _, _ = procInternetSetOpt.Call(0, 37, 0, 0)
}

func readSystemProxy() (bool, string) {
	k, err := registry.OpenKey(registry.CURRENT_USER, internetSettingsKey, registry.QUERY_VALUE)
	if err != nil {
		return false, ""
	}
	defer k.Close()
	enabled, _, err := k.GetIntegerValue("ProxyEnable")
	if err != nil {
		return false, ""
	}
	server, _, _ := k.GetStringValue("ProxyServer")
	return enabled == 1, server
}

func setSystemProxy(addr string) error {
	k, err := registry.OpenKey(registry.CURRENT_USER, internetSettingsKey, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer k.Close()
	if err := k.SetDWordValue("ProxyEnable", 1); err != nil {
		return err
	}
	if err := k.SetStringValue("ProxyServer", addr); err != nil {
		return err
	}
	_ = k.SetStringValue("ProxyOverride", "<local>")
	applyProxySettings()
	return nil
}

func restoreSystemProxy(prevOn bool, prevServer string, saved bool) {
	if !saved {
		return
	}
	k, err := registry.OpenKey(registry.CURRENT_USER, internetSettingsKey, registry.SET_VALUE)
	if err != nil {
		return
	}
	defer k.Close()
	if prevOn {
		_ = k.SetDWordValue("ProxyEnable", 1)
		_ = k.SetStringValue("ProxyServer", prevServer)
	} else {
		_ = k.SetDWordValue("ProxyEnable", 0)
	}
	applyProxySettings()
}

// isAdmin 检查当前进程是否有管理员权限（TUN 模式需要）
func isAdmin() bool {
	var token windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_QUERY, &token); err != nil {
		return false
	}
	defer token.Close()
	var elevation uint32
	var retLen uint32
	err := windows.GetTokenInformation(token, windows.TokenElevation,
		(*byte)(unsafe.Pointer(&elevation)), uint32(unsafe.Sizeof(elevation)), &retLen)
	return err == nil && elevation != 0
}
