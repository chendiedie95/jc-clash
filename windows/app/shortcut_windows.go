//go:build windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
)

// shortcut_windows.go：桌面快捷方式（v2.3.4，F9）。
// 在桌面上建 JCGo.lnk，双击启动当前 exe（托盘常驻 + 快捷换节点已在
// tray_windows.go）。用 PowerShell 调 WScript.Shell 建 .lnk，不用管理员权限。

// createDesktopShortcut：在桌面建 JCGo.lnk。
func createDesktopShortcut() error {
	exe, err := os.Executable()
	if err != nil {
		return fmt.Errorf("拿不到当前程序路径: %v", err)
	}
	desktop, err := desktopDir()
	if err != nil {
		return err
	}
	lnk := filepath.Join(desktop, "JCGo.lnk")
	ps := fmt.Sprintf(
		`$ws = New-Object -ComObject WScript.Shell; `+
			`$s = $ws.CreateShortcut('%s'); `+
			`$s.TargetPath = '%s'; `+
			`$s.WorkingDirectory = '%s'; `+
			`$s.Description = 'JCGo 代理'; $s.Save()`,
		lnk, exe, filepath.Dir(exe))
	cmd := exec.Command("powershell", "-NoProfile", "-NonInteractive", "-Command", ps)
	if out, err := cmd.CombinedOutput(); err != nil {
		return fmt.Errorf("创建桌面快捷方式失败: %v（%s）", err, string(out))
	}
	return nil
}

// createQuickShortcuts：开始菜单快捷方式（v2.3.5 A⑩，与任务栏跳转列表共用
// 同一份任务表，见 jumplist.go 的 jumpListTasks）。建三个 .lnk：打开界面、
// 开关代理、切换到最快节点（后两个用命令行参数进程序，处理见 quickaction.go）。
// 真正的任务栏跳转列表走 COM ICustomDestinationList，见 jumplist_windows.go。
func createQuickShortcuts() error {
	exe, err := os.Executable()
	if err != nil {
		return fmt.Errorf("拿不到当前程序路径: %v", err)
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return fmt.Errorf("拿不到用户目录: %v", err)
	}
	dir := filepath.Join(home, "AppData", "Roaming", "Microsoft", "Windows", "Start Menu", "Programs", "JCGo")
	if err := os.MkdirAll(dir, 0755); err != nil {
		return fmt.Errorf("建开始菜单目录失败: %v", err)
	}
	items := []struct{ name, args, desc string }{
		{"打开界面", "", "打开 JCGo 管理界面"},
		{"开关代理", "--toggle", "开关代理"},
		{"切换到最快节点", "--fastest", "测一轮延迟，切到最快的节点"},
	}
	for _, it := range items {
		lnk := filepath.Join(dir, "JCGo "+it.name+".lnk")
		ps := fmt.Sprintf(
			`$ws = New-Object -ComObject WScript.Shell; `+
				`$s = $ws.CreateShortcut('%s'); `+
				`$s.TargetPath = '%s'; $s.Arguments = '%s'; `+
				`$s.WorkingDirectory = '%s'; `+
				`$s.Description = '%s'; $s.Save()`,
			lnk, exe, it.args, filepath.Dir(exe), it.desc)
		cmd := exec.Command("powershell", "-NoProfile", "-NonInteractive", "-Command", ps)
		if out, err := cmd.CombinedOutput(); err != nil {
			return fmt.Errorf("创建快捷方式 %q 失败: %v（%s）", it.name, err, string(out))
		}
	}
	return nil
}
func desktopDir() (string, error) {
	home, err := os.UserHomeDir()
	if err != nil {
		return "", fmt.Errorf("拿不到用户目录: %v", err)
	}
	// 先试 OneDrive 桌面，再试普通桌面
	for _, p := range []string{
		filepath.Join(home, "OneDrive", "Desktop"),
		filepath.Join(home, "Desktop"),
	} {
		if fi, err := os.Stat(p); err == nil && fi.IsDir() {
			return p, nil
		}
	}
	return "", fmt.Errorf("找不到桌面目录")
}
