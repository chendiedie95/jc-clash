//go:build windows

package main

import (
	_ "embed"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/getlantern/systray"
)

//go:embed jc-icon.ico
var trayIcon []byte

// 托盘节点子菜单：systray 没有删除菜单项的接口，所以预建固定数量的槽位，
// 刷新时改标题/显隐复用；点哪个槽位就切到当时槽位对应的节点。
const trayNodeSlots = 30

var (
	trayNodeNames = make([]string, trayNodeSlots)
	trayNodeMu    sync.RWMutex
	trayNodeClick = make(chan string, 4)
)

// startTrayAsync 启动 Windows 托盘图标（只在 Windows 上有；Linux 下是空操作）。
// Wails 版：systray 要和 Wails 各占一个消息循环，Wails 占主线程，
// 所以托盘放 goroutine 跑（Wails 官方文档推荐的就是这套组合）。
// 关掉窗口不会退出程序，托盘常驻，核心继续转发；从托盘可以重新打开界面、开关代理、切换节点或退出。
func startTrayAsync() {
	go systray.Run(trayReady, trayExit)
}

func trayReady() {
	systray.SetIcon(trayIcon)
	applyIconVariant(app.state.IconVariant) // v2.3.4（B2）：托盘图标跟用户选的变体
	systray.SetTitle("JCGo")
	systray.SetTooltip("JCGo")
	mOpen := systray.AddMenuItem("打开界面", "显示 JCGo 窗口")
	// 当前节点 + 今日流量（只看，不可点；A5 托盘快捷换节点）
	mCurrent := systray.AddMenuItem("当前：未选择节点", "当前用的节点与今日流量")
	mCurrent.Disable()
	mToggle := systray.AddMenuItem("开启代理", "开关代理")
	// v2.3.5（A⑩）：托盘菜单快捷项——切到最快节点
	mFastest := systray.AddMenuItem("切换到最快节点", "测一轮延迟，切到最快的节点")
	mNodes := systray.AddMenuItem("切换节点", "不用打开界面，直接换节点")
	mKill := systray.AddMenuItemCheckbox("断网保护", "代理意外断开时直接断网，不裸奔", app.state.KillSwitch)
	mAlert := systray.AddMenuItem("本月流量提醒", "本月流量已用到提醒线")
	mAlert.Disable()
	mAlert.Hide()
	// v2.3.4（F9）：托盘里直接建桌面快捷方式
	mShortcut := systray.AddMenuItem("创建桌面快捷方式", "在桌面上放一个 JCGo 快捷方式")
	systray.AddSeparator()
	mQuit := systray.AddMenuItem("退出", "关闭代理并退出 JCGo")

	// 节点子菜单槽位（先建好，刷新时填名字）
	nodeItems := make([]*systray.MenuItem, trayNodeSlots)
	for i := 0; i < trayNodeSlots; i++ {
		it := mNodes.AddSubMenuItem("", "")
		it.Hide()
		nodeItems[i] = it
		slot := i
		go func() {
			for range it.ClickedCh {
				trayNodeMu.RLock()
				name := trayNodeNames[slot]
				trayNodeMu.RUnlock()
				if name != "" {
					trayNodeClick <- name
				}
			}
		}()
	}

	// 菜单状态每 2 秒刷新一次（开关文字、断网保护勾、流量提醒、节点列表）
	go func() {
		lastSig := ""
		for range time.Tick(2 * time.Second) {
			app.mu.Lock()
			running := app.running
			ks := app.state.KillSwitch
			proxies := append([]string{}, app.proxies...)
			current := app.state.SelectedNode
			alertOn, used, quota, pct := app.trafficAlertInfo()
			tUp, tDown := app.todayTraffic()
			// v2.3.5（A⑨）：托盘实时速度（上下行分开显示）
			spUp, spDn := app.speedUp, app.speedDn
			app.mu.Unlock()
			if current == "" {
				mCurrent.SetTitle("当前：未选择节点")
			} else {
				mCurrent.SetTitle(fmt.Sprintf("当前：%s · 今日 ↑%s ↓%s", current, formatBytes(tUp), formatBytes(tDown)))
			}
			if running {
				mToggle.SetTitle("关闭代理")
			} else {
				mToggle.SetTitle("开启代理")
			}
			if ks {
				mKill.Check()
			} else {
				mKill.Uncheck()
			}
			if alertOn {
				mAlert.SetTitle(fmt.Sprintf("⚠ 本月流量已用 %s / %s（提醒线 %d%%）", formatBytes(used), formatBytes(quota), pct))
				mAlert.Show()
				systray.SetTooltip(fmt.Sprintf("JCGo - 本月流量已用 %s，超过提醒线 %d%%", formatBytes(used), pct))
			} else {
				mAlert.Hide()
				// v2.3.5（A⑨）：托盘提示实时显示上下行速度
				systray.SetTooltip(fmt.Sprintf("JCGo ↑%s ↓%s", formatBytes(spUp)+"/s", formatBytes(spDn)+"/s"))
			}
			// 节点列表变了才重填子菜单（避免每 2 秒闪）
			sig := current + "|" + strings.Join(app.orderProxies(proxies), "\x00")
			if sig != lastSig {
				lastSig = sig
				names := app.orderProxies(proxies)
				trayNodeMu.Lock()
				for i := 0; i < trayNodeSlots; i++ {
					if i < len(names) {
						trayNodeNames[i] = names[i]
						title := names[i]
						if names[i] == current {
							title = "● " + title
						}
						nodeItems[i].SetTitle(title)
						nodeItems[i].Show()
					} else {
						trayNodeNames[i] = ""
						nodeItems[i].Hide()
					}
				}
				trayNodeMu.Unlock()
			}
		}
	}()

	for {
		select {
		case <-mOpen.ClickedCh:
			// Wails 版：显示原生窗口，不再开浏览器
			wailsShowWindow()
		case <-mToggle.ClickedCh:
			app.mu.Lock()
			running := app.running
			app.mu.Unlock()
			if running {
				app.powerOff()
				// 用户主动点托盘开关关代理：播关音
				app.playToggleSound(false)
			} else {
				if _, err := app.powerOnWithFallback(); err != nil {
					app.lastErr = err.Error()
				} else {
					// 用户主动点托盘开关开代理：播开音
					app.playToggleSound(true)
				}
			}
		case <-mFastest.ClickedCh:
			// v2.3.5（A⑩）：托盘里直接切最快节点（测一轮，不走自动选择组）
			go func() {
				delays, _, _ := app.measureAllDelays()
				best := ""
				bestMs := 0
				for n, d := range delays {
					if n == autoGroupName || d < 0 {
						continue
					}
					if best == "" || d < bestMs {
						best, bestMs = n, d
					}
				}
				if best == "" {
					app.lastErr = "没有测到可用的节点"
					return
				}
				if err := app.selectNode(best); err != nil {
					app.lastErr = err.Error()
				} else {
					notifyUser("已切换到最快节点", fmt.Sprintf("%s（%dms）", best, bestMs))
				}
			}()
		case name := <-trayNodeClick:
			if err := app.selectNode(name); err != nil {
				app.lastErr = err.Error()
			}
		case <-mKill.ClickedCh:
			app.mu.Lock()
			app.state.KillSwitch = !app.state.KillSwitch
			on := app.state.KillSwitch
			app.mu.Unlock()
			app.saveState()
			if on {
				mKill.Check()
			} else {
				mKill.Uncheck()
				// 关掉断网保护时，如果之前设了断网代理且核心在跑，恢复正常代理
				app.mu.Lock()
				running := app.running
				killDead := app.killDead
				app.mu.Unlock()
				if running && killDead {
					_ = setSystemProxy(fmt.Sprintf("127.0.0.1:%d", app.mixPort))
					app.mu.Lock()
					app.killDead = false
					app.mu.Unlock()
				}
			}
		case <-mQuit.ClickedCh:
			// Wails 版：走 Wails 退出，清理在 OnShutdown（trayExit）里做
			wailsQuit()
		case <-mShortcut.ClickedCh:
			if err := createDesktopShortcut(); err != nil {
				app.lastErr = err.Error()
			} else {
				notifyUser("JCGo", "桌面快捷方式已创建")
			}
		}
	}
}

func trayExit() {
	app.powerOff()
	// 干净退出：删崩溃标记（v2.3.4 保活）
	_ = os.Remove(filepath.Join(app.dataDir, "running.flag"))
}
