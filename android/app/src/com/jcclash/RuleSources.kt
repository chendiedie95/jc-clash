package com.jcclash

/**
 * 规则数据接 Loyalsoldier + meta-rules-dat（并入“规则订阅自动更新”）。
 *
 * 规则订阅（geosite.dat / geoip.metadb）原来只从
 * MetaCubeX/meta-rules-dat 拉；现在多一个源可选：
 * - meta-rules-dat（默认）：MetaCubeX 维护，分类最全；
 * - Loyalsoldier（Loyalsoldier/v2ray-rules-dat）：老牌规则源，
 *   geosite.dat 结构相同，换源不用改配置生成逻辑。
 *
 * lite 版（给老机器省内存）：规则只引用 CN / JP 两个分类
 * （GEOSITE,CN、GEOSITE,JP、GEOIP,CN、GEOIP,JP），不引
 * 广告分类与全量国外分类；注意——geo 数据库文件本身还是
 * 整份下载（mihomo 要整份文件才能起），lite 省的是运行
 * 时规则匹配的量与内存占用，不是下载体积；真想再省，等
 * 上游出分国家的拆分文件再接。
 *
 * 本文件只放源定义与 lite 规则集；下载任务走 RuleUpdate
 * （v2.3.5 已接线：RuleUpdateService 每天检查一次，哈希比对、
 * 失败保留旧缓存），入口在“更多”的规则源对话框与规则订阅更新按钮。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class RuleSources private constructor() {

    /** 一个规则源。 */
    class Source(
        /** 源 id（存 prefs 用）。 */
        @JvmField val id: String,
        /** 中文名。 */
        @JvmField val label: String,
        /** GitHub 仓库。 */
        @JvmField val repo: String
    ) {
        /** 该源 geosite.dat 的下载地址（latest release）。 */
        fun geositeUrl(): String {
            return "https://github.com/" + repo + "/releases/download/latest/geosite.dat"
        }

        /**
         * 该源 geoip 文件的下载地址。
         * - MetaCubeX：geoip.metadb（App 用的就是 metadb 格式）；
         * - Loyalsoldier：没有 geoip.metadb，只有 geoip.dat，格式与
         *   App 用的 metadb 不一样，返回 null 表示该源不更新 geoip，
         *   只更新 geosite.dat，geoip 仍用 MetaCubeX 的文件，不混格式。
         */
        fun geoipUrl(): String? {
            return if (id == "meta") {
                "https://github.com/" + repo + "/releases/download/latest/geoip.metadb"
            } else {
                null
            }
        }

        /** 该源要更新的 geoip 文件名（没有返回 null，见 geoipUrl）。 */
        fun geoipFile(): String? {
            return if (id == "meta") SyncShare.GEOIP_FILE else null
        }
    }

    companion object {
        /** prefs 键：规则源（meta / loyalsoldier）。 */
        const val PREF_SOURCE = "rule_source"

        /** prefs 键：lite 版开关。 */
        const val PREF_LITE = "rule_lite"

        @JvmStatic
        fun allSources(): List<Source> {
            return listOf(
                Source("meta", "MetaCubeX（默认）", "MetaCubeX/meta-rules-dat"),
                Source("loyalsoldier", "Loyalsoldier", "Loyalsoldier/v2ray-rules-dat")
            )
        }

        @JvmStatic
        fun sourceById(id: String?): Source {
            return allSources().find { it.id == id } ?: allSources()[0]
        }

        /**
         * lite 版规则集：只含 CN / JP 分类（国内直连 + 日本走代理
         * 的最小集），其余一律兜底走代理；完整版走
         * RoutingRules.rulesFor 的完整规则。
         */
        @JvmStatic
        fun liteRules(): List<String> {
            return listOf(
                "GEOSITE,CN,DIRECT",
                "GEOIP,CN,DIRECT",
                "GEOSITE,JP,PROXY",
                "GEOIP,JP,PROXY",
                "MATCH,PROXY"
            )
        }

        /** lite 版规则里引用的分类（供界面显示“只含 CN/JP”）。 */
        @JvmStatic
        fun liteCategories(): List<String> {
            return listOf("GEOSITE,CN", "GEOIP,CN", "GEOSITE,JP", "GEOIP,JP")
        }
    }
}
