package com.jcclash

import java.io.File

/**
 * JVM 单测：节点稳定性记录。
 * 覆盖：可用率计算、7 天内没测过不显示、7 天窗口外的不算、
 * 30 天外的数据被清掉。
 */
object NodeStabilityTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun tmpDir(): File {
        val d = File(System.getProperty("java.io.tmpdir"), "nstest" + System.nanoTime())
        d.mkdirs()
        return d
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testAvailability()
        testWindow()
        testPrune()
        testBatchPerf()
        println("TOTAL PASSED: $passed")
    }

    private fun testAvailability() {
        val dir = tmpDir()
        val now = 1780000000000L
        check(NodeStability.availability(dir, "节点A", now) == null, "稳定性：没测过不显示")
        check(NodeStability.text(null) == null, "稳定性：没数据文案为空")
        NodeStability.record(dir, "节点A", true, now)
        NodeStability.record(dir, "节点A", true, now)
        NodeStability.record(dir, "节点A", false, now)
        NodeStability.record(dir, "节点A", true, now)
        check(NodeStability.availability(dir, "节点A", now) == 75, "稳定性：3 通 1 不通 = 75%")
        check(
            NodeStability.text(75) == "近 7 天可用率 75%",
            "稳定性：卡片文案"
        )
        check(NodeStability.availability(dir, "节点B", now) == null, "稳定性：别的节点没测过不显示")
        dir.deleteRecursively()
    }

    private fun testWindow() {
        val dir = tmpDir()
        val now = 1780000000000L
        val day = 24 * 3600 * 1000L
        // 8 天前的不通不算：近 7 天只有今天 1 次通 = 100%
        NodeStability.record(dir, "节点A", false, now - 8 * day)
        NodeStability.record(dir, "节点A", true, now)
        check(NodeStability.availability(dir, "节点A", now) == 100, "稳定性：8 天前的记录不进 7 天窗口")
        // 只有 8 天前的记录：7 天内没测过，不显示
        val dir2 = tmpDir()
        NodeStability.record(dir2, "节点A", true, now - 8 * day)
        check(NodeStability.availability(dir2, "节点A", now) == null, "稳定性：只有 8 天前的记录也不显示")
        dir.deleteRecursively()
        dir2.deleteRecursively()
    }

    private fun testPrune() {
        val dir = tmpDir()
        val now = 1780000000000L
        val day = 24 * 3600 * 1000L
        NodeStability.record(dir, "节点A", true, now - 31 * day)
        NodeStability.record(dir, "节点A", true, now - 29 * day)
        NodeStability.record(dir, "节点A", false, now)
        val lines = File(dir, NodeStability.FILE).readLines()
        check(lines.size == 2, "稳定性：31 天外的数据被清掉，只留 30 天内")
        check(NodeStability.availability(dir, "节点A", now) == 0, "稳定性：29 天前的不进窗口，今天不通 = 0%")
        dir.deleteRecursively()
    }

    /**
     * 2.7.1 批量可用率对照（200 节点 × 7 天 = 1400 行记录）：
     * 逐节点调 availability()（老办法，每节点全文件重读一次）
     * vs 一次 availabilityMap()（新办法，一次读盘）。
     * 断言两者结果一致，并打印耗时（JVM 沙箱数，仅作同机对照；
     * 真机上读盘更慢，差距只会更大）。
     */
    private fun testBatchPerf() {
        val dir = tmpDir()
        val now = 1780000000000L
        val day = 24 * 3600 * 1000L
        val names = (0 until 200).map { "节点$it" }
        val sb = StringBuilder()
        for (d in 0 until 7) {
            val date = java.text.SimpleDateFormat(
                "yyyy-MM-dd", java.util.Locale.US
            ).format(java.util.Date(now - d * day))
            for ((i, n) in names.withIndex()) {
                sb.append(date).append("\t").append(n).append("\t")
                    .append(if ((i + d) % 4 == 0) "0" else "1").append("\n")
            }
        }
        File(dir, NodeStability.FILE).writeText(sb.toString(), Charsets.UTF_8)

        // 老办法（实测模拟）：逐节点算，每节点一次全文件读盘 + 一趟扫描——
        // 这就是改前 availability() 的实现（读盘 + 按节点过滤），
        // 这里直接复现它的工作量，避免调已被改过的 availability()。
        // 窗口起点与 NodeStability 内部算法一致：now 往前 6 天那天的日期。
        val cutoff = java.text.SimpleDateFormat(
            "yyyy-MM-dd", java.util.Locale.US
        ).format(java.util.Date(now - 6 * day))
        val t0 = System.nanoTime()
        val oldResults = HashMap<String, Int?>()
        for (n in names) {
            var total = 0
            var ok = 0
            for (l in File(dir, NodeStability.FILE).readLines()) {
                val p = l.split("\t")
                if (p.size != 3) continue
                if (p[0] < cutoff) continue
                if (p[1] != n) continue
                total++
                if (p[2] == "1") ok++
            }
            oldResults[n] = if (total == 0) null else ok * 100 / total
        }
        val oldMs = (System.nanoTime() - t0) / 1_000_000.0
        // 新办法：一次批量算。
        val t1 = System.nanoTime()
        val newMap = NodeStability.availabilityMap(dir, now)
        val newMs = (System.nanoTime() - t1) / 1_000_000.0
        for (n in names) {
            check(newMap[n] == oldResults[n], "稳定性批量：节点 $n 结果与逐节点一致")
        }
        // availability() 现委托给 availabilityMap，抽查 3 个节点即可。
        for (n in listOf(names[0], names[1], names[199])) {
            check(
                NodeStability.availability(dir, n, now) == oldResults[n],
                "稳定性批量：availability() 委托结果一致"
            )
        }
        check(newMap.size == 200, "稳定性批量：200 个节点全在 map 里")
        println(
            "PERF: availability 200 节点：逐节点=${"%.1f".format(oldMs)}ms，" +
                "批量=${"%.1f".format(newMs)}ms，" +
                "加速=${"%.1f".format(if (newMs > 0) oldMs / newMs else 0.0)}x"
        )
        dir.deleteRecursively()
    }
}
