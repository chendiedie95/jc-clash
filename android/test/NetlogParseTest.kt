package com.jcclash

/**
 * JVM 单测：联网记录解析（NetGuard.parseLine / readRecentParsed）。
 * 覆盖全部 9 种类型 + 边界（空行、短行、时间戳不对、无备注、失败/拦截判定）。
 * 不依赖 Android API。
 */
object NetlogParseTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // 测速 TCP（两词类型）
        val tcp = NetGuard.parseLine("2026-12-31 22:13:19 测速 TCP hax.jccio.com 直连握手")!!
        check(tcp.timestamp == "2026-12-31 22:13:19", "tcp timestamp")
        check(tcp.timeOnly == "22:13:19", "tcp timeOnly")
        check(tcp.category == "测速 TCP", "tcp category")
        check(tcp.host == "hax.jccio.com", "tcp host")
        check(tcp.note == "直连握手", "tcp note")
        check(!tcp.isProblem, "tcp not problem")
        check(tcp.raw.startsWith("2026-12-31"), "tcp raw kept")

        // 测速 ICMP（两词类型）
        val icmp = NetGuard.parseLine("2026-12-31 22:13:19 测速 ICMP tokyo.jccio.com 系统 ping")!!
        check(icmp.category == "测速 ICMP", "icmp category")
        check(icmp.host == "tokyo.jccio.com", "icmp host")
        check(icmp.note == "系统 ping", "icmp note")

        // 测延迟（本机接口）
        val delay = NetGuard.parseLine("2026-12-31 22:13:22 测延迟 127.0.0.1:9090 本机接口")!!
        check(delay.category == "测延迟", "delay category")
        check(delay.host == "127.0.0.1:9090", "delay host")
        check(delay.note == "本机接口", "delay note")

        // 节点提醒：失败带空格的备注要整段留住
        val alert = NetGuard.parseLine(
            "2026-12-31 22:13:22 节点提醒 sanjose.jian.loc.cc 失败 Connection closed by peer"
        )!!
        check(alert.category == "节点提醒", "alert category")
        check(alert.host == "sanjose.jian.loc.cc", "alert host")
        check(alert.note == "失败 Connection closed by peer", "alert note kept whole")
        check(alert.isProblem, "alert is problem")

        // 出口查询：备注含括号
        val exit = NetGuard.parseLine("2026-12-31 22:13:52 出口查询 api.ip.sb 成功（ip.sb）")!!
        check(exit.category == "出口查询", "exit category")
        check(exit.host == "api.ip.sb", "exit host")
        check(exit.note == "成功（ip.sb）", "exit note")
        check(!exit.isProblem, "exit not problem")

        // 应用更新 / 核心更新 / 订阅更新 / 一键诊断
        val app = NetGuard.parseLine("2026-12-31 22:46:47 应用更新 github.com 检查新版")!!
        check(app.category == "应用更新" && app.host == "github.com" && app.note == "检查新版", "app update")
        val core = NetGuard.parseLine("2026-12-31 22:10:00 核心更新 github.com 检查最新版")!!
        check(core.category == "核心更新", "core update")
        val sub = NetGuard.parseLine("2026-12-31 03:00:01 订阅更新 sub.jccio.com 成功")!!
        check(sub.category == "订阅更新" && sub.note == "成功", "sub update")
        val diag = NetGuard.parseLine("2026-12-31 22:00:00 一键诊断 www.google.com")!!
        check(diag.category == "一键诊断" && diag.host == "www.google.com", "diag")
        check(diag.note.isEmpty(), "diag no note")

        // 拦截记录：备注含 [已拦截]，算问题
        val blocked = NetGuard.parseLine(
            "2026-12-31 22:00:00 订阅更新 evil.example.com [已拦截]不在白名单"
        )!!
        check(blocked.isProblem, "blocked is problem")
        check(blocked.note == "[已拦截]不在白名单", "blocked note")

        // 边界：空、短行、时间戳不对、没地址，都返回 null
        check(NetGuard.parseLine(null) == null, "null line")
        check(NetGuard.parseLine("") == null, "empty line")
        check(NetGuard.parseLine("太短了") == null, "short line")
        check(NetGuard.parseLine("2026/12/31 22:13:19 测速 TCP hax.jccio.com 直连握手") == null, "bad timestamp")
        check(NetGuard.parseLine("2026-12-31 22:13:19 测速") == null, "no host")

        // readRecentParsed：坏行跳过，好行留着
        val dir = java.io.File.createTempFile("netlog-test-", "")
        dir.delete()
        dir.mkdirs()
        try {
            val f = java.io.File(dir, NetGuard.LOG_FILE)
            f.writeText(
                "2026-12-31 22:13:19 测速 TCP hax.jccio.com 直连握手\n" +
                    "这行是坏的\n" +
                    "2026-12-31 22:13:22 测延迟 127.0.0.1:9090 本机接口\n",
                Charsets.UTF_8
            )
            val parsed = NetGuard.readRecentParsed(dir, 15)
            check(parsed.size == 2, "readRecentParsed skips bad line")
            check(parsed[0].category == "测速 TCP", "readRecentParsed first")
            check(parsed[1].category == "测延迟", "readRecentParsed second")
        } finally {
            dir.deleteRecursively()
        }

        println("NetlogParseTest: $passed passed")
    }
}
