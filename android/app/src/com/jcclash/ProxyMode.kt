package com.jcclash

/**
 * 系统代理 / TUN 双模式（v2.3.4 新加④）。
 *
 * 两种模式：
 * - TUN 模式（默认）：VpnService 建 TUN 通道，全机流量都走代理，
 *   最彻底，WebRTC 也不漏；
 * - 代理模式：不建 TUN，只起 mihomo 核心，本机开 HTTP/SOCKS5
 *   代理端口（mixed-port 7890，配置里一直有）：浏览器 / 其他
 *   App 把代理指向 127.0.0.1:7890 就能用；不走 7890 的流量不
 *   经过代理。
 *
 * 诚实边界：安卓上“全局系统代理”需要系统权限，普通 App 改不了，
 * 所以做不到 iOS 那种一键全局代理——本模式就是“本机代理端口 +
 * 分应用走代理”的组合：想让某个 App 走代理，用“分应用指定节点”
 * 或在该 App 里填 127.0.0.1:7890；系统级全局代理做不了，
 * 界面上会明说，不假装。
 *
 * 纯 Kotlin（模式判定与端口说明），可在 JVM 上单测；
 * 模式切换的接线在 MainActivity / MiniVpnService。
 */
class ProxyMode private constructor() {
    enum class Mode(val label: String) {
        TUN("TUN 模式"),
        PROXY("代理模式")
    }

    companion object {
        /** prefs 键：代理模式（tun / proxy）。 */
        const val PREF_MODE = "proxy_mode"

        /** 本机代理端口（与 ConfigGen.MIXED_PORT 一致）。 */
        const val LOCAL_PORT = 7890

        @JvmStatic
        fun modeFrom(raw: String?): Mode {
            return if (raw?.trim()?.lowercase() == "proxy") Mode.PROXY else Mode.TUN
        }

        /** 模式说明（中文，界面上直接显示）。 */
        @JvmStatic
        fun describe(mode: Mode): String {
            return when (mode) {
                Mode.TUN -> "TUN 模式：全机流量都走代理，最彻底"
                Mode.PROXY -> "代理模式：不建 TUN，本机开 127.0.0.1:7890 代理端口；" +
                    "浏览器或其他 App 填这个地址就能用。安卓改不了全局系统代理，" +
                    "不走这个端口的流量不经过代理"
            }
        }

        /** 代理模式的端口提示（浏览器 / 其他 App 里填这个）。 */
        @JvmStatic
        fun proxyAddressText(): String {
            return "HTTP/SOCKS5 代理：127.0.0.1:" + LOCAL_PORT
        }
    }
}
