package com.jcclash

/**
 * JVM 单测：分流规则的选择逻辑（v2.3 新功能）。
 * 覆盖：三档规则列表（懒人规则含广告拦截、关广告后没拦截、
 * 无数据库时保底、全局/直连不走规则）、非法模式回落、中文文案、默认值。
 *
 * 规则本身的真生效（国外走代理/国内直连/广告拦截/国内 IP 直连）由
 * 核心 e2e 第 8 节用 xray access log 实测，这里只测生成逻辑。
 */
object RoutingRulesTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testLazyRulesFull()
        testLazyRulesNoAds()
        testFallbackNoGeo()
        testGlobalDirect()
        testNormalizeMode()
        testLabelsAndDescriptions()
        testDefaults()
        testBuildConfigUsesAdBlock()
        println("TOTAL PASSED: $passed")
    }

    /** 懒人规则 + Geo 就绪 + 广告开：完整规则，拦截在 CN 之前、兜底在最后。 */
    private fun testLazyRulesFull() {
        val rules = RoutingRules.rulesFor(ConfigGen.MODE_RULE, true, true)
        check(rules == ConfigGen.RULES_FULL, "分流规则：懒人规则+广告开=完整规则")
        val ads = rules.indexOf("GEOSITE,CATEGORY-ADS-ALL,REJECT")
        val cn = rules.indexOf("GEOSITE,CN,DIRECT")
        check(ads >= 0, "分流规则：完整规则含广告拦截")
        check(ads < cn, "分流规则：广告拦截在国内直连之前（不然拦不住）")
        check(rules.last() == "MATCH,PROXY", "分流规则：最后一条是兜底走代理")
        check(
            rules.contains("GEOIP,CN,DIRECT,no-resolve"),
            "分流规则：完整规则含国内 IP 直连（no-resolve）"
        )
        check(rules.contains("GEOSITE,PRIVATE,DIRECT"), "分流规则：完整规则含局域网直连")
    }

    /** 懒人规则 + Geo 就绪 + 广告关：去掉拦截那条，其余分流不变。 */
    private fun testLazyRulesNoAds() {
        val rules = RoutingRules.rulesFor(ConfigGen.MODE_RULE, true, false)
        check(rules == ConfigGen.RULES_NO_ADS, "分流规则：广告关=无拦截规则")
        check(
            rules.none { it.contains("CATEGORY-ADS-ALL") },
            "分流规则：广告关了配置里没有拦截规则"
        )
        check(rules.contains("GEOSITE,CN,DIRECT"), "分流规则：广告关了国内直连还在")
        check(
            rules.contains("GEOIP,CN,DIRECT,no-resolve"),
            "分流规则：广告关了国内 IP 直连还在"
        )
        check(rules.last() == "MATCH,PROXY", "分流规则：广告关了兜底还是走代理")
        check(rules.size == 4, "分流规则：无拦截规则共 4 条")
    }

    /** Geo 数据库缺失：保底规则（只有 MATCH,PROXY），广告开关不影响。 */
    private fun testFallbackNoGeo() {
        val on = RoutingRules.rulesFor(ConfigGen.MODE_RULE, false, true)
        val off = RoutingRules.rulesFor(ConfigGen.MODE_RULE, false, false)
        check(on == ConfigGen.RULES_FALLBACK, "分流规则：无数据库时只有保底规则")
        check(off == ConfigGen.RULES_FALLBACK, "分流规则：无数据库时广告开关不影响")
        check(on.size == 1 && on[0] == "MATCH,PROXY", "分流规则：保底规则就是兜底走代理")
    }

    /** 全局代理/全局直连：规则内容不重要（核心按 mode 字段走），保持保底。 */
    private fun testGlobalDirect() {
        check(
            RoutingRules.rulesFor(ConfigGen.MODE_GLOBAL, true, true) ==
                ConfigGen.RULES_FALLBACK,
            "分流规则：全局代理下规则保持保底"
        )
        check(
            RoutingRules.rulesFor(ConfigGen.MODE_DIRECT, true, true) ==
                ConfigGen.RULES_FALLBACK,
            "分流规则：全局直连下规则保持保底"
        )
    }

    /** 非法模式回落到懒人规则（旧版本残留/手改 prefs 不会炸配置）。 */
    private fun testNormalizeMode() {
        check(
            RoutingRules.normalizeMode(null) == ConfigGen.MODE_RULE,
            "分流规则：mode 为空回落懒人规则"
        )
        check(
            RoutingRules.normalizeMode("") == ConfigGen.MODE_RULE,
            "分流规则：mode 为空串回落懒人规则"
        )
        check(
            RoutingRules.normalizeMode("bogus") == ConfigGen.MODE_RULE,
            "分流规则：非法 mode 回落懒人规则"
        )
        check(
            RoutingRules.normalizeMode(ConfigGen.MODE_GLOBAL) == ConfigGen.MODE_GLOBAL,
            "分流规则：全局代理保持"
        )
        check(
            RoutingRules.normalizeMode(ConfigGen.MODE_DIRECT) == ConfigGen.MODE_DIRECT,
            "分流规则：全局直连保持"
        )
    }

    /** 界面文案：中文、说清楚意思，别只写英文术语。 */
    private fun testLabelsAndDescriptions() {
        check(
            RoutingRules.label(ConfigGen.MODE_RULE).contains("懒人规则"),
            "分流规则：懒人规则的名字是中文"
        )
        check(
            RoutingRules.label(ConfigGen.MODE_RULE).contains("推荐"),
            "分流规则：懒人规则标了推荐"
        )
        check(
            RoutingRules.label(ConfigGen.MODE_GLOBAL) == "全局代理",
            "分流规则：全局代理的名字"
        )
        check(
            RoutingRules.label(ConfigGen.MODE_DIRECT) == "全局直连",
            "分流规则：全局直连的名字"
        )
        val lazy = RoutingRules.describe(ConfigGen.MODE_RULE)
        check(lazy.contains("国内") && lazy.contains("直连"), "分流规则：懒人规则说明写了国内直连")
        check(lazy.contains("国外") && lazy.contains("代理"), "分流规则：懒人规则说明写了国外走代理")
        check(lazy.contains("广告"), "分流规则：懒人规则说明写了广告拦截")
        check(lazy.contains("兜底"), "分流规则：懒人规则说明写了兜底走代理")
        check(
            RoutingRules.describe(ConfigGen.MODE_GLOBAL).contains("所有流量都走代理"),
            "分流规则：全局代理说明写清了所有流量走代理"
        )
        check(
            RoutingRules.describe(ConfigGen.MODE_DIRECT).contains("所有流量都不走代理"),
            "分流规则：全局直连说明写清了所有流量不走代理"
        )
        check(
            RoutingRules.adBlockHint().contains("懒人规则"),
            "分流规则：广告开关说明写了只在懒人规则下生效"
        )
    }

    /** 默认值：懒人规则、广告拦截开（新装 / 没选过就是这套）。 */
    private fun testDefaults() {
        check(RoutingRules.defaultMode() == ConfigGen.MODE_RULE, "分流规则：默认懒人规则")
        check(RoutingRules.DEFAULT_AD_BLOCK, "分流规则：广告拦截默认开")
        check(RoutingRules.PREF_AD_BLOCK == "ad_block", "分流规则：广告开关 prefs 键")
    }

    /** buildConfig 的 4 参数版按广告开关出规则；3 参数版默认广告开（兼容旧调用）。 */
    private fun testBuildConfigUsesAdBlock() {
        val proxies = listOf(mapOf<String, Any?>("name" to "n1", "type" to "vless"))
        val cfgOff = ConfigGen.buildConfig(proxies, ConfigGen.MODE_RULE, true, false)
        check(!cfgOff.contains("CATEGORY-ADS-ALL"), "分流规则：buildConfig 广告关了没拦截")
        check(cfgOff.contains("GEOSITE,CN,DIRECT"), "分流规则：buildConfig 广告关了还有 CN 直连")
        val cfgOn = ConfigGen.buildConfig(proxies, ConfigGen.MODE_RULE, true, true)
        check(cfgOn.contains("CATEGORY-ADS-ALL"), "分流规则：buildConfig 广告开了有拦截")
        val cfgDefault = ConfigGen.buildConfig(proxies, ConfigGen.MODE_RULE, true)
        check(
            cfgDefault.contains("CATEGORY-ADS-ALL"),
            "分流规则：3 参数 buildConfig 默认广告开（兼容旧调用）"
        )
    }
}
