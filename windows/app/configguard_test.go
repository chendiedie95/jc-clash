package main

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func newGuardTestApp(t *testing.T) *App {
	t.Helper()
	dir := t.TempDir()
	if err := os.MkdirAll(filepath.Join(dir, "core"), 0755); err != nil {
		t.Fatal(err)
	}
	return &App{dataDir: dir}
}

func writeGuardConfig(t *testing.T, a *App, content string) {
	t.Helper()
	if err := os.WriteFile(a.configPath(), []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
}

func readGuardConfig(t *testing.T, a *App) string {
	t.Helper()
	b, err := os.ReadFile(a.configPath())
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func TestConfigBackupRestore(t *testing.T) {
	a := newGuardTestApp(t)
	writeGuardConfig(t, a, "old-config: true\n")
	if err := a.backupCoreConfig(); err != nil {
		t.Fatalf("备份失败: %v", err)
	}
	writeGuardConfig(t, a, "new-config: true\n")
	if err := a.restoreCoreConfigBackup(); err != nil {
		t.Fatalf("恢复失败: %v", err)
	}
	if got := readGuardConfig(t, a); got != "old-config: true\n" {
		t.Fatalf("恢复后内容不对: %q", got)
	}
	if _, err := os.Stat(a.configBackupPath()); !os.IsNotExist(err) {
		t.Fatalf("恢复后备份文件应删掉")
	}
}

func TestConfigBackupNoFile(t *testing.T) {
	a := newGuardTestApp(t)
	if err := a.backupCoreConfig(); err != nil {
		t.Fatalf("没有配置文件时备份应返回 nil: %v", err)
	}
	if err := a.restoreCoreConfigBackup(); err != nil {
		t.Fatalf("没有备份时恢复应返回 nil: %v", err)
	}
}

func TestApplyConfigGuardedNotRunning(t *testing.T) {
	a := newGuardTestApp(t)
	writeGuardConfig(t, a, "old: 1\n")
	a.guardValidateFn = func() error { return nil }
	err := a.applyConfigGuarded(func() error {
		return os.WriteFile(a.configPath(), []byte("new: 1\n"), 0600)
	})
	if err != nil {
		t.Fatalf("未运行时应用应成功: %v", err)
	}
	if got := readGuardConfig(t, a); got != "new: 1\n" {
		t.Fatalf("应用后内容不对: %q", got)
	}
	if _, err := os.Stat(a.configBackupPath()); !os.IsNotExist(err) {
		t.Fatalf("成功后备份应删掉")
	}
}

func TestApplyConfigGuardedWriteFails(t *testing.T) {
	a := newGuardTestApp(t)
	writeGuardConfig(t, a, "old: 1\n")
	a.guardValidateFn = func() error { return nil }
	err := a.applyConfigGuarded(func() error {
		return errors.New("写配置失败")
	})
	if err == nil {
		t.Fatalf("写配置失败时应返回错误")
	}
	if got := readGuardConfig(t, a); got != "old: 1\n" {
		t.Fatalf("写失败后应恢复旧配置，实际: %q", got)
	}
}

func TestApplyConfigGuardedValidateFails(t *testing.T) {
	a := newGuardTestApp(t)
	writeGuardConfig(t, a, "old: 1\n")
	a.guardValidateFn = func() error { return errors.New("mihomo -t: 规则错") }
	err := a.applyConfigGuarded(func() error {
		return os.WriteFile(a.configPath(), []byte("bad: [\n"), 0600)
	})
	if err == nil {
		t.Fatalf("校验失败时应返回错误")
	}
	if got := readGuardConfig(t, a); got != "old: 1\n" {
		t.Fatalf("校验失败后应恢复旧配置，实际: %q", got)
	}
}

func TestApplyConfigGuardedRestartFailsRollsBack(t *testing.T) {
	a := newGuardTestApp(t)
	writeGuardConfig(t, a, "old: 1\n")
	a.running = true
	a.guardValidateFn = func() error { return nil }
	a.guardHealthFn = func() bool { return true }
	restarts := 0
	a.guardRestartFn = func() error {
		restarts++
		return errors.New("核心起不来")
	}
	err := a.applyConfigGuarded(func() error {
		return os.WriteFile(a.configPath(), []byte("new: 1\n"), 0600)
	})
	if err == nil {
		t.Fatalf("重启失败时应返回错误")
	}
	if got := readGuardConfig(t, a); got != "old: 1\n" {
		t.Fatalf("重启失败后应恢复旧配置，实际: %q", got)
	}
	if restarts != 2 {
		t.Fatalf("恢复后应再重启一次（共 2 次），实际 %d 次", restarts)
	}
}

func TestApplyConfigGuardedUnhealthyRollsBack(t *testing.T) {
	a := newGuardTestApp(t)
	writeGuardConfig(t, a, "old: 1\n")
	a.running = true
	a.guardValidateFn = func() error { return nil }
	a.guardHealthFn = func() bool { return false }
	restarts := 0
	a.guardRestartFn = func() error {
		restarts++
		return nil
	}
	err := a.applyConfigGuarded(func() error {
		return os.WriteFile(a.configPath(), []byte("new: 1\n"), 0600)
	})
	if err == nil {
		t.Fatalf("健康检查失败时应返回错误")
	}
	if got := readGuardConfig(t, a); got != "old: 1\n" {
		t.Fatalf("不健康时应恢复旧配置，实际: %q", got)
	}
	if restarts != 2 {
		t.Fatalf("恢复后应再重启一次（共 2 次），实际 %d 次", restarts)
	}
}

func TestApplyConfigGuardedRunningSuccess(t *testing.T) {
	a := newGuardTestApp(t)
	writeGuardConfig(t, a, "old: 1\n")
	a.running = true
	a.guardValidateFn = func() error { return nil }
	a.guardHealthFn = func() bool { return true }
	restarts := 0
	a.guardRestartFn = func() error {
		restarts++
		return nil
	}
	err := a.applyConfigGuarded(func() error {
		return os.WriteFile(a.configPath(), []byte("new: 1\n"), 0600)
	})
	if err != nil {
		t.Fatalf("应用应成功: %v", err)
	}
	if got := readGuardConfig(t, a); got != "new: 1\n" {
		t.Fatalf("应用后内容不对: %q", got)
	}
	if restarts != 1 {
		t.Fatalf("成功时只重启一次，实际 %d 次", restarts)
	}
}
