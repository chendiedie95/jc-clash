//go:build !windows

package main

// watchdog_other.go：非 Windows 下看门狗是空操作（托盘常驻与异常退出自启
// 是 Windows 专属实现；Linux 测试版不拉子进程）。
func startWatchdogChild() {}

// runWatchdogMode：非 Windows 下没有 --watchdog 模式。
func runWatchdogMode(args []string) bool { return false }
