package com.jcclash

import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.LinkedHashMap
import java.util.Locale

/**
 * 节点稳定性记录（纯逻辑；节点卡片上的“近 7 天可用率”用它算）。
 *
 * 测速时顺手记一笔，不单独跑任务：每次测速完把每个节点通不通
 * （delay >= 0 算通）按天记下来。数据只留最近 30 天。
 * 可用率 = 近 7 天里该节点的测速记录中“通”的占比；
 * 7 天内没测过的节点返回 null，界面不显示这行，别瞎写。
 *
 * 文件 node-stability.txt，一行一条测速记录（Tab 分隔）：
 *   yyyy-MM-dd\t节点名\t1（通）/0（不通）
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class NodeStability private constructor() {

    companion object {
        /** 稳定性记录文件。 */
        const val FILE = "node-stability.txt"

        /** 数据最多留几天。 */
        const val KEEP_DAYS = 30

        /** 可用率统计窗口：最近 7 天。 */
        const val WINDOW_DAYS = 7

        /**
         * 记一次测速结果（调用方在每次测速完调一次，每个节点一笔）。
         * 同一天同一节点多笔都留着（可用率按笔数算）。
         */
        @JvmStatic
        @Synchronized
        fun record(dir: File?, node: String, ok: Boolean, nowMs: Long) {
            try {
                if (dir != null && !dir.exists()) dir.mkdirs()
                val day = dayOf(nowMs)
                val cutoff = dayOf(nowMs - (KEEP_DAYS - 1).toLong() * 24 * 3600 * 1000)
                val lines = readLines(dir)
                val kept = ArrayList<String>()
                for (l in lines) {
                    val p = l.split("\t")
                    if (p.size == 3 && p[0] >= cutoff) kept.add(l)
                }
                kept.add(day + "\t" + cleanNode(node) + "\t" + if (ok) "1" else "0")
                writeLines(dir, kept)
            } catch (ignored: Exception) {
            }
        }

        /**
         * 批量记测速结果（v2.7.2）：一次读文件、一次写文件。原来
         * record() 每次都全文件读 + 全文件写，测速收尾 N 个节点就
         * 是 N 次全文件重写（文件越大越慢）；测速收尾改走这里，
         * 单节点调用仍走 record()。
         */
        @JvmStatic
        @Synchronized
        fun recordAll(dir: File?, results: List<Pair<String, Boolean>>, nowMs: Long) {
            try {
                if (dir != null && !dir.exists()) dir.mkdirs()
                val day = dayOf(nowMs)
                val cutoff = dayOf(nowMs - (KEEP_DAYS - 1).toLong() * 24 * 3600 * 1000)
                val lines = readLines(dir)
                val kept = ArrayList<String>()
                for (l in lines) {
                    val p = l.split("\t")
                    if (p.size == 3 && p[0] >= cutoff) kept.add(l)
                }
                for ((node, ok) in results) {
                    kept.add(day + "\t" + cleanNode(node) + "\t" + if (ok) "1" else "0")
                }
                writeLines(dir, kept)
            } catch (ignored: Exception) {
            }
        }

        /** 从一次算好的 availabilityMap 里取某节点的文案（key 先清掉制表符，与 record 一致）。 */
        @JvmStatic
        fun textFromMap(map: Map<String, Int?>, node: String): String? {
            return text(map[cleanNode(node)])
        }

        /**
         * 全部节点的近 7 天可用率（一次读文件，一趟算完）。
         * 2.7.1：原来 applyProxies 里每节点调一次 availability()、
         * 每次都全文件重读一遍（N 个节点 = N 次读盘）；改成批量
         * 一次读盘、按节点汇总。返回的 map 里只有 7 天内有记录的
         * 节点（没测过的不在 map 里，调用方按 null 处理）。
         */
        @JvmStatic
        @Synchronized
        fun availabilityMap(dir: File?, nowMs: Long): Map<String, Int?> {
            val cutoff = dayOf(nowMs - (WINDOW_DAYS - 1).toLong() * 24 * 3600 * 1000)
            val total = LinkedHashMap<String, Int>()
            val ok = LinkedHashMap<String, Int>()
            for (l in readLines(dir)) {
                val p = l.split("\t")
                if (p.size != 3) continue
                if (p[0] < cutoff) continue
                val node = p[1]
                total[node] = (total[node] ?: 0) + 1
                if (p[2] == "1") ok[node] = (ok[node] ?: 0) + 1
            }
            val out = LinkedHashMap<String, Int?>()
            for ((node, t) in total) {
                out[node] = (ok[node] ?: 0) * 100 / t
            }
            return out
        }

        /**
         * 近 7 天可用率（0–100 的整数；7 天内没测过返回 null）。
         * 按记录笔数算：通的笔数 / 总笔数。
         */
        @JvmStatic
        @Synchronized
        fun availability(dir: File?, node: String, nowMs: Long): Int? {
            return availabilityMap(dir, nowMs)[cleanNode(node)]
        }

        /** 卡片上显示的文案；没数据返回 null（不显示这行）。 */
        @JvmStatic
        fun text(rate: Int?): String? {
            return if (rate == null) null else "近 7 天可用率 $rate%"
        }

        private fun cleanNode(node: String): String {
            return node.replace("\t", "").replace("\n", "").replace("\r", "").trim()
        }

        private fun dayOf(nowMs: Long): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
        }

        private fun readLines(dir: File?): List<String> {
            val out = ArrayList<String>()
            try {
                val f = File(dir, FILE)
                if (!f.exists()) return out
                BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        if (!line.isNullOrBlank()) out.add(line!!)
                    }
                }
            } catch (ignored: Exception) {
            }
            return out
        }

        private fun writeLines(dir: File?, lines: List<String>) {
            val sb = StringBuilder()
            for (l in lines) sb.append(l).append("\n")
            FileOutputStream(File(dir, FILE)).use { fos ->
                fos.write(sb.toString().toByteArray(Charsets.UTF_8))
            }
        }
    }
}
