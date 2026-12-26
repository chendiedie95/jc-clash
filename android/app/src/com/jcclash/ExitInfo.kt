package com.jcclash

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.regex.Pattern

/**
 * 出口信息：当前出口 IP 的国家、运营商。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 查的是公开接口 ipinfo.io（走本机代理去查，看到的就是出口 IP），
 * 查不到就留空、不报错。IP 默认只显示一部分（IPv4 藏最后一段，
 * IPv6 只留前两段），不完整展示。
 *
 * 由 ExitInfo.java 迁移而来：类名、包名、公开接口不变。
 * Result 的字段加了 @JvmField：Java 调用方直接读 r.country / r.org。
 */
class ExitInfo private constructor() {

    class Result(
        /** 掩码后的 IP，如 1.2.3.*。 */
        @JvmField val maskedIp: String,
        /** 国家中文名，如 美国；查不到为空。 */
        @JvmField val country: String,
        /** 运营商，如 AS55990 Hostinger；查不到为空。 */
        @JvmField val org: String,
        /** 是否查到。 */
        @JvmField val ok: Boolean
    )

    companion object {
        private const val API_URL = "https://ipinfo.io/json"
        private const val API_HOST = "ipinfo.io"
        private val IP_PATTERN = Pattern.compile("\"ip\"\\s*:\\s*\"([^\"]+)\"")
        private val COUNTRY_PATTERN = Pattern.compile("\"country\"\\s*:\\s*\"([^\"]+)\"")
        private val ORG_PATTERN = Pattern.compile("\"org\"\\s*:\\s*\"([^\"]+)\"")

        /** 联网记录写到哪里（App 启动时设为 getFilesDir()，null 表示不记）。 */
        @Volatile
        private var logDir: java.io.File? = null

        @JvmStatic
        fun setLogDir(dir: java.io.File?) {
            logDir = dir
        }

        /**
         * 走代理查一次出口信息。proxyHost 为 null 表示直连（测试用）。
         * 阻塞调用，只能在后台线程里用；任何失败都返回 ok=false，不抛异常。
         * 只连白名单里的 ipinfo.io，其他地址直接拒绝。
         */
        @JvmStatic
        fun fetch(proxyHost: String?, proxyPort: Int, timeoutMs: Int): Result {
            try {
                NetGuard.check(API_HOST)
            } catch (e: NetGuard.BlockedException) {
                NetGuard.recordBlocked(logDir, "出口查询", API_HOST)
                return Result("", "", "", false)
            }
            var conn: HttpURLConnection? = null
            try {
                val url = URL(API_URL)
                conn = if (proxyHost != null) {
                    val proxy = Proxy(
                        Proxy.Type.HTTP,
                        InetSocketAddress(proxyHost, proxyPort)
                    )
                    url.openConnection(proxy) as HttpURLConnection
                } else {
                    url.openConnection() as HttpURLConnection
                }
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "JCClash")
                if (conn.responseCode != 200) {
                    NetGuard.record(logDir, "出口查询", API_HOST, "失败 HTTP " + conn.responseCode)
                    return Result("", "", "", false)
                }
                val sb = StringBuilder()
                BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) sb.append(line)
                }
                NetGuard.record(logDir, "出口查询", API_HOST, "成功")
                return parse(sb.toString())
            } catch (ignored: Exception) {
                NetGuard.record(logDir, "出口查询", API_HOST, "失败")
                return Result("", "", "", false)
            } finally {
                conn?.disconnect()
            }
        }

        /** 解析 ipinfo.io 返回的 JSON（只取 ip / country / org 三个字段）。 */
        @JvmStatic
        fun parse(json: String?): Result {
            if (json == null) return Result("", "", "", false)
            val ip = extract(json, IP_PATTERN)
            val country = extract(json, COUNTRY_PATTERN)
            val org = extract(json, ORG_PATTERN)
            if (ip.isEmpty()) return Result("", "", "", false)
            return Result(maskIp(ip), countryName(country), org, true)
        }

        /** IPv4 藏最后一段（1.2.3.*），IPv6 只留前两段。 */
        @JvmStatic
        fun maskIp(ip: String?): String {
            if (ip == null || ip.isEmpty()) return ""
            if (ip.contains(":")) {
                val parts = ip.split(":")
                if (parts.size >= 2) return parts[0] + ":" + parts[1] + ":****"
                return "****"
            }
            val parts = ip.split(".")
            if (parts.size == 4) {
                return parts[0] + "." + parts[1] + "." + parts[2] + ".*"
            }
            return ip
        }

        /** 国家码转中文名，不认识的直接返回原码。 */
        @JvmStatic
        fun countryName(code: String?): String {
            if (code == null || code.isEmpty()) return ""
            return when (val c = code.trim().uppercase()) {
                "US" -> "美国"
                "JP" -> "日本"
                "KR" -> "韩国"
                "HK" -> "香港"
                "TW" -> "台湾"
                "SG" -> "新加坡"
                "GB" -> "英国"
                "DE" -> "德国"
                "FR" -> "法国"
                "CA" -> "加拿大"
                "AU" -> "澳大利亚"
                "RU" -> "俄罗斯"
                "NL" -> "荷兰"
                "TR" -> "土耳其"
                "IN" -> "印度"
                "MY" -> "马来西亚"
                "TH" -> "泰国"
                "VN" -> "越南"
                "ID" -> "印尼"
                "PH" -> "菲律宾"
                "BR" -> "巴西"
                "CH" -> "瑞士"
                "CN" -> "中国"
                else -> c
            }
        }

        // ---- 出口 IP 归属多源回落（v2.3.7，第 7 项；照抄 FlClash 的 6 个源） ----
        //
        // 之前只有一个源（ipinfo.io）：它挂了或被墙，出口国家就查不到。
        // FlClash 轮着查 6 个源，哪个先通就用哪个。顺序照抄 FlClash：
        // ip-api.com → api.country.is → api.ip.sb → api.ipapi.is →
        // api.ipquery.io → get.geojs.io。ipinfo.io 保留作第 7 个兜底
        // （老 fetch() 不动，兼容旧调用）。
        // 各源返回的 JSON 字段名不一样，解析时按源分别取；country
        // 可能是国家码（US）或全名（United States），码才转中文名，
        // 全名原样返回。IP 掩码规则不变（IPv4 藏最后一段）。

        /** 一个归属源：id + host（NetGuard 白名单用）+ 查询地址。 */
        class GeoSource(
            @JvmField val id: String,
            @JvmField val host: String,
            @JvmField val url: String
        )

        /** 6 个源（FlClash 的顺序）+ ipinfo.io 兜底。 */
        @JvmField
        val GEO_SOURCES: List<GeoSource> = listOf(
            GeoSource("ip-api", "ip-api.com", "http://ip-api.com/json/"),
            GeoSource("country.is", "api.country.is", "https://api.country.is/"),
            GeoSource("ip.sb", "api.ip.sb", "https://api.ip.sb/geoip"),
            GeoSource("ipapi.is", "api.ipapi.is", "https://api.ipapi.is/"),
            GeoSource("ipquery.io", "api.ipquery.io", "https://api.ipquery.io/"),
            GeoSource("geojs.io", "get.geojs.io", "https://get.geojs.io/v1/ip/geo.json"),
            GeoSource("ipinfo", "ipinfo.io", API_URL)
        )

        /** 按源解析归属 JSON（字段名各源不同，见上面注释）。 */
        @JvmStatic
        fun parseForSource(sourceId: String, json: String?): Result {
            if (json.isNullOrBlank()) return Result("", "", "", false)
            val ip = extract(json, IP_PATTERN)
                .ifEmpty { extract(json, Pattern.compile("\"query\"\\s*:\\s*\"([^\"]+)\"")) }
            if (ip.isEmpty()) return Result("", "", "", false)
            // 国家：先取 country_code / countryCode（各源通用），没有再取
            // country（码或全名）。
            var country = extract(json, Pattern.compile("\"country_code\"\\s*:\\s*\"([^\"]+)\""))
            if (country.isEmpty()) {
                country = extract(json, Pattern.compile("\"countryCode\"\\s*:\\s*\"([^\"]+)\""))
            }
            if (country.isEmpty()) country = extract(json, COUNTRY_PATTERN)
            // 运营商：organization → org → isp，哪个有取哪个。
            var org = extract(json, Pattern.compile("\"organization\"\\s*:\\s*\"([^\"]+)\""))
            if (org.isEmpty()) org = extract(json, ORG_PATTERN)
            if (org.isEmpty()) {
                org = extract(json, Pattern.compile("\"isp\"\\s*:\\s*\"([^\"]+)\""))
            }
            // ip-api 的 status 不是 success 时不算数。
            if (sourceId == "ip-api") {
                val status = extract(json, Pattern.compile("\"status\"\\s*:\\s*\"([^\"]+)\""))
                if (status.isNotEmpty() && status != "success") {
                    return Result("", "", "", false)
                }
            }
            val countryShown = if (country.length == 2) countryName(country) else country
            return Result(maskIp(ip), countryShown, org, true)
        }

        /**
         * 多源回落查一次出口归属：按 GEO_SOURCES 顺序轮着查，哪个先通
         * 用哪个；全部不通返回 ok=false。fetcher 由调用方注入
         * （生产走 HttpURLConnection，单测传假 JSON）；proxyHost
         * 为 null 表示直连。阻塞调用，只能在后台线程里用。
         */
        @JvmStatic
        fun fetchMulti(
            proxyHost: String?, proxyPort: Int, timeoutMs: Int,
            fetcher: (String, String) -> String? = { url, host ->
                fetchSourceText(url, host, proxyHost, proxyPort, timeoutMs)
            }
        ): Result {
            var lastHost = ""
            for (src in GEO_SOURCES) {
                lastHost = src.host
                val body = try {
                    fetcher(src.url, src.host)
                } catch (ignored: Exception) {
                    null
                }
                if (body == null) continue
                val r = parseForSource(src.id, body)
                if (r.ok) {
                    NetGuard.record(logDir, "出口查询", src.host, "成功（${src.id}）")
                    return r
                }
            }
            NetGuard.record(logDir, "出口查询", lastHost, "失败（6 个源全不通）")
            return Result("", "", "", false)
        }

        /** 默认的单源拉取（HttpURLConnection + NetGuard 白名单检查）。 */
        @JvmStatic
        fun fetchSourceText(
            url: String, host: String,
            proxyHost: String?, proxyPort: Int, timeoutMs: Int
        ): String? {
            try {
                NetGuard.check(host)
            } catch (e: NetGuard.BlockedException) {
                NetGuard.recordBlocked(logDir, "出口查询", host)
                return null
            }
            var conn: HttpURLConnection? = null
            try {
                val u = URL(url)
                conn = if (proxyHost != null) {
                    val proxy = Proxy(
                        Proxy.Type.HTTP,
                        InetSocketAddress(proxyHost, proxyPort)
                    )
                    u.openConnection(proxy) as HttpURLConnection
                } else {
                    u.openConnection() as HttpURLConnection
                }
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "JCClash")
                if (conn.responseCode != 200) return null
                val sb = StringBuilder()
                BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) sb.append(line)
                }
                return sb.toString()
            } catch (ignored: Exception) {
                return null
            } finally {
                conn?.disconnect()
            }
        }

        private fun extract(json: String, p: Pattern): String {
            val m = p.matcher(json)
            return if (m.find()) m.group(1) else ""
        }
    }
}
