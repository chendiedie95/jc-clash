package com.jcclash

/**
 * 自动化运维（v2.3.4，纯逻辑；v2.3.5 接线说明）：
 * - 定时自动测速 + 自动切最快节点（默认每小时，只在 Wi-Fi 下或按设置跑）：
 *   触发改走 AlarmManager（SpeedTestAlarm 算时间、SpeedTestScheduler 排闹钟、
 *   SpeedTestService 跑测速），主界面关了也能跑；本文件只留“该不该跑 /
 *   挑最快 / 重试间隔”的判定。
 * - 按时间段自动换节点（复用 ScheduleLogic 的分钟算法）：
 *   触发改走 AlarmManager（SlotAlarm 算边界、SlotScheduler 排闹钟、
 *   SlotSwitchReceiver 切节点），本文件只留时间段判定。
 * - 延迟超标提醒（可设阈值，带冷却，同一节点半小时内只提醒一次）
 * - 订阅更新失败自动重试（指数退避，最多 5 次）
 * - 省电：后台任务合并/降频（轮询、测速、更新拼成同一节拍跑）
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class AutoOps private constructor() {

    /** 一个换节点时间段（分钟，0–1439；start > end 表示跨夜）。 */
    class TimeSlot(val startMin: Int, val endMin: Int, val node: String) {
        /** 是否覆盖 minute（跨夜段 start > end 时算两段）。 */
        fun covers(minute: Int): Boolean {
            return if (startMin <= endMin) minute in startMin until endMin
            else minute >= startMin || minute < endMin
        }
    }

    companion object {
        // ---- 定时自动测速 ----
        const val DEFAULT_SPEEDTEST_INTERVAL_HOURS = 1
        const val MIN_SPEEDTEST_INTERVAL_HOURS = 1
        const val MAX_SPEEDTEST_INTERVAL_HOURS = 24

        @JvmStatic
        fun clampIntervalHours(h: Int): Int {
            return when {
                h < MIN_SPEEDTEST_INTERVAL_HOURS -> MIN_SPEEDTEST_INTERVAL_HOURS
                h > MAX_SPEEDTEST_INTERVAL_HOURS -> MAX_SPEEDTEST_INTERVAL_HOURS
                else -> h
            }
        }

        /**
         * 该不该跑定时测速：代理没开不跑；wifiOnly 时非 Wi-Fi 不跑；
         * 距上次不到间隔不跑。
         */
        @JvmStatic
        fun shouldSpeedTest(
            proxyOn: Boolean, wifiOnly: Boolean, isWifi: Boolean,
            lastRunMs: Long, nowMs: Long, intervalHours: Int
        ): Boolean {
            if (!proxyOn) return false
            if (wifiOnly && !isWifi) return false
            if (lastRunMs <= 0L) return true
            val gap = clampIntervalHours(intervalHours).toLong() * 3600 * 1000
            return nowMs - lastRunMs >= gap
        }

        @JvmStatic
        fun nextSpeedTestMs(lastRunMs: Long, intervalHours: Int): Long {
            return lastRunMs + clampIntervalHours(intervalHours).toLong() * 3600 * 1000
        }

        /** 从测速结果里挑最快的节点（ms < 0 视为不通，跳过）；没有可用的返回 null。 */
        @JvmStatic
        fun pickFastest(delays: Map<String, Int>): String? {
            var best: String? = null
            var bestMs = Int.MAX_VALUE
            for ((name, ms) in delays) {
                if (ms >= 0 && ms < bestMs) { best = name; bestMs = ms }
            }
            return best
        }

        // ---- 按时间段自动换节点 ----
        /** 按分钟数（0–1439）挑当前时间段对应的节点；没有匹配返回 null。 */
        @JvmStatic
        fun nodeForMinute(slots: List<TimeSlot>, minute: Int): String? {
            for (s in slots) if (s.covers(minute)) return s.node
            return null
        }

        /** 两时间段是否重叠（跨夜段展开成两段再比）。 */
        @JvmStatic
        fun slotsOverlap(a: TimeSlot, b: TimeSlot): Boolean {
            fun spans(s: TimeSlot): List<Pair<Int, Int>> {
                return if (s.startMin <= s.endMin) listOf(Pair(s.startMin, s.endMin))
                else listOf(Pair(s.startMin, 1440), Pair(0, s.endMin))
            }
            for (x in spans(a)) for (y in spans(b)) {
                if (x.first < y.second && y.first < x.second) return true
            }
            return false
        }

        // ---- 延迟超标提醒 ----
        const val DEFAULT_LATENCY_THRESHOLD_MS = 800
        const val LATENCY_ALERT_COOLDOWN_MS = 30L * 60 * 1000

        @JvmStatic
        fun shouldAlertLatency(
            delayMs: Int, thresholdMs: Int, lastAlertMs: Long, nowMs: Long
        ): Boolean {
            if (delayMs < 0) return false
            if (delayMs < thresholdMs) return false
            if (lastAlertMs <= 0L) return true // 从没提醒过，不受冷却限制
            return nowMs - lastAlertMs >= LATENCY_ALERT_COOLDOWN_MS
        }

        @JvmStatic
        fun latencyAlertText(node: String, delayMs: Int, thresholdMs: Int): String {
            return "节点「" + node + "」延迟 " + delayMs + "ms，超过了 " + thresholdMs +
                "ms，可以换个节点试试"
        }

        // ---- 订阅更新失败自动重试（指数退避） ----
        const val MAX_RETRY = 5
        const val BASE_RETRY_MS = 1000L
        const val MAX_RETRY_MS = 5L * 60 * 1000

        /** 第 attempt 次（从 1 起）失败后等多久再试。 */
        @JvmStatic
        fun retryDelayMs(attempt: Int): Long {
            if (attempt <= 0) return BASE_RETRY_MS
            var d = BASE_RETRY_MS
            var i = 1
            while (i < attempt) { d *= 2; i++ }
            return if (d > MAX_RETRY_MS) MAX_RETRY_MS else d
        }

        @JvmStatic
        fun canRetry(attempt: Int): Boolean = attempt < MAX_RETRY

        // ---- 省电：后台任务合并 ----
        /**
         * 把多个后台任务的间隔对齐到同一个节拍：节拍取最短间隔，
         * 其它任务只在节拍的整数倍上跑，醒一次干多件事。
         * 返回每任务“每几个节拍跑一次”（>=1）。
         */
        @JvmStatic
        fun mergeTicks(intervalsMin: List<Int>): List<Int> {
            if (intervalsMin.isEmpty()) return emptyList()
            val tick = intervalsMin.minOrNull() ?: 1
            val base = if (tick <= 0) 1 else tick
            return intervalsMin.map { iv ->
                val v = if (iv <= 0) 1 else iv
                val n = v / base
                if (n < 1) 1 else n
            }
        }

        /** 非紧急后台任务在省电时是否推迟：低电量且没充电就推迟。 */
        @JvmStatic
        fun shouldDeferBackground(urgent: Boolean, batteryLow: Boolean, charging: Boolean): Boolean {
            if (urgent) return false
            return batteryLow && !charging
        }
    }
}
