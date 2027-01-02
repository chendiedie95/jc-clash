// proxyrecovery.go：v2.7.5 系统代理崩溃恢复（Windows；对标 Verge 的
// system-proxy-recovery.json + 恢复进程）。
//
// 机理：
//   - 开代理设系统代理时，把“改之前的系统代理旧值”写进
//     sysproxy-recovery.json（clean_exit=false）；
//   - 干净退出（powerOff 走过）时删掉这个文件；
//   - 启动时文件还在 = 上次非正常退出（崩溃/被杀）：
//     若当前系统代理还指着 JCGo（127.0.0.1:*），就恢复成文件里的旧值，
//     并记一笔 proxyRecovered，界面提示用户；
//     若系统代理已经不是 JCGo 的（用户自己改过了），只删文件，不动它。
//
// 安卓不用（VpnService 崩了系统自动清理）。
// 文件里只存代理开关与服务器地址，不含任何凭证。
package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
)

// proxyRecovery：系统代理恢复文件的内容。
type proxyRecovery struct {
	PrevOn     bool   `json:"prev_on"`
	PrevServer string `json:"prev_server"`
	Saved      bool   `json:"saved"`
	PID        int    `json:"pid"`
}

func (a *App) proxyRecoveryPath() string {
	return filepath.Join(a.dataDir, "sysproxy-recovery.json")
}

// writeProxyRecovery：设系统代理后记一笔（改之前的旧值 + 当前 pid）。
// PrevProxy* 来自 a.state（powerOn 里刚记下的“改之前”的值）。
func (a *App) writeProxyRecovery() {
	rec := proxyRecovery{
		PrevOn:     a.state.PrevProxyOn,
		PrevServer: a.state.PrevProxyServer,
		Saved:      a.state.PrevProxySaved,
		PID:        os.Getpid(),
	}
	data, err := json.Marshal(rec)
	if err != nil {
		return
	}
	_ = os.WriteFile(a.proxyRecoveryPath(), data, 0600)
}

// clearProxyRecovery：干净退出（powerOff）时删掉恢复文件。
func (a *App) clearProxyRecovery() {
	_ = os.Remove(a.proxyRecoveryPath())
}

// readProxyRecovery：读恢复文件；没有文件返回 nil。
func (a *App) readProxyRecovery() *proxyRecovery {
	data, err := os.ReadFile(a.proxyRecoveryPath())
	if err != nil {
		return nil
	}
	var rec proxyRecovery
	if err := json.Unmarshal(data, &rec); err != nil {
		return nil
	}
	return &rec
}

// isJcGoProxyServer：系统代理服务器是不是 JCGo 设的（本机混合端口）。
func isJcGoProxyServer(server string) bool {
	return strings.HasPrefix(server, "127.0.0.1:")
}

// checkProxyRecoveryOnStartup：启动时检查上次是否非正常退出。
// current 读当前系统代理（生产传 readSystemProxy），restore 恢复旧值
// （生产传 restoreSystemProxy）。返回是否恢复过。
// 恢复文件无论如何都会删掉（只用一次，不攒着）。
func (a *App) checkProxyRecoveryOnStartup(
	current func() (bool, string),
	restore func(bool, string, bool),
) bool {
	rec := a.readProxyRecovery()
	if rec == nil {
		return false
	}
	defer a.clearProxyRecovery()
	on, server := current()
	if !on || !isJcGoProxyServer(server) {
		// 系统代理已经不是 JCGo 的了（用户自己改过或已恢复），不动它
		return false
	}
	restore(rec.PrevOn, rec.PrevServer, rec.Saved)
	a.proxyRecovered = true
	if rec.Saved {
		if rec.PrevOn {
			a.proxyRecoveredMsg = "检测到上次异常退出，系统代理还指着 JCGo，已恢复成退出前的设置（" + rec.PrevServer + "）"
		} else {
			a.proxyRecoveredMsg = "检测到上次异常退出，系统代理还指着 JCGo，已恢复成退出前的设置（已关闭）"
		}
	} else {
		a.proxyRecoveredMsg = "检测到上次异常退出，系统代理还指着 JCGo，已恢复成退出前的设置"
	}
	if logger != nil {
		logger.Println(a.proxyRecoveredMsg)
	}
	return true
}
