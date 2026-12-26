package com.jcclash

/**
 * 本地网络卡（v2.3.4 新加⑤）+ 网络状态提醒。
 *
 * 显示本机网络信息：Wi-Fi SSID、本机 IP、网关、DNS；
 * 网络变化时提醒一次（Wi-Fi 换了、从 Wi-Fi 切到流量、
 * 断网了），免得代理挂了半天不知道。
 *
 * 读数来源：SSID/IP/DNS 走 Android 的 WifiManager /
 * ConnectivityManager（MoreActivity 里读）；网关解析走
 * /proc/net/route（纯文本解析，可单测）。提醒判定是纯函数：
 * 上次网络指纹 vs 这次，变了就生成提醒文本。
 *
 * 纯 Kotlin（解析与判定），可在 JVM 上单测。
 */
class NetInfo private constructor() {

    /** 一次网络快照。 */
    class Snapshot(
        /** Wi-Fi SSID（没连 Wi-Fi 为 null）。 */
        @JvmField val ssid: String?,
        /** 本机 IP（v4）。 */
        @JvmField val localIp: String?,
        /** 网关。 */
        @JvmField val gateway: String?,
        /** DNS 服务器（多个用逗号连）。 */
        @JvmField val dns: String?,
        /** 联网类型：WIFI / 流量 / 断网。 */
        @JvmField val type: String
    ) {
        /** 指纹：变了就说明网络换了。 */
        fun fingerprint(): String {
            return (type ?: "") + "|" + (ssid ?: "") + "|" +
                (localIp ?: "") + "|" + (gateway ?: "")
        }

        /** 卡片显示文本（中文）。 */
        fun displayText(): String {
            val sb = StringBuilder()
            sb.append("网络：").append(
                when (type) {
                    "WIFI" -> "Wi-Fi"
                    "MOBILE" -> "移动流量"
                    else -> "断网"
                }
            )
            if (!ssid.isNullOrBlank()) sb.append("（").append(ssid).append("）")
            sb.append("\n本机 IP：").append(localIp ?: "未知")
            sb.append("\n网关：").append(gateway ?: "未知")
            sb.append("\nDNS：").append(dns ?: "未知")
            return sb.toString()
        }
    }

    companion object {
        /**
         * 从 /proc/net/route 文本里取默认网关（Destination 为
         * 00000000 的那行，Gateway 列是小端十六进制）。
         * 找不到返回 null。
         */
        @JvmStatic
        fun parseGateway(routeText: String?): String? {
            if (routeText.isNullOrBlank()) return null
            for (line in routeText.lines()) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 3) continue
                if (parts[1] != "00000000") continue
                return hexLeToIp(parts[2])
            }
            return null
        }

        /** 小端十六进制（如 0101A8C0）→ 点分十进制 IP。 */
        @JvmStatic
        fun hexLeToIp(hex: String?): String? {
            if (hex.isNullOrBlank()) return null
            val h = hex.trim()
            if (h.length != 8) return null
            return try {
                val b0 = h.substring(6, 8).toInt(16)
                val b1 = h.substring(4, 6).toInt(16)
                val b2 = h.substring(2, 4).toInt(16)
                val b3 = h.substring(0, 2).toInt(16)
                "$b0.$b1.$b2.$b3"
            } catch (e: Exception) {
                null
            }
        }

        /**
         * 网络变化提醒：指纹变了返回提醒文本，没变返回 null。
         * 断网单独提醒（代理肯定不通了）。
         */
        @JvmStatic
        fun changeNotice(prev: Snapshot?, cur: Snapshot?): String? {
            if (cur == null) return null
            if (prev == null) return null
            if (prev.fingerprint() == cur.fingerprint()) return null
            if (cur.type == "NONE") return "断网了：代理也跟着不通，等联网了再试"
            val from = if (prev.type == "WIFI") "Wi-Fi" + (prev.ssid ?: "")
                else if (prev.type == "MOBILE") "移动流量" else "断网"
            val to = if (cur.type == "WIFI") "Wi-Fi" + (cur.ssid ?: "")
                else if (cur.type == "MOBILE") "移动流量" else "断网"
            return "网络从 $from 换到 $to，代理状态可能变了，留意一下"
        }
    }
}
