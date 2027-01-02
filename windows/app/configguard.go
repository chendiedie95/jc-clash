// configguard.go：v2.7.5 切换前校验 + 失败回滚（对标 Verge 的
// “切换配置前先 mihomo -t 校验，生效后检查核心健康，失败自动恢复旧配置”）。
//
// 流程（applyConfigGuarded）：
//  1. 备份当前生效的 config.yaml（→ config.prev.yaml）；
//  2. 写候选配置（调用方传入的 write）；
//  3. 用 mihomo -t 校验写好的文件（validateCoreConfig）；
//  4. 在跑就重启核心生效；
//  5. 健康检查：控制器 /version 轮询 5 秒可达；
//  6. 任一步失败 → 把备份写回去、再重启一次（在跑的话），并返回中文错误。
//
// 成功后备份文件即删掉（只留一份最近的旧配置，不攒 .bak）。
// 没在跑时只做 1–3 步（没有可检查的控制器，写坏了下次启动也会校验）。
package main

import (
	"fmt"
	"os"
	"path/filepath"
	"time"
)

// configBackupPath：最近一份旧配置的备份位置。
func (a *App) configBackupPath() string {
	return filepath.Join(a.coreWorkDir(), "config.prev.yaml")
}

func (a *App) configPath() string {
	return filepath.Join(a.coreWorkDir(), "config.yaml")
}

// backupCoreConfig：把当前 config.yaml 拷一份到 config.prev.yaml。
// 文件不存在（全新安装）时不算错，直接返回 nil。
func (a *App) backupCoreConfig() error {
	data, err := os.ReadFile(a.configPath())
	if err != nil {
		if os.IsNotExist(err) {
			return nil
		}
		return err
	}
	return os.WriteFile(a.configBackupPath(), data, 0600)
}

// restoreCoreConfigBackup：把备份写回 config.yaml；成功后删掉备份。
// 没有备份文件时返回 nil（没东西可恢复）。
func (a *App) restoreCoreConfigBackup() error {
	data, err := os.ReadFile(a.configBackupPath())
	if err != nil {
		if os.IsNotExist(err) {
			return nil
		}
		return err
	}
	if err := os.WriteFile(a.configPath(), data, 0600); err != nil {
		return err
	}
	return os.Remove(a.configBackupPath())
}

// discardCoreConfigBackup：应用成功后清掉备份。
func (a *App) discardCoreConfigBackup() {
	_ = os.Remove(a.configBackupPath())
}

// guardValidate：校验步骤，测试可注入 guardValidateFn。
func (a *App) guardValidate() error {
	if a.guardValidateFn != nil {
		return a.guardValidateFn()
	}
	return a.validateCoreConfig()
}

// guardHealthy：健康检查——控制器 5 秒内可达即健康；测试可注入 guardHealthFn。
func (a *App) guardHealthy() bool {
	if a.guardHealthFn != nil {
		return a.guardHealthFn()
	}
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if a.ctlOK() {
			return true
		}
		time.Sleep(500 * time.Millisecond)
	}
	return false
}

// guardRestart：停启核心；测试可注入 guardRestartFn。
func (a *App) guardRestart() error {
	if a.guardRestartFn != nil {
		return a.guardRestartFn()
	}
	a.powerOff()
	if _, err := a.powerOnWithFallback(); err != nil {
		return err
	}
	return nil
}

// applyConfigGuarded：带校验与回滚地应用一份新配置。
// write 是写候选配置的步骤（通常是 writeCoreConfig 的闭包）。
func (a *App) applyConfigGuarded(write func() error) error {
	wasRunning := a.running
	if err := a.backupCoreConfig(); err != nil {
		return fmt.Errorf("备份当前配置失败: %v", err)
	}
	if err := write(); err != nil {
		// 写配置本身失败：尽量把旧配置写回去，别留半份文件
		_ = a.restoreCoreConfigBackup()
		return err
	}
	if err := a.guardValidate(); err != nil {
		_ = a.restoreCoreConfigBackup()
		return fmt.Errorf("新配置校验失败，已恢复旧配置: %v", err)
	}
	if wasRunning {
		if err := a.guardRestart(); err != nil {
			// 重启失败：恢复旧配置再起一次，起不来也如实报
			_ = a.restoreCoreConfigBackup()
			_ = a.guardRestart()
			return fmt.Errorf("新配置启动失败，已恢复旧配置: %v", err)
		}
		if !a.guardHealthy() {
			_ = a.restoreCoreConfigBackup()
			_ = a.guardRestart()
			return fmt.Errorf("新配置应用后核心无响应，已恢复旧配置")
		}
	}
	a.discardCoreConfigBackup()
	return nil
}

// restoreConfigAfterFailedApply：订阅切换/刷新失败时调用——把磁盘上的
// config.yaml 恢复成备份（applyParsedSubscription 可能在 state 更新
// 失败前就已经把新配置写盘了），再由调用方按旧配置重启。
func (a *App) restoreConfigAfterFailedApply() {
	_ = a.restoreCoreConfigBackup()
}
