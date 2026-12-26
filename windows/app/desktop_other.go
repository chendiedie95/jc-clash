//go:build !windows

package main

import "net/http"

// runDesktop 在非 Windows 下保持老行为：没有托盘，直接等着
// （main 里原来就是 select{}）。
func runDesktop(mux *http.ServeMux) {
	select {}
}

// wailsMode 在非 Windows 下永远是 false：界面继续走浏览器打开。
const wailsMode = false
