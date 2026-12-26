package com.jcclash

/**
 * JVM 单测：订阅到期 / 流量提醒。
 * 覆盖：userinfo 头解析、到期前 3 天边界、剩余流量 10% 边界、
 * 没有信息不提醒、文案。
 */
object SubReminderTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testParse()
        testExpire()
        testTraffic()
        testText()
        println("TOTAL PASSED: $passed")
    }

    private fun testParse() {
        val info = SubReminder.parseUserinfo(
            "upload=100; download=200; total=1000; expire=1799999999"
        )
        check(info != null, "订阅提醒：userinfo 头解析出来")
        check(info!!.total == 1000L, "订阅提醒：total 解析")
        check(info.used == 300L, "订阅提醒：已用 = upload + download")
        check(info.expireSec == 1799999999L, "订阅提醒：expire 解析")
        val upper = SubReminder.parseUserinfo("Upload=10; TOTAL=500")
        check(upper != null && upper.total == 500L && upper.used == 10L, "订阅提醒：键名大小写不敏感")
        check(SubReminder.parseUserinfo(null) == null, "订阅提醒：没有头不提醒")
        check(SubReminder.parseUserinfo("") == null, "订阅提醒：空头不提醒")
        check(SubReminder.parseUserinfo("foo=bar") == null, "订阅提醒：头里没 total/expire 不提醒")
    }

    private fun testExpire() {
        val now = 1780000000000L
        val day = 24 * 3600 * 1000L
        val in2d = SubReminder.Userinfo(-1, 0, (now + 2 * day) / 1000)
        check(SubReminder.check(in2d, now).expireDue, "订阅提醒：2 天后到期提醒")
        val in3d = SubReminder.Userinfo(-1, 0, (now + 3 * day) / 1000)
        check(SubReminder.check(in3d, now).expireDue, "订阅提醒：正好 3 天到期提醒")
        val in4d = SubReminder.Userinfo(-1, 0, (now + 4 * day) / 1000)
        check(!SubReminder.check(in4d, now).expireDue, "订阅提醒：4 天后到期不提醒")
        val noExpire = SubReminder.Userinfo(1000, 0, -1)
        check(!SubReminder.check(noExpire, now).expireDue, "订阅提醒：没有到期日不提醒到期")
        check(!SubReminder.check(null, now).expireDue, "订阅提醒：没有信息不提醒")
    }

    private fun testTraffic() {
        val now = 1780000000000L
        val low = SubReminder.Userinfo(1000, 950, -1)
        check(SubReminder.check(low, now).trafficDue, "订阅提醒：剩 5% 提醒")
        val edge = SubReminder.Userinfo(1000, 900, -1)
        check(!SubReminder.check(edge, now).trafficDue, "订阅提醒：正好剩 10% 不提醒")
        val ok = SubReminder.Userinfo(1000, 500, -1)
        check(!SubReminder.check(ok, now).trafficDue, "订阅提醒：剩一半不提醒")
        val noTotal = SubReminder.Userinfo(-1, 500, -1)
        check(!SubReminder.check(noTotal, now).trafficDue, "订阅提醒：没有总量不提醒流量")
    }

    private fun testText() {
        check(SubReminder.expireText(0) == "已到期", "订阅提醒：已到期文案")
        check(SubReminder.expireText(2 * 24 * 3600 * 1000L) == "还有 2 天到期", "订阅提醒：到期天数文案")
        check(
            SubReminder.trafficText(0.05) == "剩余流量不足 10%（还剩 5%）",
            "订阅提醒：流量文案"
        )
    }
}
