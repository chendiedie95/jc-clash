package com.jcclash

/**
 * “稳”字优先的故障切换（v2.3.4 追加②）。
 *
 * 与 AutoFailover（连续 2 次失败就切）的区别：
 * - 更稳：延迟偶尔升高不换线，要连续三轮确认失败才换
 *   （单次抖动、一次测速超时都只记一笔，不切）；
 * - 切过去后原线路恢复了也不自动切回（防来回横跳），
 *   要用户自己手动选回去；
 * - 切走后有冷却：30 分钟内同一节点只触发一次切换，
 *   避免一轮测速里反复切。
 *
 * 复用 AutoFailover.pickNext 挑下一个节点。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class StableFailover private constructor() {

    /** 稳字优先的跟踪器。 */
    class Tracker {
        /** 当前节点连续失败轮数（成功一次就清零）。 */
        var consecutiveFails = 0
            private set

        /** 被切走的手动选节点（恢复了也不自动切回去）。 */
        var originalNode: String? = null
            private set

        /** 上次触发切换的时间戳（冷却用）。 */
        var lastSwitchMs = 0L
            private set

        /**
         * 记一轮结果：ok=false 累计失败轮数；连续 3 轮失败且过了
         * 冷却才返回 true（该切了）；ok=true 清零返回 false。
         */
        fun record(ok: Boolean, nowMs: Long): Boolean {
            if (ok) {
                consecutiveFails = 0
                return false
            }
            consecutiveFails++
            if (consecutiveFails < StableFailover.FAILS_TO_TRIGGER) return false
            if (nowMs - lastSwitchMs < StableFailover.SWITCH_COOLDOWN_MS &&
                lastSwitchMs > 0
            ) {
                return false
            }
            lastSwitchMs = nowMs
            consecutiveFails = 0
            return true
        }

        fun noteOriginal(node: String?) {
            originalNode = node
        }

        fun clearOriginal() {
            originalNode = null
        }

        fun reset() {
            consecutiveFails = 0
        }
    }

    companion object {
        /** 连续失败几轮才切（比 AutoFailover 的 2 轮更稳）。 */
        const val FAILS_TO_TRIGGER = 3

        /** 同一节点两次切换之间至少隔 30 分钟。 */
        const val SWITCH_COOLDOWN_MS = 30L * 60 * 1000

        /** 挑下一个节点（复用 AutoFailover 的挑法）。 */
        @JvmStatic
        fun pickNext(
            current: String,
            candidates: List<AutoFailover.Candidate>
        ): String? {
            return AutoFailover.pickNext(current, candidates)
        }

        /**
         * 原线路恢复了要不要自动切回去：永远不（防来回横跳）。
         * 这个函数就是把这条规矩写死在代码里，调用方不用再判断。
         */
        @JvmStatic
        fun shouldSwitchBack(): Boolean = false

        /** 切换通知文本。 */
        @JvmStatic
        fun switchText(from: String, to: String): String {
            return "节点「$from」连续三轮确认不通，已稳切到「$to」；原线路恢复也不会自动切回"
        }
    }
}
