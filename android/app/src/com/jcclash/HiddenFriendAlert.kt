package com.jcclash

/**
 * “有人用节点”提醒的隐藏入口：纯逻辑（不依赖 Android API，可 JVM 单测）。
 *
 * 功能本身默认开着（MainActivity 启动时就排 15 分钟轮询闹钟），
 * 只是不在界面上留入口和字样：只有在“更多”页连点版本号 5 下，
 * 才弹出一个带开关的隐藏对话框，那是唯一能开关它的地方。
 *
 * 连点规则：5 下之内每一下与上一间隔不超过 TAP_WINDOW_MS；
 * 隔久了计数清零重数；第 5 下触发后计数清零（再连点 5 下才能再弹）。
 */
class HiddenFriendAlert private constructor() {

    /** 隐藏开关拨动后要做的事：开就排闹钟，关就取消闹钟。 */
    enum class ToggleAction { SCHEDULE, CANCEL }

    companion object {
        /** 连点几下触发隐藏开关。 */
        const val REQUIRED_TAPS = 5

        /** 两下之间的最长间隔（毫秒）；隔久了算新的一轮。 */
        const val TAP_WINDOW_MS = 3000L

        /** 提醒总开关的默认值：默认开（与 FriendEventPoller 同一个值）。 */
        const val DEFAULT_ENABLED = true

        @JvmStatic
        fun actionFor(enabled: Boolean): ToggleAction {
            return if (enabled) ToggleAction.SCHEDULE else ToggleAction.CANCEL
        }
    }

    /** 连点计数器：tap() 在第 5 下返回 true（触发），其余返回 false。 */
    class TapCounter {
        private var count = 0
        private var lastTapMs = 0L

        fun tap(nowMs: Long): Boolean {
            if (count > 0 && nowMs - lastTapMs > TAP_WINDOW_MS) count = 0
            lastTapMs = nowMs
            count++
            if (count >= REQUIRED_TAPS) {
                count = 0
                return true
            }
            return false
        }

        fun tapCount(): Int = count
    }
}
