package com.jcclash

import java.io.File

/**
 * JVM 单测：按节点看流量。
 * 覆盖：增量累加、同一连接二次快照只算增量、连接消失不重复算、
 * 直连不记、按总量倒序、第二天清零。
 */
object NodeTrafficTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun tmpDir(): File {
        val d = File(System.getProperty("java.io.tmpdir"), "nttest" + System.nanoTime())
        d.mkdirs()
        return d
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testAccumulate()
        testSortAndDirect()
        testDayRollover()
        println("TOTAL PASSED: $passed")
    }

    private fun testAccumulate() {
        val dir = tmpDir()
        val now = 1780000000000L
        val t = NodeTraffic.Tracker()
        val r1 = t.record(
            dir,
            listOf(
                NodeTraffic.Sample("c1", "节点A", 100, 1000),
                NodeTraffic.Sample("c2", "节点B", 50, 500)
            ),
            now
        )
        check(r1.size == 2, "节点流量：两条连接记到两个节点")
        check(r1[0].node == "节点A" && r1[0].up == 100L && r1[0].down == 1000L, "节点流量：首次快照按全量记")
        // 同一连接流量涨了：只算增量
        val r2 = t.record(
            dir,
            listOf(
                NodeTraffic.Sample("c1", "节点A", 150, 1500),
                NodeTraffic.Sample("c2", "节点B", 50, 500)
            ),
            now + 5000
        )
        val a = r2.first { it.node == "节点A" }
        check(a.up == 150L && a.down == 1500L, "节点流量：二次快照只累加增量")
        // c2 消失：不再算，但之前记的还在
        val r3 = t.record(dir, listOf(NodeTraffic.Sample("c1", "节点A", 150, 1500)), now + 10000)
        val b = r3.first { it.node == "节点B" }
        check(b.up == 50L && b.down == 500L, "节点流量：连接消失后已记的不丢")
        dir.deleteRecursively()
    }

    private fun testSortAndDirect() {
        val dir = tmpDir()
        val now = 1780000000000L
        val t = NodeTraffic.Tracker()
        val rows = t.record(
            dir,
            listOf(
                NodeTraffic.Sample("c1", "小节点", 10, 10),
                NodeTraffic.Sample("c2", "大节点", 100, 900),
                NodeTraffic.Sample("c3", "DIRECT", 9999, 9999),
                NodeTraffic.Sample("c4", "自动选择", 9999, 9999)
            ),
            now
        )
        check(rows.size == 2, "节点流量：直连与策略组名不记")
        check(rows[0].node == "大节点", "节点流量：按总量倒序排")
        check(rows[1].node == "小节点", "节点流量：小用量排后面")
        dir.deleteRecursively()
    }

    private fun testDayRollover() {
        val dir = tmpDir()
        val day1 = 1780000000000L
        val day2 = day1 + 24 * 3600 * 1000L
        val t = NodeTraffic.Tracker()
        t.record(dir, listOf(NodeTraffic.Sample("c1", "节点A", 100, 100)), day1)
        check(t.today(dir, day1).size == 1, "节点流量：当天有数据")
        val rows2 = t.record(dir, listOf(NodeTraffic.Sample("c2", "节点A", 50, 50)), day2)
        check(rows2.size == 1 && rows2[0].up == 50L, "节点流量：第二天只记当天（清零）")
        check(t.today(dir, day1).isEmpty(), "节点流量：昨天的数第二天读不到")
        dir.deleteRecursively()
    }
}
