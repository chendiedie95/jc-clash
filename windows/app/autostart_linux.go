//go:build !windows

package main

import "fmt"

// 开机自启只在 Windows 上支持（注册表启动项）；Linux 构建只给一个明确提示。
func autostartSupported() bool { return false }

func autostartEnabled() (bool, error) {
	return false, fmt.Errorf("开机自启只在 Windows 上支持")
}

func setAutostart(on bool) error {
	return fmt.Errorf("开机自启只在 Windows 上支持")
}

func syncAutostartState() {}
