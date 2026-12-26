//go:build linux

package main

import (
	"errors"
	"time"
)

// Linux 测试版：不需要提权（TUN 也不需要 Windows 管理员），桩实现只为通过编译
func relaunchElevated(extraArgs ...string) error {
	return errors.New("自动提权只在 Windows 上支持")
}

func waitForParentExit(pid int, timeout time.Duration) bool { return true }
