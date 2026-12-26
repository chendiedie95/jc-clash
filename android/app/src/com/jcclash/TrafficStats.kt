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
 * 流量统计：今日 / 本月用了多少，分开记两笔——
 * “代理转发的流量”（核心的 getTotalTraffic()，自核心启动以来的累计）
 * 和“App 自己用的流量”（系统按 UID 计的本 App 全部联网，减去代理
 * 转发的部分；系统计数含包头，比核心计数略大，少量差异正常，
 * 突然多出一大截才需要留意）。
 *
 * 每次取数算增量累加到当天；核心重启导致累计清零时，把当前值直接
 * 当作新增量（不会多算，也不会丢太多）。系统 UID 计数在手机重启后
 * 清零，同样按“当前值就是新增量”处理。
 * 历史只存本机文件（traffic-days.txt / traffic-days-own.txt，
 * 一行一天），最多保留 90 天，不上传、不联网。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 由 TrafficStats.java 迁移而来：类名、包名、公开接口不变。
 */
class TrafficStats private constructor() {

    companion object {
        /** 每天一行：yyyy-MM-dd,上行字节,下行字节。 */
        const val DAYS_FILE = "traffic-days.txt"

        /** 上次取到的核心累计值：上行,下行。 */
        const val LAST_FILE = "traffic-last.txt"

        /** App 自身流量的每天一行（与 DAYS_FILE 同格式）。 */
        const val DAYS_OWN_FILE = "traffic-days-own.txt"

        /** 上次取到的系统 UID 累计值：上行,下行。 */
        const val LAST_UID_FILE = "traffic-last-uid.txt"

        /** 历史最多保留天数。 */
        const val KEEP_DAYS = 90

        /**
         * 记一次数（调用方每隔几秒调一次，传核心的累计总量）。
         * 线程安全（方法级同步）。
         */
        @JvmStatic
        @Synchronized
        fun record(dir: File?, upTotal: Long, downTotal: Long, nowMs: Long) {
            try {
                if (dir != null && !dir.exists()) dir.mkdirs()
                recordSeries(dir, DAYS_FILE, LAST_FILE, upTotal, downTotal, nowMs)
            } catch (ignored: Exception) {
                // 统计失败不能影响代理本身
            }
        }

        /**
         * 记一次分开的数：核心累计 + 系统 UID 累计（同一时刻取的）。
         * App 自身 = UID 增量 − 核心增量（小于 0 按 0 算）。
         * uidUp/uidDown 为负表示系统取不到 UID 流量（部分机型），此时只记核心。
         * 返回本次核心增量 {上行, 下行}。
         */
        @JvmStatic
        @Synchronized
        fun recordSplit(
            dir: File?,
            coreUp: Long, coreDown: Long,
            uidUp: Long, uidDown: Long, nowMs: Long
        ): LongArray {
            try {
                if (dir != null && !dir.exists()) dir.mkdirs()
                val coreDelta = recordSeries(dir, DAYS_FILE, LAST_FILE, coreUp, coreDown, nowMs)
                if (uidUp < 0 || uidDown < 0) return coreDelta
                val uidLast = readLast(dir, LAST_UID_FILE)
                val uidDelta = computeDelta(uidLast, uidUp, uidDown)
                writeLast(dir, LAST_UID_FILE, uidUp, uidDown)
                val ownUp = maxOf(0, uidDelta[0] - coreDelta[0])
                val ownDown = maxOf(0, uidDelta[1] - coreDelta[1])
                if (ownUp > 0 || ownDown > 0) {
                    addToDay(dir, DAYS_OWN_FILE, dayOf(nowMs), ownUp, ownDown)
                }
                return coreDelta
            } catch (ignored: Exception) {
                return longArrayOf(0, 0)
            }
        }

        /** 今天代理转发了多少：返回 {上行字节, 下行字节}。 */
        @JvmStatic
        @Synchronized
        fun today(dir: File?, nowMs: Long): LongArray {
            return todayIn(dir, DAYS_FILE, nowMs)
        }

        /** 今天 App 自己用了多少：返回 {上行字节, 下行字节}。 */
        @JvmStatic
        @Synchronized
        fun todayOwn(dir: File?, nowMs: Long): LongArray {
            return todayIn(dir, DAYS_OWN_FILE, nowMs)
        }

        /** 本月代理转发了多少：返回 {上行字节, 下行字节}。 */
        @JvmStatic
        @Synchronized
        fun month(dir: File?, nowMs: Long): LongArray {
            return monthIn(dir, DAYS_FILE, nowMs)
        }

        /** 本月 App 自己用了多少：返回 {上行字节, 下行字节}。 */
        @JvmStatic
        @Synchronized
        fun monthOwn(dir: File?, nowMs: Long): LongArray {
            return monthIn(dir, DAYS_OWN_FILE, nowMs)
        }

        /**
         * 每天的流量（流量日历用）：日期 → {上行字节, 下行字节}，
         * 按日期升序；最多 90 天（文件本身只留 90 天）。
         */
        @JvmStatic
        @Synchronized
        fun days(dir: File?): Map<String, LongArray> {
            val days = readDays(dir, DAYS_FILE)
            val sorted = LinkedHashMap<String, LongArray>()
            for (k in days.keys.sorted()) sorted[k] = days[k]!!
            return sorted
        }

        /** 字节数格式化成中文可读形式：1.2 GB / 345 MB / 12 KB / 100 B。 */
        @JvmStatic
        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            if (bytes < 1024L * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            if (bytes < 1024L * 1024 * 1024) {
                return String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
            }
            return String.format(Locale.US, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0)
        }

        /** 上行+下行合计的格式化。 */
        @JvmStatic
        fun formatTotal(up: Long, down: Long): String {
            return "↑ " + formatBytes(up) + " ↓ " + formatBytes(down)
        }

        // ---- 内部：增量计算 ----

        /** 本次增量：没记过按全量算；累计倒退了（核心/系统重启）按当前值算。 */
        private fun computeDelta(last: LongArray?, upTotal: Long, downTotal: Long): LongArray {
            if (last == null) return longArrayOf(upTotal, downTotal)
            if (upTotal >= last[0] && downTotal >= last[1]) {
                return longArrayOf(upTotal - last[0], downTotal - last[1])
            }
            return longArrayOf(upTotal, downTotal)
        }

        /** 记一个 series，返回本次增量。 */
        @Throws(IOException::class)
        private fun recordSeries(
            dir: File?, daysFile: String, lastFile: String,
            upTotal: Long, downTotal: Long, nowMs: Long
        ): LongArray {
            val last = readLast(dir, lastFile)
            val delta = computeDelta(last, upTotal, downTotal)
            if (delta[0] > 0 || delta[1] > 0) {
                addToDay(dir, daysFile, dayOf(nowMs), delta[0], delta[1])
            }
            writeLast(dir, lastFile, upTotal, downTotal)
            return delta
        }

        private fun todayIn(dir: File?, daysFile: String, nowMs: Long): LongArray {
            // v2.3.5：主界面每秒读一次今天流量，原来每次都读盘解析；
            // 现在按“文件最后修改时间”缓存一天的结果，文件没变直接返回
            // 缓存（record 写文件会改 mtime，缓存自然失效，显示最多晚 1 秒）。
            val day = dayOf(nowMs)
            try {
                if (dir != null) {
                    val f = File(dir, daysFile)
                    if (f.exists() && todayCacheDir == dir.absolutePath &&
                        todayCacheFile == daysFile && todayCacheDay == day &&
                        todayCacheMtime == f.lastModified()
                    ) {
                        return longArrayOf(todayCacheValue[0], todayCacheValue[1])
                    }
                    val v = todayInUncached(dir, daysFile, nowMs)
                    todayCacheDir = dir.absolutePath
                    todayCacheFile = daysFile
                    todayCacheDay = day
                    todayCacheMtime = f.lastModified()
                    todayCacheValue = v
                    return v
                }
            } catch (ignored: Exception) {
            }
            return todayInUncached(dir, daysFile, nowMs)
        }

        // todayIn 的缓存字段（只在 todayIn 里用，方法级同步保护）。
        private var todayCacheDir: String? = null
        private var todayCacheFile: String? = null
        private var todayCacheDay: String? = null
        private var todayCacheMtime: Long = -1
        private var todayCacheValue: LongArray = longArrayOf(0, 0)

        private fun todayInUncached(dir: File?, daysFile: String, nowMs: Long): LongArray {
            val days = readDays(dir, daysFile)
            val v = days[dayOf(nowMs)]
            return if (v == null) longArrayOf(0, 0) else longArrayOf(v[0], v[1])
        }

        private fun monthIn(dir: File?, daysFile: String, nowMs: Long): LongArray {
            val prefix = SimpleDateFormat("yyyy-MM", Locale.US).format(Date(nowMs))
            var up = 0L
            var down = 0L
            for ((key, value) in readDays(dir, daysFile)) {
                if (key.startsWith(prefix)) {
                    up += value[0]
                    down += value[1]
                }
            }
            return longArrayOf(up, down)
        }

        // ---- 内部：文件读写 ----

        private fun dayOf(nowMs: Long): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
        }

        private fun readLast(dir: File?, lastFile: String): LongArray? {
            try {
                val f = File(dir, lastFile)
                if (!f.exists()) return null
                BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)).use { br ->
                    val line = br.readLine() ?: return null
                    val p = line.split(",")
                    if (p.size < 2) return null
                    return longArrayOf(p[0].trim().toLong(), p[1].trim().toLong())
                }
            } catch (e: Exception) {
                return null
            }
        }

        @Throws(IOException::class)
        private fun writeLast(dir: File?, lastFile: String, up: Long, down: Long) {
            writeFile(File(dir, lastFile), "$up,$down\n")
        }

        @Throws(IOException::class)
        private fun addToDay(
            dir: File?, daysFile: String, day: String,
            upDelta: Long, downDelta: Long
        ) {
            val days = readDays(dir, daysFile)
            val v = days[day]
            if (v == null) {
                days[day] = longArrayOf(upDelta, downDelta)
            } else {
                v[0] += upDelta
                v[1] += downDelta
            }
            prune(days)
            val sb = StringBuilder()
            for ((key, value) in days) {
                sb.append(key).append(",")
                    .append(value[0]).append(",")
                    .append(value[1]).append("\n")
            }
            writeFile(File(dir, daysFile), sb.toString())
        }

        /** 只保留最近 90 天（按日期字符串比较，yyyy-MM-dd 可直接比大小）。 */
        private fun prune(days: MutableMap<String, LongArray>) {
            if (days.size <= KEEP_DAYS) return
            val keys = ArrayList(days.keys)
            keys.sort()
            for (i in 0 until keys.size - KEEP_DAYS) {
                days.remove(keys[i])
            }
        }

        private fun readDays(dir: File?, daysFile: String): MutableMap<String, LongArray> {
            val days = LinkedHashMap<String, LongArray>()
            try {
                val f = File(dir, daysFile)
                if (!f.exists()) return days
                BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        val p = line!!.split(",")
                        if (p.size < 3) continue
                        try {
                            days[p[0].trim()] = longArrayOf(
                                p[1].trim().toLong(), p[2].trim().toLong()
                            )
                        } catch (ignored: NumberFormatException) {
                        }
                    }
                }
            } catch (ignored: Exception) {
            }
            return days
        }

        @Throws(IOException::class)
        private fun writeFile(f: File, content: String) {
            FileOutputStream(f).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
            }
        }
    }
}
