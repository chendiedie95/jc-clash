package com.jcclash

/**
 * 时区 / 语言自动对齐出口 + WebRTC 防泄漏（v2.3.4 追加⑥）。
 *
 * 做法（诚实边界）：
 * - 时区/语言：按出口国家码给出建议值（IANA 时区 + Accept-Language），
 *   用户点一下就把本机 App 内的显示时区/语言切过去；App 改不了
 *   系统时区，系统那层要用户自己在设置里改，这里只改 App 内
 *   显示与发给网站的语言头（走代理的请求自带出口 IP，网站按 IP
 *   判定地区，语言头对齐只是减少“IP 在美国、语言是中文”这种
 *   穿帮信号）；
 * - WebRTC 防泄漏：App 本身不控制浏览器的 WebRTC；TUN 模式下
 *   全部流量（含 WebRTC 的 STUN）都走代理，真实 IP 不会从
 *   WebRTC 漏出去——所以这里只做“风险判定 + 提醒”：TUN 开着
 *   就是低风险，代理模式（只走 7890 端口）下浏览器直连的
 *   WebRTC 可能绕过代理，就是高风险，要提醒用户。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class ExitAlign private constructor() {
    companion object {
        /** 常见出口国家的时区与语言（IANA 时区 + BCP 47 语言）。 */
        private val BY_COUNTRY = mapOf(
            "US" to Pair("America/New_York", "en-US"),
            "JP" to Pair("Asia/Tokyo", "ja-JP"),
            "SG" to Pair("Asia/Singapore", "en-SG"),
            "HK" to Pair("Asia/Hong_Kong", "zh-HK"),
            "TW" to Pair("Asia/Taipei", "zh-TW"),
            "GB" to Pair("Europe/London", "en-GB"),
            "DE" to Pair("Europe/Berlin", "de-DE"),
            "FR" to Pair("Europe/Paris", "fr-FR"),
            "KR" to Pair("Asia/Seoul", "ko-KR"),
            "CA" to Pair("America/Toronto", "en-CA"),
            "AU" to Pair("Australia/Sydney", "en-AU"),
            "NL" to Pair("Europe/Amsterdam", "nl-NL"),
            "RU" to Pair("Europe/Moscow", "ru-RU"),
            "IN" to Pair("Asia/Kolkata", "en-IN"),
            "BR" to Pair("America/Sao_Paulo", "pt-BR"),
            "CN" to Pair("Asia/Shanghai", "zh-CN")
        )

        /** 出口国家 → 建议时区（IANA），没有的返回 null。 */
        @JvmStatic
        fun timezoneFor(countryCode: String?): String? {
            if (countryCode.isNullOrBlank()) return null
            return BY_COUNTRY[countryCode.uppercase()]?.first
        }

        /** 出口国家 → 建议语言（BCP 47），没有的返回 null。 */
        @JvmStatic
        fun languageFor(countryCode: String?): String? {
            if (countryCode.isNullOrBlank()) return null
            return BY_COUNTRY[countryCode.uppercase()]?.second
        }

        /** WebRTC 泄漏风险：TUN 开着低风险，代理模式高风险。 */
        @JvmStatic
        fun webrtcRisk(tunOn: Boolean): String {
            return if (tunOn) {
                "低：TUN 模式下全部流量（含 WebRTC）都走代理，真实 IP 不会漏"
            } else {
                "高：代理模式只接管走 7890 端口的流量，浏览器 WebRTC 可能直连暴露真实 IP；打视频/语音前建议切回 TUN 模式"
            }
        }

        /** 对齐建议文本（中文，一行一个）。 */
        @JvmStatic
        fun alignSummary(exitCountry: String?, tunOn: Boolean): String {
            val sb = StringBuilder()
            val cc = exitCountry?.uppercase()
            if (cc.isNullOrBlank()) {
                sb.append("出口地区未知，先跑一次泄漏检查\n")
            } else {
                sb.append("出口在").append(LeakCheck.countryName(cc)).append("\n")
                val tz = timezoneFor(cc)
                val lang = languageFor(cc)
                if (tz != null) sb.append("建议时区：").append(tz).append("\n")
                if (lang != null) sb.append("建议语言：").append(lang).append("\n")
            }
            sb.append("WebRTC：").append(webrtcRisk(tunOn))
            return sb.toString()
        }
    }
}
