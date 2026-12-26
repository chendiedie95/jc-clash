//go:build windows

package main

import "syscall"

// v237_syslang_windows.go：Windows 上读用户界面语言。
// GetUserDefaultUILanguage 返回 LANGID，低 10 位是主语言 ID：
// 0x09 英文、0x04 中文、0x11 日文、0x0a 西班牙文，
// 其他一律回落中文（见 v237.go 的映射说明）。
var (
	modKernel32Lang    = syscall.NewLazyDLL("kernel32.dll")
	procGetUserDefUIL  = modKernel32Lang.NewProc("GetUserDefaultUILanguage")
)

func detectSystemLanguage() string {
	r, _, _ := procGetUserDefUIL.Call()
	return mapSystemLanguage(uint16(r), "")
}
