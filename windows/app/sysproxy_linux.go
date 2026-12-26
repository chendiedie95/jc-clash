//go:build linux

package main

// Linux 测试版：不碰系统代理，只验证核心与界面流程。
func readSystemProxy() (bool, string)                               { return false, "" }
func setSystemProxy(addr string) error                              { return nil }
func restoreSystemProxy(prevOn bool, prevServer string, saved bool) {}

// Linux 测试版：管理员检查只在 Windows 上有意义，这里恒为 true
func isAdmin() bool { return true }
