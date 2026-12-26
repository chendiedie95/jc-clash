package com.jcclash

/**
 * JVM 单测：断线自动切备。
 * 覆盖：连续失败两次触发、成功清零、挑下一个（延迟最低优先、
 * 没测过的次之、全不通不切）、当前节点与“自动选择”不参与、
 * 被切走的节点记下来。
 */
object AutoFailoverTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testTrigger()
        testPickNext()
        testOriginal()
        println("TOTAL PASSED: $passed")
    }

    private fun testTrigger() {
        val t = AutoFailover.Tracker()
        check(!t.record(false), "切备：失败 1 次不触发")
        check(t.record(false), "切备：连续失败 2 次触发")
        check(t.consecutiveFails == 2, "切备：计数记到 2")
        val t2 = AutoFailover.Tracker()
        check(!t2.record(false), "切备：失败 1 次不触发（2）")
        check(!t2.record(true), "切备：中间成功一次清零，不触发")
        check(!t2.record(false), "切备：清零后失败 1 次不触发")
        check(t2.record(false), "切备：清零后连续失败 2 次再触发")
    }

    private fun testPickNext() {
        val cands = listOf(
            AutoFailover.Candidate("当前节点", 50),
            AutoFailover.Candidate("快节点", 80),
            AutoFailover.Candidate("慢节点", 300),
            AutoFailover.Candidate("不通节点", -1),
            AutoFailover.Candidate("没测过", null),
            AutoFailover.Candidate(ConfigGen.AUTO_GROUP_NAME, 10)
        )
        check(
            AutoFailover.pickNext("当前节点", cands) == "快节点",
            "切备：挑测通里延迟最低的"
        )
        check(
            AutoFailover.pickNext("快节点", cands) == "当前节点",
            "切备：排除当前节点后挑剩下延迟最低的"
        )
        val onlyUntested = listOf(
            AutoFailover.Candidate("当前节点", -1),
            AutoFailover.Candidate("不通节点", -1),
            AutoFailover.Candidate("没测过", null)
        )
        check(
            AutoFailover.pickNext("当前节点", onlyUntested) == "没测过",
            "切备：没测通的就挑没测过的"
        )
        val allDead = listOf(
            AutoFailover.Candidate("当前节点", -1),
            AutoFailover.Candidate("不通节点", -1)
        )
        check(
            AutoFailover.pickNext("当前节点", allDead) == null,
            "切备：全不通就不切"
        )
        val onlyAuto = listOf(
            AutoFailover.Candidate("当前节点", -1),
            AutoFailover.Candidate(ConfigGen.AUTO_GROUP_NAME, 10)
        )
        check(
            AutoFailover.pickNext("当前节点", onlyAuto) == null,
            "切备：不切到“自动选择”"
        )
    }

    private fun testOriginal() {
        val t = AutoFailover.Tracker()
        t.noteOriginal("手动选的节点")
        check(t.originalNode == "手动选的节点", "切备：被切走的手动节点记下来")
        t.clearOriginal()
        check(t.originalNode == null, "切备：手动再选后清掉记录")
    }
}
