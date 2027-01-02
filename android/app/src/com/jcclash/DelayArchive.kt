package com.jcclash

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 测速结果持久化 30 天（v2.3.4 追加⑨）。
 *
 * 测一次留档，不用反复测：每次测速结果追加写进 delay-archive.txt，
 * 保留 30 天（超期的下次写时清掉）；查缓存时 5 分钟内的结果直接
 * 用（与 PerfKit.DelayCache 的内存缓存联动：内存里没有就查文件，
 * 文件里也没有才真测）。
 *
 * 文件 delay-archive.txt，一行一条（Tab 分隔）：
 *   yyyy-MM-dd HH:mm\t节点名\t毫秒（-1 = 不通）
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class DelayArchive private constructor() {
    companion object {
        /** 存档文件名。 */
        const val FILE = "delay-archive.txt"

        /** 保留天数。 */
        const val RETENTION_DAYS = 30

        /** 缓存有效期（毫秒）：5 分钟内的结果直接用，不重测。 */
        const val CACHE_TTL_MS = 5L * 60 * 1000

        /** 一条存档记录。 */
        class Entry(
            @JvmField val timeMs: Long,
            @JvmField val node: String,
            @JvmField val ms: Int
        )

        private fun dayOf(nowMs: Long): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date(nowMs))
        }

        private fun stampOf(nowMs: Long): String {
            return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                .format(java.util.Date(nowMs))
        }

        /** 记一次测速结果（追加；顺手清掉 30 天前的旧记录）。 */
        @JvmStatic
        fun record(dir: File?, node: String, ms: Int, nowMs: Long) {
            if (dir == null) return
            try {
                val entries = readAll(dir)
                val cutoff = nowMs - RETENTION_DAYS.toLong() * 24 * 3600 * 1000
                val kept = entries.filter { it.timeMs >= cutoff }.toMutableList()
                kept.add(Entry(nowMs, node.replace("\t", "").replace("\n", ""), ms))
                writeAll(dir, kept)
            } catch (ignored: Exception) {
            }
        }

        /**
         * 批量记测速结果（v2.7.2）：一次读文件、一次写文件。原来
         * record() 每次都全文件读 + 全文件写，测速收尾 N 个节点就
         * 是 N 次全文件重写；测速收尾改走这里，单节点调用仍走 record()。
         */
        @JvmStatic
        fun recordAll(dir: File?, results: List<Pair<String, Int>>, nowMs: Long) {
            if (dir == null) return
            try {
                val entries = readAll(dir)
                val cutoff = nowMs - RETENTION_DAYS.toLong() * 24 * 3600 * 1000
                val kept = entries.filter { it.timeMs >= cutoff }.toMutableList()
                for ((node, ms) in results) {
                    kept.add(Entry(nowMs, node.replace("\t", "").replace("\n", ""), ms))
                }
                writeAll(dir, kept)
            } catch (ignored: Exception) {
            }
        }

        /** 查缓存：该节点最近一次结果在有效期内就返回毫秒数，否则 null。 */
        @JvmStatic
        fun cached(dir: File?, node: String, nowMs: Long): Int? {
            return cached(dir, node, nowMs, CACHE_TTL_MS)
        }

        @JvmStatic
        fun cached(dir: File?, node: String, nowMs: Long, ttlMs: Long): Int? {
            val entries = readAll(dir)
            var best: Entry? = null
            for (e in entries) {
                if (e.node != node) continue
                if (nowMs - e.timeMs > ttlMs) continue
                if (best == null || e.timeMs > best.timeMs) best = e
            }
            return best?.ms
        }

        /** 该节点最近 30 天的记录（按时间升序，画走势/统计用）。 */
        @JvmStatic
        fun history(dir: File?, node: String, nowMs: Long): List<Entry> {
            val cutoff = nowMs - RETENTION_DAYS.toLong() * 24 * 3600 * 1000
            return readAll(dir).filter { it.node == node && it.timeMs >= cutoff }
                .sortedBy { it.timeMs }
        }

        /** 存档里一共有多少条（超 30 天的下次写时清）。 */
        @JvmStatic
        fun count(dir: File?): Int = readAll(dir).size

        /**
         * v2.9.0：订阅刷新改了节点名时，把存档里旧名下的记录改成新名，
         * 测速历史不断链。只改 renamed 里列出的旧名；同名换节点的
         * （指纹变了）调用方不列进来，旧记录留在旧名下、不串到新节点。
         */
        @JvmStatic
        fun rename(dir: File?, renamed: Map<String, String>): Int {
            if (dir == null || renamed.isEmpty()) return 0
            return try {
                val entries = readAll(dir)
                var changed = 0
                val out = entries.map {
                    val nn = renamed[it.node]
                    if (nn != null) {
                        changed++
                        Entry(it.timeMs, nn, it.ms)
                    } else it
                }
                if (changed > 0) writeAll(dir, out)
                changed
            } catch (ignored: Exception) {
                0
            }
        }

        private fun readAll(dir: File?): List<Entry> {
            val out = ArrayList<Entry>()
            try {
                if (dir == null) return out
                val f = File(dir, FILE)
                if (!f.exists()) return out
                BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)).use { br ->
                    var line: String?
                    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                    while (br.readLine().also { line = it } != null) {
                        val p = line!!.split("\t")
                        if (p.size != 3) continue
                        try {
                            val t = fmt.parse(p[0])?.time ?: continue
                            out.add(Entry(t, p[1], p[2].trim().toInt()))
                        } catch (ignored: Exception) {
                        }
                    }
                }
            } catch (ignored: Exception) {
            }
            return out
        }

        private fun writeAll(dir: File?, entries: List<Entry>) {
            try {
                if (dir == null) return
                if (!dir.exists()) dir.mkdirs()
                val sb = StringBuilder()
                for (e in entries) {
                    sb.append(stampOf(e.timeMs)).append("\t")
                        .append(e.node).append("\t").append(e.ms).append("\n")
                }
                FileOutputStream(File(dir, FILE)).use { fos ->
                    fos.write(sb.toString().toByteArray(Charsets.UTF_8))
                }
            } catch (ignored: IOException) {
            }
        }
    }
}
