package com.jcclash

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 历史与报告（v2.3.4，纯逻辑）：
 * - 节点延迟走势图：近 7 天每天平均延迟曲线（复用 NodeStability 的记法，
 *   延迟数据另存 delay-history.txt，一行一条：yyyy-MM-dd 节点名 毫秒）
 * - 每周节点体检报告：最稳 / 老掉线 + 评分 + 建议，数据留 30 天
 * - 流量月报：月底一份，本月流量、最稳节点等
 * - 分应用流量排行：哪个应用最耗流量（复用 TrafficStats 的分开算口径）：
 *   排行与文本见 HistoryReports.rankApps / rankText，数据来源接系统
 *   UID 统计（PerAppTraffic + PerAppTrafficReader，v2.3.5 已接线，
 *   需要用量访问权限，走系统授权流程，拿不到就明确提示、不编数）。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class HistoryReports private constructor() {

    /** 一份周报行：节点名、评分、等级、建议；调用方按评分排序展示。 */
    class ReportRow(val node: String, val score: Int, val grade: String, val advice: String)

    companion object {
        // ---- 延迟走势 ----
        const val DELAY_FILE = "delay-history.txt"
        const val KEEP_DAYS = 30
        const val WINDOW_DAYS = 7
        private val BARS = charArrayOf('▁', '▂', '▃', '▄', '▅', '▆', '▇', '█')

        @JvmStatic
        fun recordDelay(dir: File?, node: String, ms: Int, nowMs: Long) {
            try {
                if (dir != null && !dir.exists()) dir.mkdirs()
                val day = dayOf(nowMs)
                val cutoff = dayOf(nowMs - (KEEP_DAYS - 1).toLong() * 24 * 3600 * 1000)
                val lines = readLines(dir, DELAY_FILE)
                val kept = ArrayList<String>()
                for (l in lines) {
                    val p = l.split("\t")
                    if (p.size == 3 && p[0] >= cutoff) kept.add(l)
                }
                kept.add(day + "\t" + node.replace("\t", " ") + "\t" + ms)
                writeLines(dir, DELAY_FILE, kept)
            } catch (ignored: Exception) {
            }
        }

        /** 近 7 天每天的平均延迟（ms），没测过的那天是 null；按日期升序。 */
        @JvmStatic
        fun dailyAvg(dir: File?, node: String, nowMs: Long): List<Pair<String, Int?>> {
            val out = ArrayList<Pair<String, Int?>>()
            val sums = HashMap<String, MutableList<Int>>()
            for (l in readLines(dir, DELAY_FILE)) {
                val p = l.split("\t")
                if (p.size == 3 && p[1] == node) {
                    val ms = p[2].toIntOrNull() ?: continue
                    if (ms < 0) continue
                    sums.getOrPut(p[0]) { ArrayList() }.add(ms)
                }
            }
            for (i in WINDOW_DAYS - 1 downTo 0) {
                val day = dayOf(nowMs - i.toLong() * 24 * 3600 * 1000)
                val list = sums[day]
                out.add(Pair(day, if (list.isNullOrEmpty()) null else list.sum() / list.size))
            }
            return out
        }

        /** 迷你走势字符（给界面画曲线/柱状用）：值越大柱越高，null 画空格。 */
        @JvmStatic
        fun sparkline(values: List<Int?>): String {
            val nums = values.filterNotNull()
            if (nums.isEmpty()) return ""
            val max = nums.maxOrNull() ?: 1
            val sb = StringBuilder()
            for (v in values) {
                if (v == null) sb.append(' ')
                else {
                    val idx = if (max <= 0) 0 else (v * (BARS.size - 1) / max)
                    sb.append(BARS[idx])
                }
            }
            return sb.toString()
        }

        // ---- 每周体检报告 ----
        /** 评分：可用率占 70 分，延迟占 30 分（300ms 内满分，1500ms 以上 0 分）。 */
        @JvmStatic
        fun score(availPct: Int?, avgMs: Int?): Int {
            val a = availPct ?: return 0
            val delayScore = when {
                avgMs == null || avgMs < 0 -> 15
                avgMs <= 300 -> 30
                avgMs >= 1500 -> 0
                else -> 30 - (avgMs - 300) * 30 / 1200
            }
            return (a * 70 / 100) + delayScore
        }

        @JvmStatic
        fun grade(score: Int): String = when {
            score >= 90 -> "优秀"
            score >= 75 -> "良好"
            score >= 60 -> "一般"
            else -> "较差"
        }

        @JvmStatic
        fun advice(score: Int, availPct: Int?, avgMs: Int?): String {
            if (availPct != null && availPct < 80) return "这个节点经常掉线，建议换个更稳的节点当主力"
            if (avgMs != null && avgMs > 800) return "延迟偏高，晚高峰可以切到延迟更低的节点"
            if (score >= 90) return "状态很好，继续用就行"
            return "整体可用，偶尔卡顿可以接受"
        }

        /** 一份周报行（见类一级 ReportRow）。 */

        @JvmStatic
        fun buildRow(node: String, availPct: Int?, avgMs: Int?): ReportRow {
            val s = score(availPct, avgMs)
            return ReportRow(node, s, grade(s), advice(s, availPct, avgMs))
        }

        // ---- 流量月报 ----
        /** 月报正文：本月总流量、最忙一天、最稳节点（调用方传入已算好的数）。 */
        @JvmStatic
        fun monthlyText(
            yearMonth: String, totalBytes: Long, busiestDay: String?,
            busiestBytes: Long, bestNode: String?
        ): String {
            val sb = StringBuilder()
            sb.append(yearMonth).append(" 流量月报\n")
            sb.append("本月总流量：").append(TrafficStats.formatBytes(totalBytes)).append("\n")
            if (busiestDay != null) {
                sb.append("用得最多的一天：").append(busiestDay).append("（")
                    .append(TrafficStats.formatBytes(busiestBytes)).append("）\n")
            }
            if (bestNode != null) sb.append("本月最稳节点：").append(bestNode).append("\n")
            return sb.toString()
        }

        /** 从 TrafficStats.days() 的按天数据里算本月总流量与最忙一天。 */
        @JvmStatic
        fun monthSummary(days: Map<String, LongArray>, yearMonth: String): Pair<Long, String?> {
            var total = 0L
            var bestDay: String? = null
            var best = -1L
            for ((day, v) in days) {
                if (!day.startsWith(yearMonth)) continue
                val sum = v[0] + v[1]
                total += sum
                if (sum > best) { best = sum; bestDay = day }
            }
            return Pair(total, bestDay)
        }

        // ---- 分应用流量排行 ----
        /** 按流量从大到小排，取前 limit 名；只排代理转发的量。 */
        @JvmStatic
        fun rankApps(usage: Map<String, Long>, limit: Int): List<Pair<String, Long>> {
            val sorted = usage.entries.sortedByDescending { it.value }
            val out = ArrayList<Pair<String, Long>>()
            for (e in sorted) {
                if (out.size >= limit) break
                if (e.value > 0) out.add(Pair(e.key, e.value))
            }
            return out
        }

        @JvmStatic
        fun rankText(ranked: List<Pair<String, Long>>): String {
            if (ranked.isEmpty()) return "暂无应用流量数据"
            val sb = StringBuilder()
            var i = 1
            for ((pkg, bytes) in ranked) {
                sb.append(i).append(". ").append(pkg).append("：")
                    .append(TrafficStats.formatBytes(bytes)).append("\n")
                i++
            }
            return sb.toString()
        }

        private fun dayOf(nowMs: Long): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
        }

        private fun readLines(dir: File?, file: String): List<String> {
            try {
                if (dir == null) return emptyList()
                val f = File(dir, file)
                if (!f.exists()) return emptyList()
                FileInputStream(f).use { fis ->
                    val bytes = fis.readBytes()
                    val text = String(bytes, Charsets.UTF_8)
                    if (text.isEmpty()) return emptyList()
                    return text.split("\n").filter { it.isNotEmpty() }
                }
            } catch (ignored: Exception) {
                return emptyList()
            }
        }

        private fun writeLines(dir: File?, file: String, lines: List<String>) {
            if (dir == null) return
            val text = lines.joinToString("\n") + if (lines.isEmpty()) "" else "\n"
            FileOutputStream(File(dir, file)).use { fos ->
                fos.write(text.toByteArray(Charsets.UTF_8))
            }
        }
    }
}
