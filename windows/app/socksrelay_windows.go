//go:build windows

package main

import "syscall"

// connectRawUDP：底层 connect（Windows 版：fd 是 Handle）。
func connectRawUDP(fd uintptr, sa syscall.Sockaddr) error {
	return syscall.Connect(syscall.Handle(fd), sa)
}
