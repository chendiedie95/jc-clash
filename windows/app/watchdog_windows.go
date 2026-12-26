//go:build windows

package main

import (
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"time"

	"golang.org/x/sys/windows"
)

// watchdog_windows.go：异常退出自启看门狗（v2.3.4，O5 保活）。
//
// 主进程启动时起一个分离的子进程（自己加 --watchdog <父pid>）：
// 子进程每 2 秒看父进程还在不在；父进程没了且 running.flag 还在
// （= 异常退出，干净退出时会删 flag），就把 exe 再拉起来；
// 1 小时内最多重拉 3 次，免得崩溃循环刷屏。干净退出时 flag 已删，
// 看门狗直接退出。重拉次数记在 watchdog.json 里。

// startWatchdogChild：起看门狗子进程（detached，不继承控制台）。
func startWatchdogChild() {
	exe, err := os.Executable()
	if err != nil {
		return
	}
	cmd := exec.Command(exe, "--watchdog", strconv.Itoa(os.Getpid()))
	cmd.SysProcAttr = &windows.SysProcAttr{
		CreationFlags: windows.DETACHED_PROCESS | windows.CREATE_NEW_PROCESS_GROUP,
	}
	_ = cmd.Start()
	// 子进程自己跑，不用等它
}

// runWatchdogMode：--watchdog 模式入口（main.go 里在建 App 之前调）。
// 返回 true 表示本次就是看门狗模式（主流程不用继续）。
func runWatchdogMode(args []string) bool {
	if len(args) < 3 || args[1] != "--watchdog" {
		return false
	}
	parentPID, err := strconv.Atoi(args[2])
	if err != nil || parentPID <= 0 {
		return false
	}
	watchdogWaitAndRelaunch(parentPID)
	return true
}

func watchdogWaitAndRelaunch(parentPID int) {
	// 等父进程消失
	for {
		h, err := windows.OpenProcess(windows.PROCESS_QUERY_INFORMATION, false, uint32(parentPID))
		if err != nil {
			break // 打不开 = 进程已经没了
		}
		var code uint32
		_ = windows.GetExitCodeProcess(h, &code)
		_ = windows.CloseHandle(h)
		if code != 259 { // STILL_ACTIVE = 259
			break
		}
		time.Sleep(2 * time.Second)
	}
	// 父进程没了：running.flag 还在才是异常退出
	dir := dataDir()
	flag := filepath.Join(dir, "running.flag")
	if _, err := os.Stat(flag); err != nil {
		return // 干净退出，不重拉
	}
	if !watchdogAllowRestart(dir) {
		return
	}
	exe, err := os.Executable()
	if err != nil {
		return
	}
	cmd := exec.Command(exe)
	cmd.SysProcAttr = &windows.SysProcAttr{
		CreationFlags: windows.DETACHED_PROCESS | windows.CREATE_NEW_PROCESS_GROUP,
	}
	_ = cmd.Start()
}

type watchdogRecord struct {
	Count int   `json:"count"`
	Since int64 `json:"since"`
}

// watchdogAllowRestart：1 小时内重拉次数 <3 才允许（文件读写在这里，
// 上限判断是 watchdogRestartAllowed，可测试）。
func watchdogAllowRestart(dir string) bool {
	path := filepath.Join(dir, "watchdog.json")
	var rec watchdogRecord
	now := time.Now().Unix()
	if b, err := os.ReadFile(path); err == nil {
		_ = json.Unmarshal(b, &rec)
	}
	if now-rec.Since > 3600 {
		rec = watchdogRecord{Count: 0, Since: now}
	}
	if !watchdogRestartAllowed(rec.Count, 3) {
		return false
	}
	rec.Count++
	b, _ := json.Marshal(rec)
	_ = os.WriteFile(path, b, 0600)
	return true
}
