package main

import (
	"os"
	"path/filepath"
	"testing"
)

func newRecoveryTestApp(t *testing.T) *App {
	t.Helper()
	dir := t.TempDir()
	if err := os.MkdirAll(filepath.Join(dir, "core"), 0755); err != nil {
		t.Fatal(err)
	}
	return &App{dataDir: dir}
}

func TestProxyRecoveryCleanExitDeletesFile(t *testing.T) {
	a := newRecoveryTestApp(t)
	a.state.PrevProxyOn = false
	a.state.PrevProxyServer = ""
	a.state.PrevProxySaved = true
	a.writeProxyRecovery()
	if _, err := os.Stat(a.proxyRecoveryPath()); err != nil {
		t.Fatalf("写恢复文件失败: %v", err)
	}
	a.clearProxyRecovery()
	if _, err := os.Stat(a.proxyRecoveryPath()); !os.IsNotExist(err) {
		t.Fatalf("干净退出后恢复文件应删掉")
	}
	// 没有文件时启动检查应返回 false，不恢复
	if a.checkProxyRecoveryOnStartup(
		func() (bool, string) { return true, "127.0.0.1:7890" },
		func(bool, string, bool) { t.Fatal("没有恢复文件时不应调用 restore") },
	) {
		t.Fatalf("没有恢复文件时不应恢复")
	}
}

func TestProxyRecoveryRestoresJcGoProxy(t *testing.T) {
	a := newRecoveryTestApp(t)
	a.state.PrevProxyOn = false
	a.state.PrevProxyServer = ""
	a.state.PrevProxySaved = true
	a.writeProxyRecovery()
	restored := false
	ok := a.checkProxyRecoveryOnStartup(
		func() (bool, string) { return true, "127.0.0.1:7890" },
		func(on bool, server string, saved bool) {
			restored = true
			if on || server != "" || !saved {
				t.Fatalf("恢复的旧值不对: on=%v server=%q saved=%v", on, server, saved)
			}
		},
	)
	if !ok || !restored {
		t.Fatalf("系统代理还指着 JCGo 时应恢复，ok=%v restored=%v", ok, restored)
	}
	if !a.proxyRecovered || a.proxyRecoveredMsg == "" {
		t.Fatalf("恢复后应置 proxyRecovered 并写提示")
	}
	if _, err := os.Stat(a.proxyRecoveryPath()); !os.IsNotExist(err) {
		t.Fatalf("检查后恢复文件应删掉（只用一次）")
	}
}

func TestProxyRecoveryKeepsUserChangedProxy(t *testing.T) {
	a := newRecoveryTestApp(t)
	a.state.PrevProxyOn = true
	a.state.PrevProxyServer = "proxy.example.com:8080"
	a.state.PrevProxySaved = true
	a.writeProxyRecovery()
	ok := a.checkProxyRecoveryOnStartup(
		func() (bool, string) { return true, "proxy.example.com:8080" },
		func(bool, string, bool) { t.Fatal("用户已改过系统代理时不应恢复") },
	)
	if ok {
		t.Fatalf("系统代理已不是 JCGo 的时不应恢复")
	}
	if a.proxyRecovered {
		t.Fatalf("不应置 proxyRecovered")
	}
}

func TestProxyRecoveryProxyAlreadyOff(t *testing.T) {
	a := newRecoveryTestApp(t)
	a.state.PrevProxyOn = false
	a.state.PrevProxySaved = true
	a.writeProxyRecovery()
	ok := a.checkProxyRecoveryOnStartup(
		func() (bool, string) { return false, "" },
		func(bool, string, bool) { t.Fatal("系统代理已关时不应恢复") },
	)
	if ok {
		t.Fatalf("系统代理已关时不应恢复")
	}
}

func TestIsJcGoProxyServer(t *testing.T) {
	if !isJcGoProxyServer("127.0.0.1:7890") {
		t.Fatalf("127.0.0.1:7890 应认作 JCGo 的代理")
	}
	if !isJcGoProxyServer("127.0.0.1:7891") {
		t.Fatalf("端口漂移后的 127.0.0.1:7891 也应认作 JCGo 的代理")
	}
	if isJcGoProxyServer("proxy.example.com:8080") {
		t.Fatalf("别人的代理不应认作 JCGo 的")
	}
	if isJcGoProxyServer("") {
		t.Fatalf("空地址不应认作 JCGo 的")
	}
}
