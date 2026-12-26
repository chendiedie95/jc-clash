package com.jcclash

/**
 * 节点协议文案（纯逻辑；节点卡片右边的协议徽章用这套短写法）。
 *
 * 标签用效果图里的短写法：Hy2（不是 Hysteria2）、SS（不是
 * Shadowsocks）。主界面上的协议筛选胶囊 v2.3.1 已撤掉（选节点时
 * 看卡片上的徽章就行），这里只剩徽章显示要用的 labelFor/typeOf；
 * presentProtocols / matches 等筛选逻辑已随胶囊一起删掉。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class ProtocolFilter private constructor() {
    companion object {
        /** 未知协议的徽章文案。 */
        const val OTHER = "其他"

        /** 订阅里 type 字段（小写）→ 徽章文案。 */
        @JvmStatic
        fun labelFor(type: String?): String {
            return when (type?.trim()?.lowercase()) {
                "vless" -> "VLESS"
                "hysteria2" -> "Hy2"
                "trusttunnel" -> "TT"
                "tailscale" -> "Tailscale"
                "vmess" -> "VMess"
                "anytls" -> "AnyTLS"
                "ss", "shadowsocks" -> "SS"
                "trojan" -> "Trojan"
                "tuic" -> "TUIC"
                "socks5", "socks" -> "SOCKS5"
                "http" -> "HTTP"
                else -> OTHER
            }
        }

        /** 一条代理节点（SubParser 解析出的 map）的协议类型（小写）。 */
        @JvmStatic
        fun typeOf(proxy: Map<String, Any?>?): String {
            return proxy?.get("type")?.toString()?.trim()?.lowercase() ?: ""
        }
    }
}
