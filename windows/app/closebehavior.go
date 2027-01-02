// closebehavior.go：v2.9.0 关闭窗口行为（Windows）。
//
// 现状（v2.4.1 起）：HideWindowOnClose=true，关窗口实际是藏到托盘、
// 代理继续跑——任务描述里的“默认关窗口即退出”与代码现状不符，
// 规矩是“别改默认行为”，所以默认仍是藏托盘（"tray"）。
//
// 三态：
//   "tray" 关窗口藏到托盘继续跑（默认=现状）
//   "quit" 关窗口即退出程序
//   "ask"  每次关窗口时问一次（可顺手记住选择）
//
// Linux 无窗口：只存设置、文档里说明（wails_other.go 仍是老行为）。
// Wails 单进程改双进程不做。
package main

const (
	CloseBehaviorTray = "tray"
	CloseBehaviorQuit = "quit"
	CloseBehaviorAsk  = "ask"
)

// closeBehaviorChoices：关窗口时问一次的按钮（顺序即对话框里的顺序）。
var closeBehaviorChoices = []string{
	"留在托盘", "退出程序", "留在托盘并记住", "退出程序并记住", "取消",
}

// normalizeCloseBehavior：空值/非法值回落到默认 tray。
func normalizeCloseBehavior(s string) string {
	switch s {
	case CloseBehaviorQuit, CloseBehaviorAsk:
		return s
	default:
		return CloseBehaviorTray
	}
}

// closeAction：按行为返回关窗口时要做的动作。
//   "tray" 藏到托盘（Wails 的 HideWindowOnClose 负责，OnBeforeClose 放行）
//   "quit" 退出程序（OnBeforeClose 拦住默认动作，异步调 wailsQuit）
//   "ask"  弹对话框问（OnBeforeClose 拦住，等用户选）
func closeAction(behavior string) string {
	switch normalizeCloseBehavior(behavior) {
	case CloseBehaviorQuit:
		return "quit"
	case CloseBehaviorAsk:
		return "ask"
	default:
		return "tray"
	}
}

// applyCloseChoice：用户在“问一次”对话框里选的按钮 → 动作 +
// 是否记住（记住就把行为写回设置）。返回 (action, remember, newBehavior)。
// action："tray" | "quit" | "cancel"。
func applyCloseChoice(choice string) (action string, remember bool, newBehavior string) {
	switch choice {
	case "留在托盘":
		return "tray", false, ""
	case "退出程序":
		return "quit", false, ""
	case "留在托盘并记住":
		return "tray", true, CloseBehaviorTray
	case "退出程序并记住":
		return "quit", true, CloseBehaviorQuit
	default: // "取消" / 关掉对话框 / 意外返回值
		return "cancel", false, ""
	}
}
