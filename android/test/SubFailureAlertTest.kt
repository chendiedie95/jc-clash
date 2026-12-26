package com.jcclash

/**
 * JVM 单测：订阅拉取失败提醒。
 * 覆盖：失败原因分类、一天同一订阅最多报一次、隔天重新提醒、
 * 旧日期标记被清掉、订阅 key。
 */
object SubFailureAlertTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testReason()
        testOncePerDay()
        testSubKey()
        println("TOTAL PASSED: $passed")
    }

    private fun testReason() {
        check(
            SubFailureAlert.reasonFor("订阅服务器返回 401") == "账号密码不对（401）",
            "失败提醒：401 归类"
        )
        check(
            SubFailureAlert.reasonFor("订阅服务器返回 403") == "没有权限（403）",
            "失败提醒：403 归类"
        )
        check(
            SubFailureAlert.reasonFor("订阅服务器返回 404") == "订阅不存在（404）",
            "失败提醒：404 归类"
        )
        check(
            SubFailureAlert.reasonFor("UnknownHostException: xxx") == "域名解析失败（网络不通）",
            "失败提醒：域名解析失败归类"
        )
        check(
            SubFailureAlert.reasonFor("SocketTimeoutException: timeout") == "连接超时",
            "失败提醒：超时归类"
        )
        check(
            SubFailureAlert.reasonFor("订阅里没有可用节点") == "订阅里没有可用节点",
            "失败提醒：空订阅归类"
        )
        check(
            SubFailureAlert.reasonFor("订阅解析失败") == "订阅解析失败",
            "失败提醒：解析失败归类"
        )
        check(
            SubFailureAlert.reasonFor(null) == "拉取失败",
            "失败提醒：空信息兜底"
        )
        check(
            SubFailureAlert.reasonFor("奇怪的错误").startsWith("拉取失败："),
            "失败提醒：认不出来的原样兜底"
        )
    }

    private fun testOncePerDay() {
        val today = "2026-12-21"
        val tomorrow = "2026-12-22"
        val notified = HashSet<String>()
        check(
            SubFailureAlert.shouldNotify(notified, "云悠订阅", today),
            "失败提醒：今天第一次该报"
        )
        notified.add(SubFailureAlert.notifyKey("云悠订阅", today))
        check(
            !SubFailureAlert.shouldNotify(notified, "云悠订阅", today),
            "失败提醒：今天同一订阅只报一次"
        )
        check(
            SubFailureAlert.shouldNotify(notified, "圣何塞订阅", today),
            "失败提醒：别的订阅不受影响"
        )
        check(
            SubFailureAlert.shouldNotify(notified, "云悠订阅", tomorrow),
            "失败提醒：隔天重新提醒"
        )
        val pruned = SubFailureAlert.prune(notified, tomorrow)
        check(pruned.isEmpty(), "失败提醒：旧日期标记被清掉")
        val pruned2 = SubFailureAlert.prune(
            setOf(
                SubFailureAlert.notifyKey("云悠订阅", today),
                SubFailureAlert.notifyKey("云悠订阅", tomorrow)
            ),
            tomorrow
        )
        check(
            pruned2.size == 1 && pruned2.contains(SubFailureAlert.notifyKey("云悠订阅", tomorrow)),
            "失败提醒：只留今天的标记"
        )
    }

    private fun testSubKey() {
        check(
            SubFailureAlert.subKey("云悠订阅", "https://example.com/sub") == "云悠订阅",
            "失败提醒：有名字用名字"
        )
        check(
            SubFailureAlert.subKey(null, "https://sub.example.com/abc") == "sub.example.com",
            "失败提醒：没名字用链接 host"
        )
        check(
            SubFailureAlert.dayOf(1780000000000L).length == 10,
            "失败提醒：日期格式 yyyy-MM-dd"
        )
    }
}
