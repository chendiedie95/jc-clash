//go:build !windows

package main

import (
	"fmt"
	"runtime"
)

// jumplist_other.go：非 Windows 下任务栏跳转列表不支持（COM 是 Windows 专属）。
// 沙箱是 Linux，applyJumpList 在这里只返回明确的错误，不假装做了。

func jumpListAvailable() bool { return false }

func applyJumpList() error {
	return fmt.Errorf("任务栏跳转列表仅支持 Windows（当前是 %s），需在 Windows 真机上设置", runtime.GOOS)
}
