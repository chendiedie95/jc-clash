package com.jcclash

import org.yaml.snakeyaml.Yaml

/**
 * JVM 单测：ConfigGen 的 MitM 接线（v3.0）。
 * 出站注入、规则顺序、防环路、global/direct 模式不接线。
 * 用法：java -cp ... com.jcclash.MitmConfigTest
 */
object MitmConfigTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun proxies(): List<Map<String, Any?>> {
        return listOf(mapOf<String, Any?>("name" to "节点A", "type" to "vmess"))
    }

    private fun build(
        mode: String = ConfigGen.MODE_RULE,
        mitmEnabled: Boolean = true,
        mitmHostnames: List<String> = listOf("api.test", "*.ads.test", "1.2.3.4"),
        extraRules: List<String> = listOf("DOMAIN-SUFFIX,example.com,DIRECT"),
        ruleSetRules: List<String> = listOf("RULE-SET,去广告,REJECT")
    ): String {
        return ConfigGen.buildConfigWithGroups(
            proxies(), mode, true, true, emptyList(),
            emptyList(), null, emptyList(), extraRules,
            emptyMap(), null,
            emptyList(), ruleSetRules,
            50, true, 0, emptyList(),
            mitmEnabled, mitmHostnames
        )
    }

    private fun rulesOf(yaml: String): List<String> {
        val loaded = Yaml().load<Any>(yaml) as LinkedHashMap<String, Any?>
        return (loaded["rules"] as? List<*>)?.map { it.toString() } ?: emptyList()
    }

    @Suppress("UNCHECKED_CAST")
    private fun proxiesOf(yaml: String): List<Map<String, Any?>> {
        val loaded = Yaml().load<Any>(yaml) as LinkedHashMap<String, Any?>
        return (loaded["proxies"] as? List<*>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testMitmRulesFor()
        testOutboundInjected()
        testRulesOrder()
        testWildcardLast()
        testDisabledNoWiring()
        testGlobalModeNoRules()
        testDirectModeNoRules()
        println("MitmConfigTest: $passed passed")
    }

    private fun testMitmRulesFor() {
        val rules = ConfigGen.mitmRulesFor(listOf("api.test", "*.ads.test", "1.2.3.4", "  ", "*"))
        check(rules.contains("DOMAIN-SUFFIX,api.test,JCGo-MITM"), "裸域名 → DOMAIN-SUFFIX")
        check(rules.contains("DOMAIN-SUFFIX,ads.test,JCGo-MITM"), "*.ads.test → DOMAIN-SUFFIX,ads.test")
        check(rules.contains("IP-CIDR,1.2.3.4/32,JCGo-MITM"), "IPv4 → IP-CIDR /32")
        check(rules.last() == "MATCH,JCGo-MITM", "* → MATCH 放最后")
        check(ConfigGen.mitmRulesFor(emptyList()).isEmpty(), "空域名表不出规则")
        check(ConfigGen.mitmRulesFor(listOf(" ")).isEmpty(), "空白域名不出规则")
    }

    private fun testOutboundInjected() {
        val yaml = build()
        val out = proxiesOf(yaml).firstOrNull { it["name"] == ConfigGen.MITM_OUTBOUND }
        check(out != null, "配置里有 JCGo-MITM 出站")
        if (out != null) {
            check(out["type"] == "http", "MITM 出站是 http 类型")
            check(out["server"] == "127.0.0.1", "MITM 出站指回环")
            check(out["port"] == ConfigGen.MITM_PROXY_PORT, "MITM 出站端口 18089")
        }
        // 不进 url-test 组成员。
        val loaded = Yaml().load<Any>(yaml) as LinkedHashMap<String, Any?>
        val groups = (loaded["proxy-groups"] as? List<*>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()
        val auto = groups.firstOrNull { it["name"] == ConfigGen.AUTO_GROUP_NAME }
        val members = (auto?.get("proxies") as? List<*>)?.map { it.toString() } ?: emptyList()
        check(!members.contains(ConfigGen.MITM_OUTBOUND), "MITM 出站不进自动选择组")
    }

    private fun testRulesOrder() {
        val yaml = build()
        val rules = rulesOf(yaml)
        val iLoop = rules.indexOf("SRC-IP-CIDR,127.0.0.1/32,PROXY,no-resolve")
        val iUser = rules.indexOf("DOMAIN-SUFFIX,example.com,DIRECT")
        val iMitm = rules.indexOf("DOMAIN-SUFFIX,api.test,JCGo-MITM")
        val iSet = rules.indexOf("RULE-SET,去广告,REJECT")
        check(iLoop == 0, "防环路规则排在 rules 最前面（下标 $iLoop）")
        check(iUser > iLoop && iUser < iMitm, "自建规则在防环路之后、MITM 规则之前")
        check(iMitm > iUser && iMitm < iSet, "MITM 规则在自建规则之后、规则集之前")
        check(rules.contains("DOMAIN-SUFFIX,ads.test,JCGo-MITM"), "通配域名规则在列")
        check(rules.contains("IP-CIDR,1.2.3.4/32,JCGo-MITM"), "IP 规则在列")
        check(rules.last() == "MATCH,PROXY", "最后一条仍是兜底走代理")
    }

    private fun testWildcardLast() {
        val yaml = build(mitmHostnames = listOf("api.test", "*"))
        val rules = rulesOf(yaml)
        val iWild = rules.indexOf("MATCH,JCGo-MITM")
        val iSet = rules.indexOf("RULE-SET,去广告,REJECT")
        check(iWild >= 0, "通配 * 生成 MATCH,JCGo-MITM")
        check(iWild > iSet, "通配 MATCH 放在 MITM 规则块最后、吞掉后续规则（下标 $iWild > 规则集 $iSet）")
    }

    private fun testDisabledNoWiring() {
        val yaml = build(mitmEnabled = false)
        check(proxiesOf(yaml).none { it["name"] == ConfigGen.MITM_OUTBOUND }, "MitM 关了不出站")
        check(rulesOf(yaml).none { it.contains("JCGo-MITM") }, "MitM 关了不出规则")
        check(rulesOf(yaml).none { it.startsWith("SRC-IP-CIDR,127.0.0.1") }, "MitM 关了没有防环路规则")
        val yaml2 = build(mitmEnabled = true, mitmHostnames = emptyList())
        check(proxiesOf(yaml2).none { it["name"] == ConfigGen.MITM_OUTBOUND }, "开了但没域名也不出站")
    }

    private fun testGlobalModeNoRules() {
        val yaml = build(mode = ConfigGen.MODE_GLOBAL)
        check(rulesOf(yaml).none { it.contains("JCGo-MITM") }, "global 模式不拼 MITM 规则（核心忽略规则）")
        // 出站本身仍建（无害），只是不会被命中。
        check(proxiesOf(yaml).any { it["name"] == ConfigGen.MITM_OUTBOUND }, "global 模式出站仍在（未被命中）")
    }

    private fun testDirectModeNoRules() {
        val yaml = build(mode = ConfigGen.MODE_DIRECT)
        check(rulesOf(yaml).none { it.contains("JCGo-MITM") }, "direct 模式不拼 MITM 规则")
    }
}
