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
}
