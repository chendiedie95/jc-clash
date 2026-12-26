// jumplist.go：任务栏跳转列表（Jump List，v2.3.5）。
//
// 任务栏跳转列表是 Windows 任务栏图标右键弹出的快捷任务（打开界面 / 开关代理 /
// 切换到最快节点）。实现走 COM ICustomDestinationList（见 jumplist_windows.go），
// 三个任务与开始菜单快捷方式（shortcut_windows.go 的 createQuickShortcuts）
// 用同一份任务表、同一套命令行参数（--toggle / --fastest），点任务时：
//   - 主程序已在跑：新起的进程把动作转发给已在跑的实例（quickaction.go），
//     自己直接退出，不抢端口；
//   - 主程序没在跑：新进程正常启动，起来后自己执行一次该动作，继续常驻。
// 沙箱无 Windows：COM 部分在 Linux 下编不过、也跑不了，applyJumpList 在
// 非 Windows 下只返回“仅 Windows”的明确错误；任务表与参数解析是纯逻辑，
// 单测在 Linux 下也能覆盖。真机效果标待验。

package main

import (
	"fmt"
	"runtime"
	"strings"
)

// jumpListAppID：跳转列表与任务栏分组用的 AppUserModelID。COM 里 SetAppID 与
// 进程的 SetCurrentProcessExplicitAppUserModelID 必须用同一个值，
// 否则任务栏按钮上看不到这份跳转列表。
const jumpListAppID = "JCGo"

// jumpTask：跳转列表里的一项任务。
type jumpTask struct {
	Title string `json:"title"` // 显示名（中文）
	Args  string `json:"args"`  // 点任务时传给 JCClash.exe 的参数
	Desc  string `json:"desc"`  // 任务说明（中文）
}

// jumpListTasks：跳转列表的三项任务（与开始菜单快捷方式一致）。
func jumpListTasks() []jumpTask {
	return []jumpTask{
		{Title: "打开界面", Args: "", Desc: "打开 JCGo 管理界面"},
		{Title: "开关代理", Args: "--toggle", Desc: "开关代理"},
		{Title: "切换到最快节点", Args: "--fastest", Desc: "测一轮延迟，切到最快的节点"},
	}
}

// parseQuickAction：从命令行参数里认快捷动作（跳转列表 / 开始菜单快捷方式
// 点进来时带的参数）。只认 --toggle / --fastest，其余一律忽略，返回 ""。
func parseQuickAction(args []string) string {
	for _, a := range args {
		switch strings.TrimSpace(a) {
		case "--toggle":
			return "toggle"
		case "--fastest":
			return "fastest"
		}
	}
	return ""
}

// jumpListStatus：给 /api/jumplist GET 用的状态文案（平台相关部分在
// jumplist_windows.go / jumplist_other.go 里补）。
func jumpListStatus() (string, bool) {
	if jumpListAvailable() {
		return "已实现：任务栏跳转列表走 COM ICustomDestinationList（真机待验）", true
	}
	return fmt.Sprintf("仅 Windows：当前是 %s，COM 跳转列表需在 Windows 真机上设置；已提供开始菜单快捷方式代替", runtime.GOOS), false
}

// ---- COM 虚表序号（按 Windows SDK 头文件与 Chromium jumplist.cc 的顺序） ----
// 沙箱无 Windows 也能编、能测：序号错一位，真机上就调错方法，
// 所以用常量钉住，jumplist_test.go 会逐个核对。
// ICustomDestinationList：IUnknown(0~2) 后依次是 SetAppID, BeginList,
// AppendCategory, AppendKnownCategory, AddUserTasks, CommitList,
// GetRemovedDestinations, DeleteList, AbortList。
const (
	cdlSetAppID     = 3
	cdlBeginList    = 4
	cdlAddUserTasks = 7
	cdlCommitList   = 8
)

// IShellLinkW：IUnknown(0~2) 后 GetPath=3 … SetPath=20。
const (
	slSetDescription      = 7
	slSetWorkingDirectory = 9
	slSetArguments        = 11
	slSetShowCmd          = 15
	slSetIconLocation     = 17
	slSetPath             = 20
)

// IObjectArray：IUnknown(0~2) 后 GetCount=3, GetAt=4。
const (
	oaGetCount = 3
	oaGetAt    = 4
)

const swShowNormal = 1
