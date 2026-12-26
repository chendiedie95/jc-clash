//go:build linux

package main

import (
	"fmt"
	"os"
	"strconv"
	"strings"
)

// rss_linux.go：真 RSS（常驻内存）读数。runtime MemStats.Sys 低估
// （不含可执行镜像映射进来的匿名内存），perf 接口要报 RSS 才诚实。

// processRSSMB：读 /proc/<pid>/status 的 VmRSS，单位 MB；读不到返回 -1。
func processRSSMB(pid int) int64 {
	data, err := os.ReadFile(fmt.Sprintf("/proc/%d/status", pid))
	if err != nil {
		return -1
	}
	for _, line := range strings.Split(string(data), "\n") {
		if strings.HasPrefix(line, "VmRSS:") {
			f := strings.Fields(line)
			if len(f) >= 2 {
				if kb, err := strconv.ParseInt(f[1], 10, 64); err == nil {
					return kb / 1024
				}
			}
		}
	}
	return -1
}

// selfRSSMB：本进程 RSS（MB）。
func selfRSSMB() int64 {
	return processRSSMB(os.Getpid())
}
