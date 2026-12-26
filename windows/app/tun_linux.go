//go:build linux

package main

// Linux 测试版不需要 wintun 驱动
func extractWintun() error { return nil }
