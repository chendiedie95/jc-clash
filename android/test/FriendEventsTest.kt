package com.jcclash

import java.net.URL
import java.util.Base64

/**
 * JVM 单测：“有人用节点”提醒的纯逻辑（v2.3）。
 * 覆盖：事件 JSON 解析、事件接口地址推导、去重与瘦身、归属地与
 * 通知文案、本地时间格式、轮询开关判定、认证头复用（v2.2.1 的
 * SubFetcher.basicAuthHeader，不重新发明）。
 *
 * 不含真凭据：认证复用只用假账号密码验接线；真接口的拉取在真机上验。
 */
object FriendEventsTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testParse()
        testEventsUrl()
        testFindSanJoseSub()
        testFilterAndPrune()
        testText()
        testShouldPoll()
        testAuthReuse()
        println("TOTAL PASSED: $passed")
    }

    // ---- 事件 JSON 解析 ----

    private fun testParse() {
        val full = "{\"events\": [{\"id\": \"e1\", \"ts\": \"2026-12-21T05:30:00Z\", " +
            "\"ts_epoch\": 1797831000, \"server\": \"sanjose\", \"type\": \"friend_online\", " +
            "\"ip\": \"27.17.91.152\", \"geo\": {\"country\": \"中国\", " +
            "\"regionName\": \"湖北\", \"city\": \"武汉\", \"isp\": \"电信\"}}]}"
        val list = FriendEvents.parseEvents(full)
        check(list.size == 1, "解析：一条完整事件")
        val e = list[0]
        check(e.id == "e1", "解析：id")
        check(e.tsEpoch == 1797831000L, "解析：ts_epoch")
        check(e.server == "sanjose", "解析：server")
        check(e.type == "friend_online", "解析：type")
        check(e.ip == "27.17.91.152", "解析：ip")
        check(e.geo != null && e.geo!!.country == "中国", "解析：geo 国家")
        check(e.geo!!.region == "湖北" && e.geo!!.city == "武汉", "解析：geo 省市")
        check(e.geo!!.isp == "电信", "解析：geo 运营商")

        val noGeo = "{\"events\": [{\"id\": \"e2\", \"ts_epoch\": 1797831000, " +
            "\"server\": \"sanjose\", \"type\": \"new_ip\", \"ip\": \"1.2.3.4\", " +
            "\"geo\": null}]}"
        val l2 = FriendEvents.parseEvents(noGeo)
        check(l2.size == 1 && l2[0].geo == null, "解析：geo 为 null")
        val noGeoKey = "{\"events\": [{\"id\": \"e3\", \"ts_epoch\": 1797831000, " +
            "\"server\": \"sanjose\", \"type\": \"new_ip\", \"ip\": \"1.2.3.4\"}]}"
        check(FriendEvents.parseEvents(noGeoKey)[0].geo == null, "解析：geo 缺失为 null")

        check(FriendEvents.parseEvents("{\"events\": []}").isEmpty(), "解析：空事件列表")
        check(FriendEvents.parseEvents("{}").isEmpty(), "解析：缺 events 键为空列表")

        var threw = false
        try {
            FriendEvents.parseEvents("{不是 json")
        } catch (ignored: Exception) {
            threw = true
        }
        check(threw, "解析：坏 JSON 抛异常")
        threw = false
        try {
            FriendEvents.parseEvents("[1, 2]")
        } catch (ignored: Exception) {
            threw = true
        }
        check(threw, "解析：根不是对象抛异常")

        val noId = "{\"events\": [{\"ts_epoch\": 1797831000, \"type\": \"new_ip\"}, " +
            "{\"id\": \"e4\", \"ts_epoch\": 1797831000, \"type\": \"new_ip\"}]}"
        val l3 = FriendEvents.parseEvents(noId)
        check(l3.size == 1 && l3[0].id == "e4", "解析：没 id 的条目跳过")

        val both = "{\"events\": [{\"id\": \"e5\", \"ts\": \"2026-12-21T00:00:00Z\", " +
            "\"ts_epoch\": 1797831000, \"type\": \"new_ip\"}]}"
        check(
            FriendEvents.parseEvents(both)[0].tsEpoch == 1797831000L,
            "解析：ts_epoch 优先于 ts"
        )
        val isoOnly = "{\"events\": [{\"id\": \"e6\", \"ts\": \"2026-12-21T05:30:00Z\", " +
            "\"type\": \"new_ip\"}]}"
        check(
            FriendEvents.parseEvents(isoOnly)[0].tsEpoch == 1797831000L,
            "解析：没 ts_epoch 时 ISO 兜底"
        )
        val badTs = "{\"events\": [{\"id\": \"e7\", \"ts\": \"乱写的\", \"type\": \"new_ip\"}]}"
        check(FriendEvents.parseEvents(badTs)[0].tsEpoch == 0L, "解析：时间全坏了 epoch 为 0")
        val unknownType = "{\"events\": [{\"id\": \"e8\", \"ts_epoch\": 1, " +
            "\"type\": \"weird_type\", \"server\": \"sanjose\"}]}"
        check(
            FriendEvents.parseEvents(unknownType)[0].type == "weird_type",
            "解析：未知类型原样保留"
        )
        val nonObject = "{\"events\": [\"x\", {\"id\": \"e9\", \"ts_epoch\": 1}]}"
        check(FriendEvents.parseEvents(nonObject).size == 1, "解析：数组里非对象跳过")
    }

    // ---- 事件接口地址推导 ----

    private fun testEventsUrl() {
        check(
            FriendEvents.eventsUrl(
                "https://testuser:testpass123@sanjose.jian.loc.cc:9443/clash-hw1re43axc1l.yaml"
            ) == "https://testuser:testpass123@sanjose.jian.loc.cc:9443/friend-events.json",
            "地址：账号密码端口原样保留"
        )
        check(
            FriendEvents.eventsUrl("https://sanjose.jian.loc.cc:9443/clash-x.yaml") ==
                "https://sanjose.jian.loc.cc:9443/friend-events.json",
            "地址：没账号密码也不带 @"
        )
        check(
            FriendEvents.eventsUrl("https://u:p@sanjose.jian.loc.cc/clash-x.yaml") ==
                "https://u:p@sanjose.jian.loc.cc/friend-events.json",
            "地址：没写端口就不补端口"
        )
        check(
            FriendEvents.eventsUrl("https://u:p@yunyoo.jian.loc.cc:9443/clash-yy.yaml") == null,
            "地址：云悠订阅不认"
        )
        check(
            FriendEvents.eventsUrl("https://u:p@tt.jian.loc.cc:9443/clash-tt.yaml") == null,
            "地址：TT 订阅不认"
        )
        check(
            FriendEvents.eventsUrl("http://u:p@sanjose.jian.loc.cc:9443/clash-x.yaml") == null,
            "地址：http 不认"
        )
        check(FriendEvents.eventsUrl("不是链接") == null, "地址：坏链接返回 null")
        check(FriendEvents.eventsUrl(null) == null, "地址：null 返回 null")
        check(FriendEvents.eventsUrl("") == null, "地址：空串返回 null")
    }

    private fun testFindSanJoseSub() {
        val urls = listOf(
            "https://u:p@yunyoo.jian.loc.cc:9443/clash-yy.yaml",
            "https://u:p@sanjose.jian.loc.cc:9443/clash-hw.yaml",
            "https://u:p@tt.jian.loc.cc:9443/clash-tt.yaml"
        )
        check(
            FriendEvents.findSanJoseSub(urls) ==
                "https://u:p@sanjose.jian.loc.cc:9443/clash-hw.yaml",
            "找订阅：混在一堆里挑出圣何塞"
        )
        check(
            FriendEvents.findSanJoseSub(
                listOf("https://u:p@yunyoo.jian.loc.cc:9443/x.yaml")
            ) == null,
            "找订阅：没有圣何塞返回 null"
        )
        check(FriendEvents.findSanJoseSub(null) == null, "找订阅：null 返回 null")
        check(FriendEvents.findSanJoseSub(emptyList()) == null, "找订阅：空列表返回 null")
    }

    // ---- 去重与瘦身 ----

    private fun mk(id: String): FriendEvents.Event {
        return FriendEvents.Event(id, 1797831000L, "sanjose", "new_ip", "1.2.3.4", null)
    }

    private fun testFilterAndPrune() {
        val events = listOf(mk("a"), mk("b"), mk("c"))
        val fresh = FriendEvents.filterNew(events, setOf("a", "c"))
        check(fresh.size == 1 && fresh[0].id == "b", "去重：只留没见过的")
        check(FriendEvents.filterNew(events, emptySet()).size == 3, "去重：空集合全是新的")
        check(FriendEvents.filterNew(events, null).size == 3, "去重：null 集合全是新的")
        check(
            FriendEvents.filterNew(events, setOf("a", "b", "c")).isEmpty(),
            "去重：都见过就没新的"
        )
        val fresh2 = FriendEvents.filterNew(events, setOf("b"))
        check(
            fresh2.size == 2 && fresh2[0].id == "a" && fresh2[1].id == "c",
            "去重：保持接口返回顺序"
        )

        val kept = FriendEvents.pruneSeenIds(setOf("old1", "a", "b"), setOf("a", "b", "c"))
        check(kept == setOf("a", "b", "c"), "瘦身：只留还在批次里的 id")
        check(
            FriendEvents.pruneSeenIds(setOf("a", "b"), emptySet()) == setOf("a", "b"),
            "瘦身：批次为空原样保留（防重复提醒）"
        )
        val bigSeen = HashSet<String>()
        for (i in 0 until 200) bigSeen.add("s$i")
        val bigBatch = HashSet<String>()
        for (i in 0 until 100) bigBatch.add("n$i")
        val pruned = FriendEvents.pruneSeenIds(bigSeen, bigBatch)
        check(pruned == bigBatch, "瘦身：超上限只留新批次")
    }

    // ---- 文案与时间 ----

    private fun testText() {
        val geo = FriendEvents.Geo("中国", "湖北", "武汉", "电信")
        check(FriendEvents.geoText(geo) == "中国 湖北 武汉 电信", "归属地：四段全拼上")
        check(
            FriendEvents.geoText(FriendEvents.Geo("中国", "", "", "电信")) == "中国 电信",
            "归属地：空段跳过"
        )
        check(FriendEvents.geoText(null) == "归属地未知", "归属地：null 未知")
        check(
            FriendEvents.geoText(FriendEvents.Geo("", "", "", "")) == "归属地未知",
            "归属地：全空未知"
        )

        check(FriendEvents.typeText("friend_online") == "朋友上线", "类型：朋友上线")
        check(FriendEvents.typeText("friend_offline") == "朋友下线", "类型：朋友下线")
        check(FriendEvents.typeText("new_ip") == "陌生 IP 连上", "类型：陌生 IP")
        check(FriendEvents.typeText("weird") == "有人用节点", "类型：未知兜底")
        check(FriendEvents.serverText("sanjose") == "圣何塞", "服务器：圣何塞")
        check(FriendEvents.serverText("yunyoo") == "云悠", "服务器：云悠")
        check(FriendEvents.serverText("xx") == "xx", "服务器：未知原样")

        val e = FriendEvents.Event(
            "e1", 1797831000L, "sanjose", "friend_online", "27.17.91.152", geo
        )
        check(
            FriendEvents.describe(e) == "圣何塞 · 朋友上线 · 27.17.91.152 · 中国 湖北 武汉 电信",
            "通知文案：服务器类型 IP 归属地一行"
        )
        val e2 = FriendEvents.Event("e2", 0, "sanjose", "new_ip", "1.2.3.4", null)
        check(
            FriendEvents.describe(e2) == "圣何塞 · 陌生 IP 连上 · 1.2.3.4 · 归属地未知",
            "通知文案：没归属地也说清楚"
        )
        val e3 = FriendEvents.Event("e3", 0, "", "friend_offline", "", null)
        check(
            FriendEvents.describe(e3) == "节点 · 朋友下线 · 归属地未知",
            "通知文案：空字段不留多余分隔"
        )

        check(FriendEvents.formatLocalTime(0) == "—", "时间：0 显示横杠")
        val t = FriendEvents.formatLocalTime(1797831000L)
        check(Regex("\\d{2}-\\d{2} \\d{2}:\\d{2}").matches(t), "时间：格式 MM-dd HH:mm（$t）")
    }

    private fun testShouldPoll() {
        check(FriendEvents.shouldPoll(true, true, true), "轮询：三样齐了才拉")
        check(!FriendEvents.shouldPoll(false, true, true), "轮询：开关关了不拉")
        check(!FriendEvents.shouldPoll(true, false, true), "轮询：没圣何塞订阅不拉")
        check(!FriendEvents.shouldPoll(true, true, false), "轮询：没网不拉")
    }

    // ---- 认证头复用（v2.2.1 的逻辑，不重新发明） ----

    private fun testAuthReuse() {
        val url = FriendEvents.eventsUrl(
            "https://u:p@sanjose.jian.loc.cc:9443/clash-hw.yaml"
        )
        check(url != null, "认证复用：推导出接口地址")
        val auth = SubFetcher.basicAuthHeader(URL(url!!))
        val expected = "Basic " + Base64.getEncoder()
            .encodeToString("u:p".toByteArray(Charsets.UTF_8))
        check(auth == expected, "认证复用：接口地址的 userinfo 转 Basic 头")
        val url2 = FriendEvents.eventsUrl("https://sanjose.jian.loc.cc:9443/clash-x.yaml")
        check(SubFetcher.basicAuthHeader(URL(url2!!)) == null, "认证复用：没账号密码不发头")
    }
}
