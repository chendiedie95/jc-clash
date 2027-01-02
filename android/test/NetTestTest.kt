package com.jcclash

/**
 * JVM 单测：网络测试页纯逻辑（NetTest）——域名规整、IP 解析、
 * IPv6 判定、连接表匹配、钉规则条目。
 * 不依赖 Android API，不联网。
 */
object NetTestTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // 域名规整
        check(NetTest.normalizeDomain("example.com") == "example.com", "plain domain")
        check(
            NetTest.normalizeDomain("https://www.Google.com/x?y=1") == "www.google.com",
            "strip scheme and path"
        )
        check(NetTest.normalizeDomain("sub.example.co.uk:8080") == "sub.example.co.uk", "strip port")
        check(NetTest.normalizeDomain("EXAMPLE.COM.") == "example.com", "lowercase and trim dot")
        check(NetTest.normalizeDomain("") == null, "empty rejected")
        check(NetTest.normalizeDomain("not a domain") == null, "spaces rejected")
        check(NetTest.normalizeDomain("example") == null, "single label rejected")
        check(NetTest.normalizeDomain("example..com") == null, "double dot rejected")
        check(NetTest.normalizeDomain("-bad.com") == null, "leading dash rejected")
        check(NetTest.normalizeDomain("exa_mple.com") == null, "underscore rejected")
        check(NetTest.normalizeDomain(null) == null, "null rejected")
        // IP 解析
        check(NetTest.parseIpJson("{\"ip\":\"203.0.113.7\"}") == "203.0.113.7", "parse ip v4")
        check(
            NetTest.parseIpJson("{\"ip\":\"2001:db8::1\"}") == "2001:db8::1",
            "parse ip v6"
        )
        check(NetTest.parseIpJson("not json") == null, "bad json null")
        check(NetTest.parseIpJson(null) == null, "null json null")
        // IPv6 判定
        check(NetTest.isIPv6("2001:db8::1"), "v6 true")
        check(!NetTest.isIPv6("203.0.113.7"), "v4 false")
        check(!NetTest.isIPv6("not-an-ip"), "garbage false")
        // IpOutcome：v6 格拿到 v4 地址时算未知，不把 v4 填进 v6
        run {
            val out = NetTest.IpOutcome.from("203.0.113.7", 12, null, true)
            check(out.ip.isEmpty() && out.ms == -1L && out.error.isNotEmpty(), "v6 got v4 is unknown")
            val ok = NetTest.IpOutcome.from("2001:db8::1", 12, null, true)
            check(ok.ip == "2001:db8::1" && ok.ms == 12L && ok.error.isEmpty(), "v6 ok")
            val err = NetTest.IpOutcome.from(null, -1, "timeout", false)
            check(err.ip.isEmpty() && err.ms == -1L, "error is unknown, ms -1 not 0")
        }
        // 连接表匹配（mihomo GET /connections 格式）
        val connsJson = "{\"connections\":[" +
            "{\"metadata\":{\"host\":\"other.com\"},\"rule\":\"DIRECT\",\"chains\":[\"DIRECT\"]}," +
            "{\"metadata\":{\"host\":\"sub.example.com\"},\"rule\":\"PROXY\",\"chains\":[\"节点选择\",\"hk-node\"]}," +
            "{\"metadata\":{\"host\":\"example.com\"},\"rule\":\"PROXY\",\"chains\":[\"节点选择\",\"jp-node\"]}" +
            "]}"
        run {
            val m = NetTest.matchRouteConn("example.com", connsJson)
            check(m != null && m.host == "example.com" && m.rule == "PROXY", "exact match")
            check(m!!.chains == listOf("节点选择", "jp-node"), "chains kept")
            val sub = NetTest.matchRouteConn("sub.example.com", connsJson)
            check(sub != null && sub.host == "sub.example.com", "subdomain match")
            val noExact = NetTest.matchRouteConn(
                "example.com",
                "{\"connections\":[{\"metadata\":{\"host\":\"a.example.com\"},\"rule\":\"PROXY\",\"chains\":[]}]}"
            )
            check(noExact != null && noExact.host == "a.example.com", "suffix match fallback")
            check(NetTest.matchRouteConn("nomatch.org", connsJson) == null, "no match null")
            check(NetTest.matchRouteConn("example.com", null) == null, "null json null")
            check(NetTest.matchRouteConn("example.com", "{}") == null, "empty json null")
        }
        // 钉规则条目
        run {
            val e = NetTest.pinRuleEntry("example.com", "PROXY")
            check(e.type == "DOMAIN-SUFFIX" && e.value == "example.com", "pin type/value")
            check(e.target == "PROXY" && e.enabled, "pin target PROXY")
            check(e.toConfigLine() == "DOMAIN-SUFFIX,example.com,PROXY", "pin config line")
            val d = NetTest.pinRuleEntry("example.com", "direct")
            check(d.target == "DIRECT", "pin target normalized DIRECT")
            val bad = NetTest.pinRuleEntry("example.com", "weird")
            check(bad.target == "PROXY", "pin unknown target defaults PROXY")
            val entries = listOf(
                UserRules.Entry("DOMAIN-SUFFIX", "example.com", "PROXY", true, 1L)
            )
            check(NetTest.alreadyPinned("EXAMPLE.COM", entries), "already pinned case-insensitive")
            check(!NetTest.alreadyPinned("other.com", entries), "not pinned")
            check(!NetTest.alreadyPinned("example.com", null), "null list not pinned")
        }
        println("NetTestTest: $passed passed")
    }
}
