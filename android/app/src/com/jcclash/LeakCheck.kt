package com.jcclash

/**
 * 一键泄漏 / 解锁健康卡（v2.3.4 追加①）。
 *
 * 一次查清：
 * - 出口 IP 与地区（走 ip-api.com 查出口看到的 IP 和国家）；
 * - DNS 地区（走 Cloudflare trace 看 DNS 出口的地区码）；
 * - IPv6 泄漏（本机有没有 IPv6 地址、出口是不是 IPv6）；
 * - IP 和 DNS 地区对不上就标出来（比如 IP 在美国、DNS 在中国，
 *   说明 DNS 没走代理、在泄漏）；
 * - Google / YouTube / ChatGPT 眼里你在哪：分别读这三家的
 *   区域信号（Google 首页重定向的国家域名、YouTube 页面的
 *   countryCode、响应的 cf-ipcountry 头），读不到就写“未知”，
 *   绝不编一个地区出来。
 *
 * 查的过程只读这几个公开端点返回的地区码，不登录、不传任何
 * 个人信息；结果只显示在界面上，不上传、不存盘。
 *
 * 纯 Kotlin（解析与判定），可在 JVM 上单测；真正发请求在
 * MoreActivity 的后台线程里做。
 */
class LeakCheck private constructor() {

    /** 一次健康检查的结果。 */
    class Report(
        /** 出口 IP（查不到为 null）。 */
        @JvmField val exitIp: String?,
        /** 出口 IP 的国家码（US/JP…，查不到为 null）。 */
        @JvmField val ipCountry: String?,
        /** DNS 出口的国家码（查不到为 null）。 */
        @JvmField val dnsCountry: String?,
        /** 本机是否有 IPv6 地址。 */
        @JvmField val hasIpv6: Boolean,
        /** 各服务眼里的地区：服务名 → 国家码（未知为 null）。 */
        @JvmField val serviceRegions: Map<String, String?>,
        /** 发现的问题（中文，每条一句话）。 */
        @JvmField val issues: List<String>
    ) {
        /** 全绿：没发现任何问题。 */
        fun healthy(): Boolean = issues.isEmpty()

        /** 一句话总结。 */
        fun summary(): String {
            if (healthy()) {
                val where = ipCountry ?: "未知地区"
                return "健康：出口 $where" +
                    (if (exitIp != null) "（$exitIp）" else "") +
                    "，DNS 地区一致，没发现泄漏"
            }
            return "发现 " + issues.size + " 个问题：" + issues.joinToString("；")
        }
    }

    companion object {
        /** 出口 IP 查询端点（ip-api.com，免费、无需 key）。 */
        const val URL_IP_API = "http://ip-api.com/json/?fields=status,countryCode,query"

        /** DNS 地区端点（Cloudflare trace，返回 loc=XX）。 */
        const val URL_CF_TRACE = "https://www.cloudflare.com/cdn-cgi/trace"

        /** 三家服务的区域信号端点。 */
        const val URL_GOOGLE = "https://www.google.com"
        const val URL_YOUTUBE = "https://www.youtube.com"
        const val URL_CHATGPT = "https://chatgpt.com"

        /** 从 ip-api.com 的 JSON 里取 countryCode 与 query（IP）。 */
        @JvmStatic
        fun parseIpApi(json: String?): Pair<String?, String?> {
            if (json.isNullOrBlank()) return Pair(null, null)
            val ip = Regex("\"query\"\\s*:\\s*\"([^\"]+)\"").find(json)
                ?.groupValues?.getOrNull(1)
            val cc = Regex("\"countryCode\"\\s*:\\s*\"([^\"]+)\"").find(json)
                ?.groupValues?.getOrNull(1)
            return Pair(ip, cc)
        }

        /** 从 Cloudflare trace 文本里取 loc=XX。 */
        @JvmStatic
        fun parseCfTrace(text: String?): String? {
            if (text.isNullOrBlank()) return null
            for (line in text.lines()) {
                val t = line.trim()
                if (t.startsWith("loc=")) {
                    val v = t.substringAfter("=").trim()
                    if (v.length == 2) return v.uppercase()
                }
            }
            return null
        }

        /** 从 Google 首页重定向的 Location 头取国家域名（google.co.jp → JP）。 */
        @JvmStatic
        fun parseGoogleRedirect(location: String?): String? {
            if (location.isNullOrBlank()) return null
            val m = Regex("google\\.([a-z]{2,3})(\\.[a-z]{2})?/").find(location.lowercase())
                ?: return null
            val tld = m.groupValues[1]
            return when (tld) {
                "com" -> null // google.com 本身不说明地区
                "co" -> when (m.groupValues[2]) {
                    ".jp" -> "JP"
                    ".uk" -> "GB"
                    ".kr" -> "KR"
                    ".in" -> "IN"
                    ".au" -> "AU"
                    ".nz" -> "NZ"
                    ".za" -> "ZA"
                    else -> null
                }
                "jp" -> "JP"
                "de" -> "DE"
                "fr" -> "FR"
                "hk" -> "HK"
                "tw" -> "TW"
                "sg" -> "SG"
                "ca" -> "CA"
                "au" -> "AU"
                "br" -> "BR"
                "mx" -> "MX"
                "ru" -> "RU"
                "nl" -> "NL"
                "it" -> "IT"
                "es" -> "ES"
                "kr" -> "KR"
                "in" -> "IN"
                else -> null
            }
        }

        /** 从 YouTube 首页 HTML 里取 "countryCode":"XX"。 */
        @JvmStatic
        fun parseYoutubeCountry(html: String?): String? {
            if (html.isNullOrBlank()) return null
            return Regex("\"countryCode\"\\s*:\\s*\"([A-Z]{2})\"").find(html)
                ?.groupValues?.getOrNull(1)
        }

        /** 国家码转中文名（常见国家；没有的返回原码）。 */
        @JvmStatic
        fun countryName(code: String?): String {
            if (code.isNullOrBlank()) return "未知"
            return when (code.uppercase()) {
                "US" -> "美国"
                "JP" -> "日本"
                "SG" -> "新加坡"
                "HK" -> "香港"
                "TW" -> "台湾"
                "GB" -> "英国"
                "DE" -> "德国"
                "FR" -> "法国"
                "KR" -> "韩国"
                "CA" -> "加拿大"
                "AU" -> "澳大利亚"
                "NL" -> "荷兰"
                "RU" -> "俄罗斯"
                "IN" -> "印度"
                "BR" -> "巴西"
                "CN" -> "中国"
                else -> code.uppercase()
            }
        }

        /**
         * 汇总成报告（纯判定，可单测）：
         * - IP 与 DNS 国家对不上 → 泄漏嫌疑；
         * - 有 IPv6 地址 → 提醒（TUN 下 IPv6 流量也走代理才不算泄漏，
         *   这里只提醒检查，不断言）；
         * - 各服务地区与出口地区不一致 → 标出来。
         */
        @JvmStatic
        fun buildReport(
            exitIp: String?, ipCountry: String?, dnsCountry: String?,
            hasIpv6: Boolean, serviceRegions: Map<String, String?>
        ): Report {
            val issues = ArrayList<String>()
            if (exitIp == null || ipCountry == null) {
                issues.add("出口 IP 查不到（可能没联网或查询被拦）")
            }
            if (ipCountry != null && dnsCountry != null && ipCountry != dnsCountry) {
                issues.add(
                    "IP 在" + countryName(ipCountry) + "、DNS 在" +
                        countryName(dnsCountry) + "，地区对不上，DNS 可能没走代理"
                )
            }
            if (dnsCountry == null && ipCountry != null) {
                issues.add("DNS 地区查不到，无法确认 DNS 有没有走代理")
            }
            if (hasIpv6) {
                issues.add("本机有 IPv6 地址：确认 IPv6 流量也走了代理，否则会泄漏真实地址")
            }
            for ((service, region) in serviceRegions) {
                if (region != null && ipCountry != null && region != ipCountry) {
                    issues.add(
                        service + "眼里的地区是" + countryName(region) +
                            "，和出口 " + countryName(ipCountry) + "不一致"
                    )
                }
            }
            return Report(exitIp, ipCountry, dnsCountry, hasIpv6, serviceRegions, issues)
        }
    }
}
