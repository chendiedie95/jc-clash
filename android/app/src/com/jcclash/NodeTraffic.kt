package com.jcclash

import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.FileInputStream
import java.io.InputStreamReader
import java.io.IOException

/**
 * 按节点看流量（纯逻辑；快照来自核心 /connections，界面在 MainActivity）。
 *
 * 做法：每隔几秒取一次 /connections 快照（ConnectionsClient 解析出
 * 每条连接的出口节点 chains 最后一个 + 累计上行/下行），按连接 id
 * 算增量，累加到对应节点当天；连接消失就清掉它的上次值。
 * 数据只记当天，第二天清零（文件里只留当天，跨天第一次记就清掉旧的）。
 * 直连（DIRECT）与拒绝（REJECT）的流量不记到节点上，单独不展示。
 *
 * 文件 node-traffic-days.txt，一行一天一节点（Tab 分隔，节点名里的
 * Tab/换行写时去掉，避免一行被劈开）：
 *   yyyy-MM-dd\t节点名\t上行字节\t下行字节
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class NodeTraffic private constructor() {

    /** 一条连接的快照（id + 出口节点 + 累计流量）。 */
    class Sample(
        @JvmField val id: String,
        @JvmField val node: String,
        @JvmField val up: Long,
        @JvmField val down: Long
    )

    /** 一个节点今天的用量（界面按 total 倒序排）。 */
    class Row(
        @JvmField val node: String,
        @JvmField val up: Long,
        @JvmField val down: Long
    ) {
        fun total(): Long = up + down
    }

    /** 增量跟踪器：调用方每隔几秒喂一次快照。 */
    class Tracker {
        /** 连接 id → 上次累计 {上行, 下行}。 */
        private val prev = HashMap<String, LongArray>()

        /**
         * 记一次快照：返回本次更新后今天各节点的用量（按总量倒序）。
         * 核心重启导致累计倒退时按当前值当新增量（和 TrafficStats
         * 同一套处理）。快照里没有的连接清掉，避免一直占着。
         */
        @Synchronized
        fun record(dir: File?, samples: List<Sample>, nowMs: Long): List<Row> {
            val day = nodeTrafficDayOf(nowMs)
            val days = nodeTrafficReadDays(dir)
            nodeTrafficPruneToDay(days, day)
            val seen = HashSet<String>()
            for (s in samples) {
                seen.add(s.id)
                val node = nodeTrafficCleanNode(s.node)
                if (node.isEmpty() || node == "DIRECT" || node == "REJECT" ||
                    node == "—" || node == ConfigGen.AUTO_GROUP_NAME
                ) {
                    // 直连/拒绝不记到节点上；“自动选择”是策略组名不是节点
                    prev[s.id] = longArrayOf(s.up, s.down)
                    continue
                }
                val p = prev[s.id]
                val dUp: Long
                val dDown: Long
                if (p == null) {
                    dUp = s.up
                    dDown = s.down
                } else if (s.up >= p[0] && s.down >= p[1]) {
                    dUp = s.up - p[0]
                    dDown = s.down - p[1]
                } else {
                    dUp = s.up
                    dDown = s.down
                }
                prev[s.id] = longArrayOf(s.up, s.down)
                if (dUp > 0 || dDown > 0) {
                    val key = day + "\t" + node
                    val v = days[key]
                    if (v == null) days[key] = longArrayOf(dUp, dDown)
                    else {
                        v[0] += dUp
                        v[1] += dDown
                    }
                }
            }
            prev.keys.retainAll(seen)
            nodeTrafficWriteDays(dir, days)
            return nodeTrafficTodayRows(days, day)
        }

        /** 今天各节点的用量（按总量倒序；没数据返回空列表）。 */
        @Synchronized
        fun today(dir: File?, nowMs: Long): List<Row> {
            val days = nodeTrafficReadDays(dir)
            return nodeTrafficTodayRows(days, nodeTrafficDayOf(nowMs))
        }
    }

    companion object {
        /** 每天一节点的流量文件。 */
        const val FILE = "node-traffic-days.txt"
    }
}

// ---- 文件读写（顶层私有函数，Tracker 与 companion 都能用） ----

private fun nodeTrafficCleanNode(node: String): String {
    return node.replace("\t", "").replace("\n", "").replace("\r", "").trim()
}

private fun nodeTrafficDayOf(nowMs: Long): String {
    return java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        .format(java.util.Date(nowMs))
}

/** 只留当天（第二天第一次记就清零）。 */
private fun nodeTrafficPruneToDay(days: MutableMap<String, LongArray>, day: String) {
    val it = days.keys.iterator()
    while (it.hasNext()) {
        if (!it.next().startsWith(day + "\t")) it.remove()
    }
}

private fun nodeTrafficTodayRows(
    days: Map<String, LongArray>,
    day: String
): List<NodeTraffic.Row> {
    val out = ArrayList<NodeTraffic.Row>()
    for ((key, value) in days) {
        val p = key.split("\t")
        if (p.size != 2 || p[0] != day) continue
        out.add(NodeTraffic.Row(p[1], value[0], value[1]))
    }
    out.sortByDescending { it.total() }
    return out
}

private fun nodeTrafficReadDays(dir: File?): MutableMap<String, LongArray> {
    val days = LinkedHashMap<String, LongArray>()
    try {
        val f = File(dir, NodeTraffic.FILE)
        if (!f.exists()) return days
        BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)).use { br ->
            var line: String?
            while (br.readLine().also { line = it } != null) {
                val p = line!!.split("\t")
                if (p.size != 4) continue
                try {
                    days[p[0] + "\t" + p[1]] = longArrayOf(
                        p[2].trim().toLong(), p[3].trim().toLong()
                    )
                } catch (ignored: NumberFormatException) {
                }
            }
        }
    } catch (ignored: Exception) {
    }
    return days
}

private fun nodeTrafficWriteDays(dir: File?, days: Map<String, LongArray>) {
    try {
        if (dir != null && !dir.exists()) dir.mkdirs()
        val sb = StringBuilder()
        for ((key, value) in days) {
            sb.append(key).append("\t")
                .append(value[0]).append("\t")
                .append(value[1]).append("\n")
        }
        FileOutputStream(File(dir, NodeTraffic.FILE)).use { fos ->
            fos.write(sb.toString().toByteArray(Charsets.UTF_8))
        }
    } catch (ignored: IOException) {
    }
}
