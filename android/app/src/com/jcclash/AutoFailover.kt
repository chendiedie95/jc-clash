package com.jcclash

/**
 * 断线自动切备（纯逻辑；通知与重启在 MainActivity / FailoverNotifier）。
 *
 * 当前用的节点挂了（连续两次测速不通，或核心启动失败记一次），
 * 自动切到下一个能用的节点，不用用户手动换；切了之后发通知告诉
 * 用户换到哪个节点了。手动选的节点被切走后记下来（originalNode），
 * 等它恢复了也不自动切回去（免得来回跳），用户自己再选。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class AutoFailover private constructor() {

    /** 候选节点：名字 + 最近一次测速（毫秒；null = 没测过；<0 = 不通）。 */
    class Candidate(val name: String, val delayMs: Int?)

    /** 连续失败计数器（一个节点挂了记几次）。 */
    class Tracker {
        /** 当前节点连续失败次数（成功一次就清零）。 */
        var consecutiveFails = 0
            private set

        /** 被切走的手动选节点（恢复了也不自动切回去）。 */
        var originalNode: String? = null
            private set

        /**
         * 记一次当前节点的结果：ok=false 连续失败到 2 次就返回 true
         * （该切备了）；ok=true 清零返回 false。
         */
        fun record(ok: Boolean): Boolean {
            if (ok) {
                consecutiveFails = 0
                return false
            }
            consecutiveFails++
            return consecutiveFails >= AutoFailover.FAILS_TO_TRIGGER
        }

        /** 手动换节点 / 恢复后清掉计数（originalNode 由调用方决定清不清）。 */
        fun reset() {
            consecutiveFails = 0
        }

        fun noteOriginal(node: String?) {
            originalNode = node
        }

        fun clearOriginal() {
            originalNode = null
        }
    }

    companion object {
        /** 连续失败几次触发切备。 */
        const val FAILS_TO_TRIGGER = 2

        /**
         * 挑下一个能用的节点：先挑测通的里面延迟最低的；没有测通的就
         * 挑没测过的第一个；全不通返回 null（不切，等用户手动处理）。
         * 当前节点与“自动选择”不参与（切备是切到一个具体节点）。
         */
        @JvmStatic
        fun pickNext(current: String, candidates: List<Candidate>): String? {
            val usable = candidates.filter {
                it.name != current && it.name != ConfigGen.AUTO_GROUP_NAME
            }
            val ok = usable.filter { it.delayMs != null && it.delayMs >= 0 }
                .sortedBy { it.delayMs }
            if (ok.isNotEmpty()) return ok[0].name
            return usable.firstOrNull { it.delayMs == null }?.name
        }
    }
}
