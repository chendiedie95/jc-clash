//go:build !windows

package main

// applyIconVariant：非 Windows 下没有托盘，空操作（逻辑仍可单测）。
func applyIconVariant(variant string) {}
