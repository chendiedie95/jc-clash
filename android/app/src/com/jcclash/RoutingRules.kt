package com.jcclash

/**
 * 分流规则的选择逻辑（纯 Kotlin，不依赖 Android API，可在 JVM 上单测）。
 *
 * 三档（存在 prefs 的 "mode" 里，默认懒人规则）：
 * - 懒人规则（rule，推荐）：参考小火箭懒人规则的通行做法——
 *   广告域名先拦截（REJECT 放最前面，不然会被国内直连规则先匹配放行）、
 *   国内域名/国内 IP 直连、其余兜底走代理。规则顺序即优先级（首条命中即停）。
 *   广告拦截用的 GEOSITE,CATEGORY-ADS-ALL 来自 MetaCubeX/meta-rules-dat
 *   的 category-ads-all 分类（公开聚合的广告域名列表，随 APK 打包的
 *   geosite.dat 里自带，不用 App 自己编域名列表）。
 * - 全局代理（global）：所有流量都走代理。
 * - 全局直连（direct）：所有流量都不走代理。
 *
 * 广告拦截是单独的开关（prefs "ad_block"，默认开）：只在懒人规则下
 * 生效；关了就不拦广告，其余分流不变。全局代理/全局直连下规则本身
 * 被核心忽略，广告开关不起作用。
 */
class RoutingRules private constructor() {

    companion object {
        /** 广告拦截开关的 prefs 键。 */
        const val PREF_AD_BLOCK = "ad_block"

        /** 广告拦截默认开。 */
        const val DEFAULT_AD_BLOCK = true

        /** 默认分流规则：懒人规则。 */
        @JvmStatic
        fun defaultMode(): String = ConfigGen.MODE_RULE

        /** mode 非法（旧版本残留/手改）时回落到懒人规则。 */
        @JvmStatic
        fun normalizeMode(mode: String?): String {
            return if (mode == ConfigGen.MODE_RULE ||
                mode == ConfigGen.MODE_GLOBAL ||
                mode == ConfigGen.MODE_DIRECT
            ) {
                mode
            } else {
                ConfigGen.MODE_RULE
            }
        }

        /**
         * 按模式 + Geo 数据库状态 + 广告开关，算出要写进 config.yaml 的 rules。
         * - rule + Geo 就绪 + 广告开：完整规则（含广告拦截）。
         * - rule + Geo 就绪 + 广告关：完整规则去掉广告拦截那条。
         * - rule + Geo 缺失：保底规则（只有 MATCH,PROXY），保证核心一定能起来。
         * - global / direct：规则内容不重要（核心按 mode 字段走），保持保底规则。
         */
        @JvmStatic
        fun rulesFor(mode: String, geoReady: Boolean, adBlock: Boolean): List<String> {
            val m = normalizeMode(mode)
            if (m != ConfigGen.MODE_RULE || !geoReady) {
                return ConfigGen.RULES_FALLBACK
            }
            return if (adBlock) ConfigGen.RULES_FULL else ConfigGen.RULES_NO_ADS
        }

        /** 三档在界面上显示的名字（中文，不只写英文术语）。 */
        @JvmStatic
        fun label(mode: String): String {
            return when (normalizeMode(mode)) {
                ConfigGen.MODE_GLOBAL -> "全局代理"
                ConfigGen.MODE_DIRECT -> "全局直连"
                else -> "懒人规则（推荐）"
            }
        }

        /** 三档一句话说明（写清楚是啥意思）。 */
        @JvmStatic
        fun describe(mode: String): String {
            return when (normalizeMode(mode)) {
                ConfigGen.MODE_GLOBAL ->
                    "全局代理：所有流量都走代理，国内网站也会绕一圈"
                ConfigGen.MODE_DIRECT ->
                    "全局直连：所有流量都不走代理，相当于暂停代理"
                else ->
                    "懒人规则：国内网站直连、国外走代理、广告拦截、兜底走代理"
            }
        }

        /** 广告拦截开关下面的说明。 */
        @JvmStatic
        fun adBlockHint(): String {
            return "拦截常见广告域名；只在懒人规则下生效，关了就不拦"
        }
    }
}
