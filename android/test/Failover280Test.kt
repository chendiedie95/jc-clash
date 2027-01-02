package com.jcclash

/**
 * JVM 单测：v2.8.0 确认式故障转移。
 * 覆盖：双目标双轮（两轮都失败才触发、任一通了清零、探针没结论不计数）、
 * 冷却窗口、切换后验证（新节点不通算死）、事件记录与 JSON 往返、可撤销标记。
 * 老 record() 行为由 AutoFailoverTest 覆盖，这里只补一处回归。
 */
object Failover280Test {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testProbeRound()
        testRecordRound()
        testCooldown()
        testNewNodeDead()
        testFailoverLog()
        testOldRecord()
        println("TOTAL PASSED: $passed")
    }

    private fun testProbeRound() {
        check(
            AutoFailover.ProbeRound(false, false).failed(),
            "双目标：两个都失败才算一轮失败"
        )
        check(
            !AutoFailover.ProbeRound(true, false).failed(),
            "双目标：Google 通了就不算失败"
        )
        check(
            !AutoFailover.ProbeRound(false, true).failed(),
            "双目标：Cloudflare 通了就不算失败"
        )
        check(
            !AutoFailover.ProbeRound(null, null).failed(),
            "双目标：都没探到不算失败"
        )
        check(
            AutoFailover.ProbeRound(true, false).alive(),
            "双目标：任一通了就是活的"
        )
        check(
            !AutoFailover.ProbeRound(null, false).alive(),
            "双目标：一个未知一个失败不算活"
        )
    }

    private fun testRecordRound() {
        val t = AutoFailover.Tracker()
        val now = 1_000_000L
        check(!t.recordRound(false, false, now), "双轮：失败 1 轮不触发")
        check(t.failedRounds == 1, "双轮：失败轮数记到 1")
        check(t.recordRound(false, false, now + 1000), "双轮：连续失败 2 轮触发")
        check(t.failedRounds == 0, "双轮：触发后轮数清零")
        // 中间通一次清零。
        val t2 = AutoFailover.Tracker()
        check(!t2.recordRound(false, false, now), "双轮：失败 1 轮不触发（2）")
        check(!t2.recordRound(true, false, now + 1000), "双轮：中间通一次清零，不触发")
        check(t2.failedRounds == 0, "双轮：通一次后轮数清零")
        check(!t2.recordRound(false, false, now + 2000), "双轮：清零后失败 1 轮不触发")
        check(t2.recordRound(false, false, now + 3000), "双轮：清零后连续失败 2 轮再触发")
        // 探针没结论不计数。
        val t3 = AutoFailover.Tracker()
        check(!t3.recordRound(null, null, now), "双轮：探针没结论不计数")
        check(t3.failedRounds == 0, "双轮：没结论轮数仍是 0")
        check(!t3.recordRound(null, false, now), "双轮：一个未知一个失败不计数")
        check(t3.failedRounds == 0, "双轮：半未知轮数仍是 0")
    }

    private fun testCooldown() {
        val t = AutoFailover.Tracker()
        val now = 10_000_000L
        t.noteSwitch(now)
        check(!t.canTrigger(now + 60 * 1000), "冷却：切备后 1 分钟内不能再触发")
        check(!t.canTrigger(now + AutoFailover.COOLDOWN_MS - 1000), "冷却：窗口内最后一秒仍不能触发")
        check(t.canTrigger(now + AutoFailover.COOLDOWN_MS), "冷却：窗口过了能再触发")
        check(t.canTrigger(now + AutoFailover.COOLDOWN_MS + 1000), "冷却：窗口过后能触发")
        // 冷却期内就算两轮失败也不触发。
        val t2 = AutoFailover.Tracker()
        t2.noteSwitch(now)
        check(!t2.recordRound(false, false, now + 1000), "冷却：窗口内失败 1 轮不触发")
        check(!t2.recordRound(false, false, now + 2000), "冷却：窗口内失败 2 轮也不触发")
        // 窗口过后重新计数能触发。
        check(!t2.recordRound(false, false, now + AutoFailover.COOLDOWN_MS), "冷却：窗口过后失败 1 轮不触发")
        check(t2.recordRound(false, false, now + AutoFailover.COOLDOWN_MS + 1000), "冷却：窗口过后连续失败 2 轮触发")
    }

    private fun testNewNodeDead() {
        check(
            AutoFailover.newNodeDead(false, false),
            "切换后验证：新节点双目标都失败算死"
        )
        check(
            !AutoFailover.newNodeDead(true, false),
            "切换后验证：新节点任一目标通了算活"
        )
        check(
            !AutoFailover.newNodeDead(null, null),
            "切换后验证：新节点没探到不算死（不误回滚）"
        )
    }

    private fun testFailoverLog() {
        val log = AutoFailover.FailoverLog()
        check(log.size() == 0, "事件：新记录为空")
        log.record(AutoFailover.FailoverEvent(1000L, "节点A", "节点B", "双目标双轮确认失败", false, false))
        log.record(AutoFailover.FailoverEvent(2000L, "节点B", "节点C", "双目标双轮确认失败", true, false))
        check(log.size() == 2, "事件：记了两笔")
        check(log.latest()?.toNode == "节点C", "事件：最新一笔是最后记的")
        check(log.allNewestFirst()[0].timeMs == 2000L, "事件：新→旧排序")
        log.markLatestReverted()
        check(log.latest()?.reverted == true, "事件：标记撤销")
        // JSON 往返。
        val json = log.toJson()
        val back = AutoFailover.FailoverLog.fromJson(json)
        check(back.size() == 2, "事件：JSON 往返条数对得上")
        check(back.latest()?.fromNode == "节点B", "事件：JSON 往返字段对得上")
        check(back.latest()?.rolledBack == true, "事件：JSON 往返回滚标记对得上")
        check(back.latest()?.reverted == true, "事件：JSON 往返撤销标记对得上")
        check(AutoFailover.FailoverLog.fromJson("不是 json").size() == 0, "事件：坏 JSON 返回空记录不崩")
        // 最多 50 条。
        val big = AutoFailover.FailoverLog()
        for (i in 1..55) {
            big.record(AutoFailover.FailoverEvent(i.toLong(), "A", "B", "r", false, false))
        }
        check(big.size() == 50, "事件：最多留 50 条")
        check(big.allNewestFirst()[0].timeMs == 55L, "事件：超了丢最旧的")
    }

    private fun testOldRecord() {
        val t = AutoFailover.Tracker()
        check(!t.record(false), "老路径：失败 1 次不触发")
        check(t.record(false), "老路径：连续失败 2 次触发")
    }
}
