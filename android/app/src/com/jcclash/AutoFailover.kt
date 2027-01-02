package com.jcclash

/**
 * 断线自动切备（纯逻辑；通知与重启在 MainActivity / FailoverNotifier）。
 *
 * 当前用的节点挂了（连续两次测速不通，或核心启动失败记一次），
 * 自动切到下一个能用的节点，不用用户手动换；切了之后发通知告诉
 * 用户换到哪个节点了。手动选的节点被切走后记下来（originalNode），
 * 等它恢复了也不自动切回去（免得来回跳），用户自己再选。
 *
 * v2.8.0 确认式故障转移（对标 Verge 的 Confirmed Failover）：
 * - 双目标双轮：每轮同时探 Google 与 Cloudflare 的 generate_204，
 *   两个都失败才算一轮失败；连续两轮失败才触发切换（单目标抖动不误切）；
 * - 切换后验证：切过去的新节点再探一次，不通自动回滚到原节点；
 * - 冷却窗口：切备后 10 分钟内不再触发，防来回跳；
 * - 切换事件记下来（FailoverLog，最多 50 条），可撤销（revert）。
 *
 * 注意：应用层切备只针对手动选的节点；mihomo 自带的 fallback /
 * url-test 自动组让核心自己管，这里不碰（AUTO_GROUP_NAME 不参与）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class AutoFailover private constructor() {

    /** 候选节点：名字 + 最近一次测速（毫秒；null = 没测过；<0 = 不通）。 */
    class Candidate(val name: String, val delayMs: Int?)

    /** 一轮双目标探针的结果（null = 该目标没探到，不算数）。 */
    class ProbeRound(
        @JvmField val googleOk: Boolean?,
        @JvmField val cloudflareOk: Boolean?
    ) {
        /** 两个目标都明确失败才算一轮失败；任一通了就是活的。 */
        fun failed(): Boolean = googleOk == false && cloudflareOk == false

        /** 任一目标通了就是活的。 */
        fun alive(): Boolean = googleOk == true || cloudflareOk == true
    }

    /** 一次切换事件（记下来、可撤销）。 */
    class FailoverEvent(
        @JvmField val timeMs: Long,
        @JvmField val fromNode: String,
        @JvmField val toNode: String,
        @JvmField val reason: String,
        /** 切过去后验证不通、已自动回滚。 */
        @JvmField var rolledBack: Boolean,
        /** 用户/噜噜手动撤销（切回原节点）。 */
        @JvmField var reverted: Boolean
    )

    /** 切换事件记录（内存环，最多 50 条；JSON 存 prefs）。 */
    class FailoverLog {
        private val events = ArrayList<FailoverEvent>()

        /** 记一笔；超 50 条丢最旧的。 */
        @Synchronized
        fun record(e: FailoverEvent) {
            events.add(e)
            while (events.size > FailoverLog.MAX_EVENTS) events.removeAt(0)
        }

        /** 最近一笔（没有返回 null）。 */
        @Synchronized
        fun latest(): FailoverEvent? = events.lastOrNull()

        /** 全部事件（新→旧）。 */
        @Synchronized
        fun allNewestFirst(): List<FailoverEvent> = events.reversed()

        /** 把最近一笔标成已撤销。 */
        @Synchronized
        fun markLatestReverted() {
            events.lastOrNull()?.let { it.reverted = true }
        }

        /** 把最近一笔标成已回滚。 */
        @Synchronized
        fun markLatestRolledBack() {
            events.lastOrNull()?.let { it.rolledBack = true }
        }

        @Synchronized
        fun size(): Int = events.size

        /** 序列化（prefs 存一份，App 重启后还能看）。 */
        @Synchronized
        fun toJson(): String {
            val sb = StringBuilder("[")
            for ((i, e) in events.withIndex()) {
                if (i > 0) sb.append(",")
                sb.append("{\"t\":").append(e.timeMs)
                    .append(",\"from\":").append(ConfigGen.jsonQuote(e.fromNode))
                    .append(",\"to\":").append(ConfigGen.jsonQuote(e.toNode))
                    .append(",\"reason\":").append(ConfigGen.jsonQuote(e.reason))
                    .append(",\"rolledBack\":").append(e.rolledBack)
                    .append(",\"reverted\":").append(e.reverted).append("}")
            }
            return sb.append("]").toString()
        }

        companion object {
            const val MAX_EVENTS = 50

            /** 从 JSON 恢复；解析失败返回空记录（不崩）。 */
            @JvmStatic
            fun fromJson(json: String?): FailoverLog {
                val log = FailoverLog()
                if (json.isNullOrBlank()) return log
                try {
                    val root = MiniJson.asList(MiniJson.parse(json)) ?: return log
                    for (item in root) {
                        val m = MiniJson.asMap(item) ?: continue
                        val t = (MiniJson.intVal(m, "t") ?: 0).toLong()
                        val from = MiniJson.str(m, "from") ?: continue
                        val to = MiniJson.str(m, "to") ?: continue
                        val reason = MiniJson.str(m, "reason") ?: ""
                        val rb = MiniJson.boolVal(m, "rolledBack") ?: false
                        val rv = MiniJson.boolVal(m, "reverted") ?: false
                        log.record(FailoverEvent(t, from, to, reason, rb, rv))
                    }
                } catch (ignored: Exception) {
                }
                return log
            }
        }
    }

    /** 连续失败计数器（一个节点挂了记几次）。 */
    class Tracker {
        /** 当前节点连续失败次数（成功一次就清零）。 */
        var consecutiveFails = 0
            private set

        /** 连续失败的双目标轮数（成功一轮就清零）。 */
        var failedRounds = 0
            private set

        /** 上次切备的时间（毫秒）；0 = 还没切过。 */
        var lastSwitchMs = 0L
            private set

        /** 被切走的手动选节点（恢复了也不自动切回去）。 */
        var originalNode: String? = null
            private set

        /**
         * 记一次当前节点的结果：ok=false 连续失败到 2 次就返回 true
         * （该切备了）；ok=true 清零返回 false。
         * （单目标老路径，v2.8.0 起主流程改走 recordRound。）
         */
        fun record(ok: Boolean): Boolean {
            if (ok) {
                consecutiveFails = 0
                return false
            }
            consecutiveFails++
            return consecutiveFails >= AutoFailover.FAILS_TO_TRIGGER
        }

        /**
         * 记一轮双目标探针：两个目标都失败才算一轮失败；任一通了清零。
         * 探针本身没结果（控制器连不上等）时不计数、不清零。
         * 连续两轮失败且过了冷却窗口返回 true（该切备了）。
         */
        @Synchronized
        fun recordRound(googleOk: Boolean?, cloudflareOk: Boolean?, nowMs: Long): Boolean {
            val round = ProbeRound(googleOk, cloudflareOk)
            if (round.alive()) {
                failedRounds = 0
                consecutiveFails = 0
                return false
            }
            if (!round.failed()) return false // 探针没结论：不计数
            failedRounds++
            consecutiveFails++
            if (failedRounds < AutoFailover.ROUNDS_TO_TRIGGER) return false
            if (!canTrigger(nowMs)) {
                // 冷却期内攒的轮数作废：窗口过后要重新攒两轮才触发，
                // 否则窗口一过、再失败一轮就立刻切，冷却等于没起作用。
                failedRounds = 0
                return false
            }
            failedRounds = 0
            return true
        }

        /** 冷却窗口过了才能再触发（切备后 10 分钟内不重复切）。 */
        @Synchronized
        fun canTrigger(nowMs: Long): Boolean {
            if (lastSwitchMs == 0L) return true
            return nowMs - lastSwitchMs >= AutoFailover.COOLDOWN_MS
        }

        /** 切备成功后记一笔（启动冷却窗口）。 */
        @Synchronized
        fun noteSwitch(nowMs: Long) {
            lastSwitchMs = nowMs
            failedRounds = 0
            consecutiveFails = 0
        }

        /** 手动换节点 / 恢复后清掉计数（originalNode 由调用方决定清不清）。 */
        fun reset() {
            consecutiveFails = 0
            failedRounds = 0
        }

        fun noteOriginal(node: String?) {
            originalNode = node
        }

        fun clearOriginal() {
            originalNode = null
        }
    }

    companion object {
        /** 连续失败几次触发切备（单目标老路径）。 */
        const val FAILS_TO_TRIGGER = 2

        /** 双目标探针连续失败几轮触发切备。 */
        const val ROUNDS_TO_TRIGGER = 2

        /** 两次自动切备之间至少隔这么久（冷却窗口）。 */
        const val COOLDOWN_MS = 10 * 60 * 1000L

        /** 双目标探针地址：Google 与 Cloudflare 的 generate_204。 */
        const val PROBE_URL_GOOGLE = "https://www.gstatic.com/generate_204"
        const val PROBE_URL_CLOUDFLARE = "https://cp.cloudflare.com/generate_204"

        /**
         * 切换后验证：新节点双目标探针的结果——两个都失败说明新节点
         * 也不通，调用方应回滚到原节点；否则新节点算活的。
         */
        @JvmStatic
        fun newNodeDead(googleOk: Boolean?, cloudflareOk: Boolean?): Boolean {
            return ProbeRound(googleOk, cloudflareOk).failed()
        }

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
