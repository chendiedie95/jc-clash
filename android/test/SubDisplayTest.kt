package com.jcclash

/**
 * JVM 单测：订阅下拉菜单的展示逻辑（v2.3 新功能）。
 * 覆盖：订阅名、链接打码、subscription-userinfo 解析、
 * 剩余流量/到期日文案、相对更新时间、行文案拼装、节点副标题。
 * 不含真实账号密码与真实订阅链接。
 */
object SubDisplayTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testDisplayName()
        testMaskUrl()
        testParseUserInfo()
        testRemainingAndExpire()
        testFormatGb()
        testRelativeUpdateTime()
        testBuildSubLine()
        testNodeSubtitle()
        println("TOTAL PASSED: $passed")
    }

    private fun testDisplayName() {
        check(
            SubDisplay.displayName(
                "sanjose.jian.loc.cc",
                "https://user:pass@sanjose.jian.loc.cc:9443/x.yaml"
            ) == "圣何塞订阅",
            "订阅展示：圣何塞 host 认得出"
        )
        check(
            SubDisplay.displayName(
                "yunyoo.jian.loc.cc",
                "https://yunyoo.jian.loc.cc:9443/x.yaml"
            ) == "云悠订阅",
            "订阅展示：云悠 host 认得出"
        )
        check(
            SubDisplay.displayName(
                "aged-field-h8bstb4p.sin.unikraft.app",
                "https://aged-field-h8bstb4p.sin.unikraft.app/feed-x"
            ) == "家宽订阅",
            "订阅展示：家宽 host 认得出"
        )
        check(
            SubDisplay.displayName(
                "dl.7800000.xyz",
                "https://dl.7800000.xyz/x"
            ) == "机场订阅",
            "订阅展示：机场 host 认得出"
        )
        check(
            SubDisplay.displayName("我的收藏", "https://example.com/sub") == "我的收藏",
            "订阅展示：不认的 host 用存下来的名字"
        )
        check(
            SubDisplay.displayName("", null) == "订阅",
            "订阅展示：没名字没链接叫订阅"
        )
    }

    private fun testMaskUrl() {
        check(
            SubDisplay.maskUrl(
                "https://testuser:testpass123@sanjose.jian.loc.cc:9443/clash-x.yaml"
            ) == "https://****@sanjose.jian.loc.cc:9443/clash-x.yaml",
            "订阅展示：链接里的账号密码打码，只留域名和路径"
        )
        check(
            SubDisplay.maskUrl("https://example.com/sub.yaml") ==
                "https://example.com/sub.yaml",
            "订阅展示：本来没账号密码的链接原样返回"
        )
        check(
            SubDisplay.maskUrl("https://user@example.com:8443/a/b?x=1") ==
                "https://****@example.com:8443/a/b?x=1",
            "订阅展示：打码后端口、路径、查询串都保留"
        )
        check(SubDisplay.maskUrl("") == "", "订阅展示：空链接返回空")
        check(SubDisplay.maskUrl(null) == "", "订阅展示：null 链接返回空")
    }

    private fun testParseUserInfo() {
        val info = SubDisplay.parseUserInfo(
            "upload=100; download=200; total=1000; expire=1798761600"
        )
        check(info != null, "订阅展示：流量头能解析")
        check(
            info!!.upload == 100L && info.download == 200L &&
                info.total == 1000L && info.expire == 1798761600L,
            "订阅展示：流量头四个字段都读对"
        )
        check(
            SubDisplay.parseUserInfo("upload=5; download=6")!!.total == 0L,
            "订阅展示：缺的字段按 0 算"
        )
        check(
            SubDisplay.parseUserInfo("total=107374182400")!!.expire == 0L,
            "订阅展示：只有 total 也能解析"
        )
        check(SubDisplay.parseUserInfo(null) == null, "订阅展示：空流量头返回 null")
        check(SubDisplay.parseUserInfo("") == null, "订阅展示：空字符串流量头返回 null")
        check(
            SubDisplay.parseUserInfo("hello world") == null,
            "订阅展示：一个键都不认的流量头返回 null"
        )
        check(
            SubDisplay.parseUserInfo("TOTAL=100; EXPIRE=1798761600")!!.total == 100L,
            "订阅展示：流量头的键大小写不敏感"
        )
    }

    private fun testRemainingAndExpire() {
        // total 1000GB，已用 300GB，剩 700GB
        val gb = 1024L * 1024 * 1024
        val info = SubDisplay.UserInfo(100 * gb, 200 * gb, 1000 * gb, 1798761600)
        check(
            SubDisplay.remainingText(info) == "剩余 700GB",
            "订阅展示：剩余流量 = 总量 - 已用"
        )
        check(
            SubDisplay.expireText(info)?.startsWith("到期 20") == true,
            "订阅展示：到期日文案带日期"
        )
        check(
            SubDisplay.remainingText(SubDisplay.UserInfo(0, 0, 0, 0)) == null,
            "订阅展示：没总量时不显示剩余流量"
        )
        check(
            SubDisplay.expireText(SubDisplay.UserInfo(0, 0, 0, 0)) == null,
            "订阅展示：没到期时间时不显示到期日"
        )
        check(
            SubDisplay.remainingText(null) == null,
            "订阅展示：没流量头时不显示剩余流量"
        )
        // 用超了按 0 算
        check(
            SubDisplay.remainingText(
                SubDisplay.UserInfo(800 * gb, 500 * gb, 1000 * gb, 0)
            ) == "剩余 0GB",
            "订阅展示：用超了剩余按 0 算"
        )
    }

    private fun testFormatGb() {
        check(
            SubDisplay.formatGb(642L * 1024 * 1024 * 1024) == "642GB",
            "订阅展示：642GB 取整"
        )
        check(
            SubDisplay.formatGb(26L * 1024 * 1024 * 1024) == "26GB",
            "订阅展示：26GB 取整"
        )
        check(
            SubDisplay.formatGb(700L * 1024 * 1024 * 1024) == "700GB",
            "订阅展示：700GB 取整"
        )
        check(
            SubDisplay.formatGb(0) == "0GB",
            "订阅展示：0 字节是 0GB"
        )
        check(
            SubDisplay.formatGb((1.5 * 1024 * 1024 * 1024).toLong()) == "1.5GB",
            "订阅展示：1.5GB 留一位小数"
        )
    }

    private fun testRelativeUpdateTime() {
        val now = 1798761600000L
        check(
            SubDisplay.relativeUpdateTime(now - 30_000, now) == "刚刚",
            "订阅展示：30 秒前是刚刚"
        )
        check(
            SubDisplay.relativeUpdateTime(now - 45 * 60_000, now) == "45 分钟前",
            "订阅展示：45 分钟前"
        )
        check(
            SubDisplay.relativeUpdateTime(now - 2 * 3_600_000, now) == "2 小时前",
            "订阅展示：2 小时前"
        )
        check(
            SubDisplay.relativeUpdateTime(now - 3 * 86_400_000, now).length == 11,
            "订阅展示：3 天前显示 MM-dd HH:mm"
        )
        check(
            SubDisplay.relativeUpdateTime(now + 60_000, now) == "刚刚",
            "订阅展示：时间在未来也算刚刚"
        )
    }

    private fun testBuildSubLine() {
        val now = 1798761600000L
        val gb = 1024L * 1024 * 1024
        // 有剩余流量：4 个节点 · 剩余 700GB · 2 小时前更新
        val line1 = SubDisplay.buildSubLine(
            4, SubDisplay.UserInfo(100 * gb, 200 * gb, 1000 * gb, 0),
            now - 2 * 3_600_000, now
        )
        check(
            line1 == "4 个节点 · 剩余 700GB · 2 小时前更新",
            "订阅展示：行文案带节点数、剩余、更新时间"
        )
        // 有到期日没剩余：25 个节点 · 到期 2027-01-01 · 2 小时前更新
        val line2 = SubDisplay.buildSubLine(
            25, SubDisplay.UserInfo(0, 0, 0, 1798761600),
            now - 2 * 3_600_000, now
        )
        check(
            line2.startsWith("25 个节点 · 到期 20") &&
                line2.endsWith("2 小时前更新"),
            "订阅展示：行文案带节点数、到期日、更新时间"
        )
        // 服务器没给流量头：只有节点数和更新时间
        val line3 = SubDisplay.buildSubLine(10, null, now - 45 * 60_000, now)
        check(
            line3 == "10 个节点 · 45 分钟前更新",
            "订阅展示：没流量头时行文案只有节点数和更新时间"
        )
        // 没更新过：只有节点数
        check(
            SubDisplay.buildSubLine(3, null, 0, now) == "3 个节点",
            "订阅展示：没更新过时行文案只有节点数"
        )
    }

    private fun testNodeSubtitle() {
        check(
            SubDisplay.nodeSubtitle("美国② · VLESS · IPv4") == "美国",
            "订阅展示：节点副标题取地区"
        )
        check(
            SubDisplay.nodeSubtitle("新加坡 · VLESS") == "新加坡",
            "订阅展示：节点副标题认新加坡"
        )
        check(
            SubDisplay.nodeSubtitle("云悠 · VLESS") == "",
            "订阅展示：认不出地区时副标题为空"
        )
    }
}
