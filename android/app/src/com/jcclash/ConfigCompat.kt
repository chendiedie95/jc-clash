package com.jcclash

import org.yaml.snakeyaml.Yaml

/**
 * 配置兼容（v2.3.7，第 2 项；照 FlClash 的做法）。
 *
 * 核心吃 Clash YAML 文本，不认识的键显式忽略并留一句话说明
 * （写进诊断/日志，让用户看得到），不要静默丢掉或报错——
 * 用户从别的客户端 / 订阅迁移过来不会懵。
 *
 * 注意：JCGo 的核心是 mihomo，不是 FlClash 的 Concord。
 * 这里的“不认识”是指 mihomo 不认识的顶层键；mihomo 自己的键
 * （mixed-port、external-controller、tun、sniffer 等）都在
 * KNOWN_KEYS 里，不会误报。FlClash/Concord 专有键
 * （clash-for-android、mesh、geodata-loader 等）会单独给一句
 * 说明，告诉用户那是别的核心的键、本核心不用。
 *
 * 接线：SubParser.parse 解析订阅 YAML 时顺手调 check()，
 * 忽略的键记进 ParseResult.ignoredKeys，界面/诊断里能看到；
 * 用户导入整份 Clash 配置时也一样。校验本身不拦启动：
 * 键不认识只影响那一项功能，核心照常起。
 *
 * 纯 Kotlin（snakeyaml），可在 JVM 上单测。
 */
class ConfigCompat private constructor() {

    /** 一个被忽略的键 + 给用户看的一句话说明。 */
    class IgnoredKey(
        @JvmField val key: String,
        @JvmField val note: String
    )

    /** 一次检查的结果。 */
    class CheckResult(
        @JvmField val ignored: List<IgnoredKey>,
        /** YAML 本身解析失败时的错误（null 表示解析成功）。 */
        @JvmField val parseError: String?
    )

    companion object {
        /** mihomo / Clash 认识的顶层键（mihomo v1.19.x 的配置面）。 */
        @JvmField
        val KNOWN_KEYS: Set<String> = setOf(
            "mixed-port", "port", "socks-port", "redir-port", "tproxy-port",
            "bind-address", "allow-lan", "mode", "log-level", "ipv6",
            "external-controller", "external-ui", "external-controller-pipe",
            "external-controller-unix", "secret", "authentication",
            "skip-auth-prefixes", "lan-allowed-ips", "lan-inbound-ips",
            "dns", "proxies", "proxy-groups", "proxy-providers",
            "rules", "rule-providers", "tun", "sniffer", "sniffing",
            "geodata-mode", "geoip-format",
            "profile", "listeners", "experimental",
            "interface-name", "routing-mark", "find-process-mode",
            "unified-delay", "tcp-concurrent", "global-client-fingerprint",
            "keep-alive-idle", "keep-alive-interval", "disable-keep-alive",
            "host", "ipv6-timeout", "udp-timeout", "connection-timeout",
            "dialer", "ntp", "mitm", "script", "sub-rules"
        )

        /** 别的核心专有键：认识它是哪家的，给一句专属说明。 */
        private val FOREIGN_KEYS: Map<String, String> = mapOf(
            "clash-for-android" to "这是 Clash for Android 的键，本核心不用，已忽略",
            "mesh" to "这是 FlClash 组网（Tailscale）的键，本核心不用，已忽略",
            "tailscale" to "这是 Tailscale 组网的键，本核心不用，已忽略",
            "geodata-loader" to "这是 FlClash 的键，本核心不用，已忽略",
            "geosite-matcher" to "这是 FlClash 的键，本核心不用，已忽略",
            "lgbm-update-interval" to "这是 FlClash 智能选路的键，本核心不用，已忽略",
            "etag-support" to "这是 FlClash 的键，本核心不用，已忽略",
            "external-controller-tls" to "这是 FlClash 的键，本核心不用，已忽略"
        )

        /** 默认说明：不认识的键通用说法。 */
        const val DEFAULT_NOTE = "核心不认识这个键，已忽略（不影响启动）"

        /** 检查一份 YAML 文本的顶层键，返回被忽略的键 + 说明。 */
        @JvmStatic
        fun check(yamlText: String?): CheckResult {
            if (yamlText.isNullOrBlank()) {
                return CheckResult(emptyList(), "配置为空")
            }
            val root: Any? = try {
                Yaml().load<Any?>(yamlText)
            } catch (e: Exception) {
                return CheckResult(emptyList(), e.message ?: "YAML 解析失败")
            }
            if (root == null) return CheckResult(emptyList(), "配置为空")
            if (root !is Map<*, *>) {
                return CheckResult(emptyList(), "配置顶层不是键值对")
            }
            val ignored = ArrayList<IgnoredKey>()
            for (k in root.keys) {
                val key = k?.toString() ?: continue
                if (KNOWN_KEYS.contains(key)) continue
                val foreign = FOREIGN_KEYS[key]
                if (foreign != null && foreign.isNotEmpty()) {
                    ignored.add(IgnoredKey(key, foreign))
                } else {
                    ignored.add(IgnoredKey(key, DEFAULT_NOTE))
                }
            }
            return CheckResult(ignored, null)
        }

        /** 检查结果拼成给用户看的一段话（诊断/日志里显示，无忽略返回 ""）。 */
        @JvmStatic
        fun formatNotes(result: CheckResult): String {
            if (result.parseError != null) return "配置解析失败：" + result.parseError
            if (result.ignored.isEmpty()) return ""
            val sb = StringBuilder()
            for ((i, ig) in result.ignored.withIndex()) {
                if (i > 0) sb.append("；")
                sb.append(ig.key).append("：").append(ig.note)
            }
            return sb.toString()
        }

        /** 只取被忽略的键名（单测/界面列表用）。 */
        @JvmStatic
        fun ignoredKeys(result: CheckResult): List<String> {
            return result.ignored.map { it.key }
        }
    }
}
