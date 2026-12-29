package com.jcclash

import org.yaml.snakeyaml.Yaml

/**
 * JVM 单测：小火箭式自建规则 + 规则集订阅（v2.5.0 测试版）。
 * 覆盖：规则校验（每种类型合法/非法）、老格式迁移、JSON 存取往返、
 * 生成顺序（自建 → 规则集 → 懒人规则）、导入导出往返、规则集解析
 * （YAML payload 式 / classical 式）、预设订阅、配置里的
 * rule-providers 与 RULE-SET 引用。
 *
 * 规则本身的真生效（手机上某域名走直连/拒绝）由用户在真机上验证，
 * 这里只测生成逻辑：用测试配置生成一条直连规则与一条拒绝规则，
 * 确认 YAML 里的顺序与内容正确。
 */
object RulesFeatureTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testValidateTypes()
        testValidateBad()
        testLegacyMigration()
        testJsonRoundTrip()
        testConfigOrder()
        testDirectAndRejectInYaml()
        testImportExportRoundTrip()
        testRuleSetAnalyzePayload()
        testRuleSetAnalyzeClassical()
        testRuleSetPresets()
        testRuleSetConfig()
        testDisabledSkipped()
        println("TOTAL PASSED: $passed")
    }

    private fun testValidateTypes() {
        val ok = listOf(
            UserRules.Entry("DOMAIN", "www.example.com", "DIRECT", true, 0L),
            UserRules.Entry("DOMAIN-SUFFIX", "example.com", "PROXY", true, 0L),
            UserRules.Entry("DOMAIN-KEYWORD", "example", "REJECT", true, 0L),
            UserRules.Entry("IP-CIDR", "1.2.3.0/24", "DIRECT", true, 0L),
            UserRules.Entry("IP-CIDR6", "2001:db8::/32", "DIRECT", true, 0L),
            UserRules.Entry("GEOIP", "CN", "DIRECT", true, 0L),
            UserRules.Entry("GEOSITE", "CATEGORY-ADS-ALL", "REJECT", true, 0L),
            UserRules.Entry("USER-AGENT", "MicroMessenger", "PROXY", true, 0L),
            UserRules.Entry("URL-REGEX", "^https?://.*\\.example\\.com/", "REJECT", true, 0L),
            UserRules.Entry("PROCESS-NAME", "com.example.app", "DIRECT", true, 0L),
            UserRules.Entry("MATCH", "", "PROXY", true, 0L)
        )
        for (e in ok) {
            check(UserRules.validate(e) == null, "校验：合法规则通过 ${e.type}")
        }
        // 具体节点名当目标也合法（沿用连接记录的做法）。
        check(
            UserRules.validate(
                UserRules.Entry("DOMAIN-SUFFIX", "example.com", "美国节点", true, 0L)
            ) == null,
            "校验：目标为具体节点名合法"
        )
    }

    private fun testValidateBad() {
        val bad = listOf(
            UserRules.Entry("DOMAIN-SUFFIX", "*.example.com", "DIRECT", true, 0L),
            UserRules.Entry("DOMAIN-SUFFIX", "not a domain", "DIRECT", true, 0L),
            UserRules.Entry("DOMAIN-SUFFIX", "example.com", "", true, 0L),
            UserRules.Entry("IP-CIDR", "1.2.3.4/33", "DIRECT", true, 0L),
            UserRules.Entry("IP-CIDR", "999.1.1.0/24", "DIRECT", true, 0L),
            UserRules.Entry("IP-CIDR", "1.2.3.0", "DIRECT", true, 0L),
            UserRules.Entry("IP-CIDR6", "2001:db8::/129", "DIRECT", true, 0L),
            UserRules.Entry("IP-CIDR6", "1.2.3.0/24", "DIRECT", true, 0L),
            UserRules.Entry("GEOIP", "CN!", "DIRECT", true, 0L),
            UserRules.Entry("URL-REGEX", "([unclosed", "REJECT", true, 0L),
            UserRules.Entry("USER-AGENT", "a,b", "PROXY", true, 0L),
            UserRules.Entry("NOPE", "example.com", "DIRECT", true, 0L),
            UserRules.Entry("DOMAIN", "", "DIRECT", true, 0L)
        )
        for (e in bad) {
            check(UserRules.validate(e) != null, "校验：非法规则被拦 ${e.type} ${e.value}")
        }
        check(UserRules.parseLine("DOMAIN-SUFFIX,example.com") == null, "校验：两段式非 MATCH 非法")
        check(UserRules.parseLine("MATCH,PROXY")?.type == "MATCH", "校验：MATCH 两段式合法")
    }

    private fun testLegacyMigration() {
        val legacy = "DOMAIN-SUFFIX,example.com,DIRECT\n" +
            "IP-CIDR,1.2.3.0/24,PROXY\n" +
            "这行是坏的\n" +
            "GEOIP,CN,DIRECT\n"
        val entries = UserRules.load(null, legacy)
        check(entries.size == 3, "迁移：老格式 3 条合法行迁过来、坏行跳过")
        check(entries[0].type == "DOMAIN-SUFFIX", "迁移：顺序不变，第一条是原第一条")
        check(entries[0].enabled, "迁移：迁过来的条目默认启用")
        check(entries[2].toConfigLine() == "GEOIP,CN,DIRECT", "迁移：第三条内容正确")
        // v2 已有时，老格式里多出来的行追加在后面，不重复。
        val v2 = UserRules.toStored(entries.subList(0, 1))
        val merged = UserRules.load(v2, legacy)
        check(merged.size == 3, "迁移：v2+老格式合并去重后仍是 3 条")
        check(merged[0].type == "DOMAIN-SUFFIX", "迁移：合并后 v2 的条目排前面")
    }

    private fun testJsonRoundTrip() {
        val entries = listOf(
            UserRules.Entry("DOMAIN-SUFFIX", "example.com", "DIRECT", true, 1L),
            UserRules.Entry("URL-REGEX", "^https?://.*\\.example\\.com/", "REJECT", false, 2L),
            UserRules.Entry("USER-AGENT", "MicroMessenger", "PROXY", true, 3L)
        )
        val json = UserRules.toStored(entries)
        val back = UserRules.parseStored(json)
        check(back.size == 3, "JSON：往返后 3 条都在")
        check(back[1].type == "URL-REGEX" && !back[1].enabled, "JSON：正则与停用状态都留住了")
        check(back[1].value == "^https?://.*\\.example\\.com/", "JSON：正则里的反斜杠没坏")
        check(UserRules.parseStored("not json").isEmpty(), "JSON：坏 JSON 返回空列表不抛异常")
        check(UserRules.parseStored(null).isEmpty(), "JSON：空返回空列表")
    }

    private fun testConfigOrder() {
        val proxies = listOf(mapOf<String, Any?>("name" to "节点A", "type" to "vmess"))
        val userRules = listOf(
            "DOMAIN-SUFFIX,example.com,DIRECT",
            "USER-AGENT,MicroMessenger,PROXY"
        )
        val ruleSetRules = listOf("RULE-SET,去广告,REJECT")
        val yaml = ConfigGen.buildConfigWithGroups(
            proxies, ConfigGen.MODE_RULE, true, true, emptyList(),
            emptyList(), null, emptyList(), userRules,
            emptyMap(), null,
            listOf(RuleSetSubs.providerMap(RuleSetSubs.presets()[0])),
            ruleSetRules
        )
        val rules = rulesOf(yaml)
        val iUser = rules.indexOf("DOMAIN-SUFFIX,example.com,DIRECT")
        val iUa = rules.indexOf("USER-AGENT,MicroMessenger,PROXY")
        val iSet = rules.indexOf("RULE-SET,去广告,REJECT")
        val iAds = rules.indexOf("GEOSITE,CATEGORY-ADS-ALL,REJECT")
        val iCn = rules.indexOf("GEOSITE,CN,DIRECT")
        check(iUser == 0, "顺序：自建规则排在 rules 最前面")
        check(iUa == 1, "顺序：自建规则内部保持用户排的顺序")
        check(iSet == 2, "顺序：规则集排在自建规则之后")
        check(iAds > iSet, "顺序：规则集在懒人规则之前")
        check(iAds < iCn, "顺序：广告拦截仍在国内直连之前")
        check(rules.last() == "MATCH,PROXY", "顺序：最后一条仍是兜底走代理")
    }

    private fun testDirectAndRejectInYaml() {
        val proxies = listOf(mapOf<String, Any?>("name" to "节点A", "type" to "vmess"))
        val yaml = ConfigGen.buildConfigWithGroups(
            proxies, ConfigGen.MODE_RULE, true, true, emptyList(),
            emptyList(), null, emptyList(),
            listOf("DOMAIN,video.example.com,DIRECT", "DOMAIN-SUFFIX,ads.example.com,REJECT"),
            emptyMap(), null
        )
        val rules = rulesOf(yaml)
        check(rules[0] == "DOMAIN,video.example.com,DIRECT", "YAML：直连规则第一条、内容正确")
        check(rules[1] == "DOMAIN-SUFFIX,ads.example.com,REJECT", "YAML：拒绝规则第二条、内容正确")
        // global 模式下规则被核心忽略：自建规则不应出现在 rules 里。
        val yamlGlobal = ConfigGen.buildConfigWithGroups(
            proxies, ConfigGen.MODE_GLOBAL, true, true, emptyList(),
            emptyList(), null, emptyList(),
            listOf("DOMAIN,video.example.com,DIRECT"),
            emptyMap(), null
        )
        check(
            !rulesOf(yamlGlobal).contains("DOMAIN,video.example.com,DIRECT"),
            "YAML：全局模式不拼自建规则（核心忽略规则）"
        )
    }

    private fun testImportExportRoundTrip() {
        val text = "DOMAIN-SUFFIX,example.com,DIRECT\n" +
            "这行坏了\n" +
            "IP-CIDR,1.2.3.0/24,PROXY\n" +
            "# DOMAIN,old.example.com,REJECT\n" +
            "DOMAIN-SUFFIX,example.com,DIRECT\n"
        val r = UserRules.importText(text, emptyList())
        check(r.added == 3, "导入：新加 3 条（含 # 开头的停用条目）")
        check(r.skipped == 1, "导入：坏行跳过 1 行")
        check(r.entries.size == 3, "导入：去重后 3 条")
        check(!r.entries[2].enabled, "导入：# 开头的行还原成停用的")
        val exported = UserRules.exportText(r.entries)
        val r2 = UserRules.importText(exported, emptyList())
        check(r2.entries.size == 3, "导出往返：导出的文本能原样导回来")
        check(!r2.entries[2].enabled, "导出往返：停用状态导回来还在")
        check(r2.added == 3 && r2.skipped == 0, "导出往返：没有坏行")
    }

    private fun testRuleSetAnalyzePayload() {
        val text = "payload:\n" +
            "  - '+.example.com'\n" +
            "  - '+.sub.example.org'\n" +
            "  - 'plain.example.net'\n" +
            "  - 'not a domain!!!'\n"
        val a = RuleSetSubs.analyze(text)
        check(a.valid == 3, "规则集：payload 式认出 3 条有效")
        check(a.skipped == 1, "规则集：payload 式跳过 1 行坏的")
        check(a.behavior == "domain", "规则集：payload 式判定为 domain")
        val ipcidr = "payload:\n  - '1.2.3.0/24'\n  - '2001:db8::/32'\n"
        check(
            RuleSetSubs.analyze(ipcidr).behavior == "ipcidr",
            "规则集：全是 IP 段的 payload 判定为 ipcidr"
        )
        check(RuleSetSubs.analyze("").behavior == null, "规则集：空内容无法识别")
        check(RuleSetSubs.analyze("payload:\n").behavior == null, "规则集：空 payload 无法识别")
    }

    private fun testRuleSetAnalyzeClassical() {
        val text = "# 注释\n" +
            "DOMAIN-SUFFIX,example.com\n" +
            "DOMAIN,ads.example.com\n" +
            "IP-CIDR,1.2.3.0/24\n" +
            "这行不对\n"
        val a = RuleSetSubs.analyze(text)
        check(a.valid == 3, "规则集：classical 式认出 3 条有效")
        check(a.skipped == 1, "规则集：classical 式跳过 1 行坏的")
        check(a.behavior == "classical", "规则集：classical 式判定为 classical")
    }

    private fun testRuleSetPresets() {
        val presets = RuleSetSubs.presets()
        check(presets.size == 4, "预设：内置 4 个常用订阅")
        for (p in presets) {
            check(RuleSetSubs.validate(p) == null, "预设：${p.name} 校验通过")
            check(p.url.startsWith("https://raw.githubusercontent.com/Loyalsoldier/clash-rules/release/"),
                "预设：${p.name} 是 Loyalsoldier 官方地址")
            check(p.behavior == "domain", "预设：${p.name} 是 payload 式 domain 列表")
        }
        check(presets[0].target == "REJECT", "预设：去广告走拒绝")
        check(presets[1].target == "PROXY", "预设：GFW 列表走代理")
        check(presets[2].target == "DIRECT", "预设：直连列表走直连")
        val bad = RuleSetSubs.Sub("bad name!", "http://example.com/x.txt", "domain", "PROXY", true, 0L, 0)
        check(RuleSetSubs.validate(bad) != null, "预设：名字含空格/感叹号被拦")
        val badUrl = RuleSetSubs.Sub("ok", "http://example.com/x.txt", "domain", "PROXY", true, 0L, 0)
        check(RuleSetSubs.validate(badUrl) != null, "预设：非 https 地址被拦")
        check(RuleSetSubs.sanitizeName("去广告") == "去广告", "预设：中文名可用")
    }

    private fun testRuleSetConfig() {
        val proxies = listOf(mapOf<String, Any?>("name" to "节点A", "type" to "vmess"))
        val sub = RuleSetSubs.presets()[0]
        val yaml = ConfigGen.buildConfigWithGroups(
            proxies, ConfigGen.MODE_RULE, true, true, emptyList(),
            emptyList(), null, emptyList(), emptyList(),
            emptyMap(), null,
            listOf(RuleSetSubs.providerMap(sub)),
            listOf(sub.ruleLine())
        )
        @Suppress("UNCHECKED_CAST")
        val loaded = Yaml().load<Any>(yaml) as LinkedHashMap<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val providers = loaded["rule-providers"] as? Map<String, Any?>
        check(providers != null, "配置：有 rule-providers")
        @Suppress("UNCHECKED_CAST")
        val entry = providers!!["去广告"] as? Map<String, Any?>
        check(entry != null, "配置：rule-providers 里有订阅名当 key")
        check(entry!!["type"] == "http", "配置：provider 类型是 http")
        check(entry["behavior"] == "domain", "配置：provider behavior 是 domain")
        check(entry["interval"] == 86400, "配置：provider 每天重拉一次")
        check(entry["path"] == "rule-sets/去广告.yaml", "配置：provider 缓存路径在私有目录")
        check(entry["url"] == sub.url, "配置：provider 地址正确")
        check(!entry.containsKey("name"), "配置：provider 里不含多余的 name 键")
        check(rulesOf(yaml).contains("RULE-SET,去广告,REJECT"), "配置：rules 里引用了 RULE-SET")
        // 停用的订阅不进配置。
        val off = RuleSetSubs.Sub("去广告", sub.url, "domain", "REJECT", false, 0L, 0)
        check(RuleSetSubs.toRuleLines(listOf(off)).isEmpty(), "配置：停用的订阅不进 rules")
        check(RuleSetSubs.toProviderMaps(listOf(off)).isEmpty(), "配置：停用的订阅不进 providers")
        // 订阅 JSON 往返。
        val stored = RuleSetSubs.toStored(listOf(sub))
        val back = RuleSetSubs.parseStored(stored)
        check(back.size == 1 && back[0].url == sub.url, "订阅：JSON 往返正确")
    }

    private fun testDisabledSkipped() {
        val entries = listOf(
            UserRules.Entry("DOMAIN-SUFFIX", "off.example.com", "DIRECT", false, 1L),
            UserRules.Entry("DOMAIN-SUFFIX", "bad", "DIRECT", true, 2L),
            UserRules.Entry("DOMAIN-SUFFIX", "on.example.com", "DIRECT", true, 3L)
        )
        val lines = UserRules.toConfigLines(entries)
        check(lines == listOf("DOMAIN-SUFFIX,on.example.com,DIRECT"),
            "生效：停用的与非法的都不进配置，只剩启用的合法规则")
    }

    @Suppress("UNCHECKED_CAST")
    private fun rulesOf(yaml: String): List<String> {
        val loaded = Yaml().load<Any>(yaml) as LinkedHashMap<String, Any?>
        return (loaded["rules"] as? List<*>)?.map { it.toString() } ?: emptyList()
    }
}
