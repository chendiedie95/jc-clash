package main

import (
	"os"
	"strconv"
	"strings"
)

// parseElevateArgs 解析提权重启用的自带参数（只认这两个，其余参数一律忽略）：
// --elevated-tun：本次启动是由旧进程提权重启的，起来后不要再开浏览器新标签
// --parent-pid=N：等旧进程（pid N）退出后再绑端口，避免抢占 18080/7890/9090
func parseElevateArgs() (elevatedTun bool, parentPID int) {
	for _, a := range os.Args[1:] {
		if a == "--elevated-tun" {
			elevatedTun = true
		} else if strings.HasPrefix(a, "--parent-pid=") {
			if n, err := strconv.Atoi(strings.TrimPrefix(a, "--parent-pid=")); err == nil && n > 0 {
				parentPID = n
			}
		}
	}
	return elevatedTun, parentPID
}
