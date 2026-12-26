//go:build windows

package main

import (
	"syscall"
	"unsafe"
)

// rss_windows.go：真 RSS（常驻内存）读数，走 psapi.GetProcessMemoryInfo。
// 不引入外部依赖，只用标准库 syscall 懒加载 psapi.dll。

type processMemoryCountersEx struct {
	CB                         uint32
	PageFaultCount             uint32
	PeakWorkingSetSize         uintptr
	WorkingSetSize             uintptr
	QuotaPeakPagedPoolUsage    uintptr
	QuotaPagedPoolUsage        uintptr
	QuotaPeakNonPagedPoolUsage uintptr
	QuotaNonPagedPoolUsage     uintptr
	PagefileUsage              uintptr
	PeakPagefileUsage          uintptr
	PrivateUsage               uintptr
}

var (
	modPsapi                 = syscall.NewLazyDLL("psapi.dll")
	procGetProcessMemoryInfo = modPsapi.NewProc("GetProcessMemoryInfo")
	modKernel32              = syscall.NewLazyDLL("kernel32.dll")
	procOpenProcess          = modKernel32.NewProc("OpenProcess")
	procCloseHandle          = modKernel32.NewProc("CloseHandle")
	procGetCurrentProcess    = modKernel32.NewProc("GetCurrentProcess")
)

const processQueryLimitedInformation = 0x1000

func rssFromHandle(handle syscall.Handle) int64 {
	var counters processMemoryCountersEx
	counters.CB = uint32(unsafe.Sizeof(counters))
	r, _, _ := procGetProcessMemoryInfo.Call(
		uintptr(handle),
		uintptr(unsafe.Pointer(&counters)),
		uintptr(counters.CB),
	)
	if r == 0 {
		return -1
	}
	return int64(counters.WorkingSetSize >> 20)
}

// processRSSMB：指定 pid 的 RSS（MB）；打不开/读不到返回 -1。
func processRSSMB(pid int) int64 {
	if pid <= 0 {
		return -1
	}
	handle, _, _ := procOpenProcess.Call(
		uintptr(processQueryLimitedInformation),
		0,
		uintptr(pid),
	)
	if handle == 0 {
		return -1
	}
	defer procCloseHandle.Call(handle)
	return rssFromHandle(syscall.Handle(handle))
}

// selfRSSMB：本进程 RSS（MB）。
func selfRSSMB() int64 {
	handle, _, _ := procGetCurrentProcess.Call()
	if handle == 0 {
		return -1
	}
	return rssFromHandle(syscall.Handle(handle))
}
