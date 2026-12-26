//go:build !windows

package main

import "syscall"

// connectRawUDP：底层 connect（非 Windows 版：fd 是 int）。
func connectRawUDP(fd uintptr, sa syscall.Sockaddr) error {
	return syscall.Connect(int(fd), sa)
}
