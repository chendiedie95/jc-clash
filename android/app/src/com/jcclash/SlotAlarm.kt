package com.jcclash

/**
 * 按时间段换节点的闹钟计划（v2.3.5，纯逻辑）：
 *
 * 之前按时间段换节点靠 MainActivity 的 1 秒轮询 + 1 分钟节流，
 * 主界面一关就停了。现在改走 AlarmManager：SlotScheduler
 * 按这里算出的下一个边界排闹钟，到点由 SlotSwitchReceiver
 * 切节点并排下一次，应用被杀也不影响。
 *
 * 算法：从当前分钟往后逐分钟扫（最多 1440 分钟），找到
 * nodeForMinute 结果第一次变化的那一分钟，那就是下一次
 * 要切节点的时刻；扫一整天都没变化就不排闹钟（等用户改
 * 时间段、重启或下次打开 App 时再排）。
 * 时间段文本格式（一行一个“开始分钟-结束分钟|节点名”，
 * 开始 > 结束表示跨夜），解析失败的行直接跳过、不报错。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SlotAlarm private constructor() {

    /** 下一个切换边界：再过几分钟切 + 切到哪个节点（null 表示当天没边界）。 */
    class Boundary(
        @JvmField val delayMin: Int,
        @JvmField val node: String?
    )

    companion object {
        /** 一天最多扫多少分钟（跨夜也只扫一天）。 */
        const val MAX_SCAN_MIN = 1440

        /** 解析时间段文本（一行一个“开始分钟-结束分钟|节点名”）。 */
        @JvmStatic
        fun parseSlots(text: String?): List<AutoOps.TimeSlot> {
            val out = ArrayList<AutoOps.TimeSlot>()
            if (text.isNullOrBlank()) return out
            for (line in text.split("\n")) {
                val parts = line.split("|")
                if (parts.size != 2) continue
                val range = parts[0].split("-")
                if (range.size != 2) continue
                val start = range[0].trim().toIntOrNull() ?: continue
                val end = range[1].trim().toIntOrNull() ?: continue
                if (start < 0 || start > 1439 || end < 0 || end > 1439) continue
                val node = parts[1].trim()
                if (node.isEmpty()) continue
                out.add(AutoOps.TimeSlot(start, end, node))
            }
            return out
        }

        /** 当前分钟对应的节点（没有匹配的时间段返回 null）。 */
        @JvmStatic
        fun nodeAt(slots: List<AutoOps.TimeSlot>, minute: Int): String? {
            return AutoOps.nodeForMinute(slots, minute)
        }

        /**
         * 下一个切换边界：从 nowMinute（0–1439）往后扫，
         * 找到对应节点第一次变化的那一分钟；扫满一天都没
         * 变化返回 null（不排闹钟）。
         */
        @JvmStatic
        fun nextBoundary(slots: List<AutoOps.TimeSlot>, nowMinute: Int): Boundary? {
            if (slots.isEmpty()) return null
            val cur = AutoOps.nodeForMinute(slots, nowMinute)
            var m = nowMinute
            var scanned = 0
            while (scanned < MAX_SCAN_MIN) {
                m = (m + 1) % 1440
                scanned++
                val n = AutoOps.nodeForMinute(slots, m)
                if (n != cur) return Boundary(scanned, n)
            }
            return null
        }

        /** 下一个边界的触发时间戳（毫秒）；没有边界返回 -1。 */
        @JvmStatic
        fun nextTriggerMs(slots: List<AutoOps.TimeSlot>, nowMinute: Int, nowMs: Long): Long {
            val b = nextBoundary(slots, nowMinute) ?: return -1L
            return nowMs + b.delayMin.toLong() * 60 * 1000L
        }
    }
}
