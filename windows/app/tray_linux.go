//go:build !windows

package main

// startTray 在非 Windows 上是空操作（没有系统托盘）。
func startTray() {}
