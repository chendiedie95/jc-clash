package com.jcclash

/**
 * 场景预设一键切（v2.3.4 追加④）。
 *
 * 三个预设，一键切换，不用懂参数：
 * - 均衡：懒人规则 + 自动选最快 + 广告拦截开，日常用；
 * - 抗封锁：懒人规则 + 故障切换组 + DoH 加密 DNS + 广告拦截开，
 *   封锁严、节点老掉线的时候用；
 * - 游戏低延迟：懒人规则 + 自动选最快 + 游戏加速开（切最低延迟
 *   节点），打游戏前点一下。
 *
 * 预设只改这几项 prefs（mode / ad_block / dns_kind / dns_servers /
 * game_boost_active / 优先策略组），改完重启代理生效。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class ScenePresets private constructor() {

    enum class Preset(val label: String, val desc: String) {
        BALANCED("均衡", "日常用：国内直连、国外走代理、广告拦截"),
        ANTI_BLOCK("抗封锁", "节点老掉线时用：故障切换 + 加密 DNS"),
        GAME("游戏低延迟", "打游戏前点一下：切最低延迟节点")
    }

    /** 一个预设对应的设置。 */
    class PresetConfig(
        /** 分流模式（rule/global/direct）。 */
        @JvmField val mode: String,
        /** 广告拦截开/关。 */
        @JvmField val adBlock: Boolean,
        /** 优先策略组类型（url-test / fallback / 空=不指定）。 */
        @JvmField val groupType: String,
        /** DNS 类型（DOH/DOT/PLAIN/空=不改）。 */
        @JvmField val dnsKind: String?,
        /** DNS 地址（与 dnsKind 配对）。 */
        @JvmField val dnsServers: String?,
        /** 游戏加速开/关。 */
        @JvmField val gameBoost: Boolean,
        /** 一句话说明。 */
        @JvmField val note: String
    )

    companion object {
        @JvmStatic
        fun presetFrom(raw: String?): Preset? = when (raw?.trim()) {
            "balanced", "均衡" -> Preset.BALANCED
            "anti_block", "抗封锁" -> Preset.ANTI_BLOCK
            "game", "游戏低延迟" -> Preset.GAME
            else -> null
        }

        /** 预设 → 具体设置（纯函数，可单测）。 */
        @JvmStatic
        fun configFor(preset: Preset?): PresetConfig {
            return when (preset) {
                Preset.ANTI_BLOCK -> PresetConfig(
                    ConfigGen.MODE_RULE, true, "fallback",
                    "DOH", "https://dns.cloudflare.com/dns-query",
                    false,
                    "已切到抗封锁：故障切换组 + Cloudflare DoH，节点挂了自动换下一个"
                )
                Preset.GAME -> PresetConfig(
                    ConfigGen.MODE_RULE, true, "url-test",
                    null, null,
                    true,
                    "已切到游戏低延迟：自动选最快 + 游戏加速开，重启代理后生效"
                )
                else -> PresetConfig(
                    ConfigGen.MODE_RULE, true, "url-test",
                    null, null,
                    false,
                    "已切到均衡：懒人规则 + 自动选最快 + 广告拦截"
                )
            }
        }

        /** 预设列表（界面上按这个顺序摆）。 */
        @JvmStatic
        fun all(): List<Preset> {
            return listOf(Preset.BALANCED, Preset.ANTI_BLOCK, Preset.GAME)
        }
    }
}
