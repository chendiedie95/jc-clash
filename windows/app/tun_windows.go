//go:build windows

package main

import (
	_ "embed"
	"os"
	"path/filepath"
)

//go:embed wintun/wintun.dll
var wintunDLL []byte

// extractWintun 把 wintun 驱动放到核心目录，mihomo 启动时会在自己所在目录加载它
func extractWintun() error {
	target := filepath.Join(app.coreWorkDir(), "wintun.dll")
	if fi, err := os.Stat(target); err == nil && fi.Size() == int64(len(wintunDLL)) {
		return nil
	}
	return os.WriteFile(target, wintunDLL, 0755)
}
