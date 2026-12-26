//go:build !windows

package main

// 非 Windows 平台没有托盘气球：只记日志（Linux 测试构建用）。
func notifyFriendEvent(title, body string) {
	notifyUser(title, body)
}

// notifyUser：通用系统通知（断线切备、订阅提醒等都走这里；
// Windows 上是托盘气球，Linux 上只记日志）。
func notifyUser(title, body string) {
	if logger != nil {
		logger.Printf("通知：%s - %s", title, body)
	}
}
