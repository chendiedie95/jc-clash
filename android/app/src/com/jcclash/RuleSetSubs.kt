package com.jcclash

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * 规则集订阅（RULE-SET，v2.5.0 测试版）。
 *
 * 订阅一条远程规则列表，用 mihomo 的 rule-providers 写进配置：
 * type http、behavior 按列表类型（domain / ipcidr / classical）、
 * interval 86400（每天 mihomo 自己重拉一次），path 落 App 私有目录
 * 下的 rule-sets/<名字>.yaml；规则里用 RULE-SET,名字,策略 引用。
 *
 * 列表格式分两种，都认：
 * - YAML payload 式（Loyalsoldier clash-rules 的 .txt 就是这种）：
 *   payload: 下面一行一个 '- '+.example.com''（或 IP-CIDR），
 *   behavior 是 domain（全是 IP 段时是 ipcidr）；
 * - classical 式（小火箭/Clash 规则行）：一行一条
 *   DOMAIN-SUFFIX,example.com（目标不用写，策略由订阅定），
 *   有 IP-CIDR 行时 behavior 是 ipcidr，否则 classical。
 *
 * 内置备选都是 Loyalsoldier/clash-rules 的公开列表（2026-12-27
 * 沙箱 curl 核实过：reject/gfw/direct/proxy 四个地址都能拉到，
 * 都是 payload 式；raw.githubusercontent.com 偶尔回 503，重试即
 * 可，下载失败时报错并保留旧缓存，不写坏文件）。
 *
 * 手动更新：App 先下载一次验内容（条数>0 才算有效），写进缓存文件
 * 再记更新时间；失败不碰旧缓存、不改更新时间。mihomo 启动时也会
 * 自己按 interval 从 URL 拉，App 的缓存只是让首次启动不断链。
 *
 * 纯 Kotlin（只用 java.net，不依赖 Android API），可在 JVM 上单测。
 */
class RuleSetSubs private constructor() {

    /** 一条规则集订阅。 */
    class Sub(
        /** 订阅名：也是 rule-provider 的名字与缓存文件名，只含字母数字 _ -。 */
        @JvmField val name: String,
        /** 列表 URL（只认 https）。 */
        @JvmField val url: String,
        /** 列表类型：domain / ipcidr / classical。 */
        @JvmField val behavior: String,
        /** 策略：PROXY / DIRECT / REJECT，或具体节点名。 */
        @JvmField val target: String,
        /** 单独开关：关了就不写进配置。 */
        @JvmField val enabled: Boolean,
        /** 上次手动更新成功的时间（毫秒，0 = 还没更新过）。 */
        @JvmField val updatedAtMs: Long,
        /** 上次更新成功时列表里的有效条数（0 = 未知）。 */
        @JvmField val ruleCount: Int
    ) {
        /** 规则里引用这条订阅的行。 */
        fun ruleLine(): String = "RULE-SET,$name,$target"

        /** 缓存文件相对路径（相对 App 私有目录，也是 mihomo 的 home）。 */
        fun cachePath(): String = CACHE_DIR + "/" + name + ".yaml"

        fun withUpdatedAt(nowMs: Long, count: Int): Sub =
            Sub(name, url, behavior, target, enabled, nowMs, count)

        fun withEnabled(e: Boolean): Sub =
            Sub(name, url, behavior, target, e, updatedAtMs, ruleCount)
    }

    /** 下载内容的分析结果：有效条数、跳过的坏行数、判定的列表类型。 */
    class Analysis(
        @JvmField val valid: Int,
        @JvmField val skipped: Int,
        /** domain / ipcidr / classical；内容完全无法识别时为 null。 */
        @JvmField val behavior: String?
    )

    companion object {
        /** prefs 键：规则集订阅（JSON 数组）。 */
        const val PREF_SUBS = "rule_set_subs"

        /** 缓存目录（App 私有目录下）。 */
        const val CACHE_DIR = "rule-sets"

        /** mihomo 每天重拉一次（秒）。 */
        const val UPDATE_INTERVAL_SEC = 86400

        @JvmField
        val BEHAVIORS: List<String> = listOf("domain", "ipcidr", "classical")

        /**
         * 内置备选（Loyalsoldier/clash-rules，release 分支，payload 式）：
         * - 去广告：reject.txt → REJECT（约 6MB，含大量广告/统计域名）；
         * - GFW 列表：gfw.txt → PROXY；
         * - 直连列表：direct.txt → DIRECT；
         * - 代理列表：proxy.txt → PROXY。
         */
        @JvmStatic
        fun presets(): List<Sub> {
            val base = "https://raw.githubusercontent.com/Loyalsoldier/clash-rules/release/"
            return listOf(
                Sub("去广告", base + "reject.txt", "domain", "REJECT", true, 0L, 0),
                Sub("GFW列表", base + "gfw.txt", "domain", "PROXY", true, 0L, 0),
                Sub("直连列表", base + "direct.txt", "domain", "DIRECT", true, 0L, 0),
                Sub("代理列表", base + "proxy.txt", "domain", "PROXY", true, 0L, 0)
            )
        }

        /** 订阅名只留字母数字、下划线与横线（用作 provider 名与文件名）。 */
        @JvmStatic
        fun sanitizeName(name: String?): String {
            if (name.isNullOrBlank()) return "rules"
            val clean = name.trim().replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5]+"), "-")
                .trim('-')
            if (clean.isEmpty()) return "rules"
            return if (clean.length > 32) clean.substring(0, 32) else clean
        }

        /** 校验一条订阅，合法返回 null，否则返回中文原因。 */
        @JvmStatic
        fun validate(s: Sub?): String? {
            if (s == null) return "订阅为空"
            if (s.name.isBlank()) return "订阅名不能为空"
            if (sanitizeName(s.name) != s.name.trim()) {
                return "订阅名只能是字母、数字、下划线与横线（中文也可以），不能含空格或特殊符号"
            }
            if (!s.url.startsWith("https://")) return "订阅地址要是 https 开头的链接"
            if (s.url.contains(" ")) return "订阅地址不能含空格"
            if (!BEHAVIORS.contains(s.behavior)) return "不支持的列表类型：" + s.behavior
            if (s.target.isBlank()) return "订阅的策略不能为空"
            if (s.target.contains(",")) return "订阅的策略不能含逗号"
            return null
        }

        /**
         * 分析下载到的列表文本：数有效条数与坏行，并判定 behavior。
         * 完全无法识别（有效条数为 0）时 behavior 为 null。
         */
        @JvmStatic
        fun analyze(text: String?): Analysis {
            if (text.isNullOrBlank()) return Analysis(0, 0, null)
            val lines = text.split("\n")
            var payloadMode = false
            var seenPayload = false
            var valid = 0
            var skipped = 0
            var sawCidr = false
            var sawDomain = false
            var sawClassical = false
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#") || line.startsWith("//")) continue
                if (!seenPayload && line == "payload:") {
                    seenPayload = true
                    payloadMode = true
                    continue
                }
                if (payloadMode) {
                    val m = Regex("^-[ \\t]*['\"]?(.*?)['\"]?[ \\t]*$").find(line)
                    if (m == null) {
                        skipped++
                        continue
                    }
                    val entry = m.groupValues[1].trim()
                    if (entry.isEmpty()) {
                        skipped++
                        continue
                    }
                    if (isCidrEntry(entry)) {
                        sawCidr = true
                        valid++
                    } else if (isDomainEntry(entry)) {
                        sawDomain = true
                        valid++
                    } else {
                        skipped++
                    }
                    continue
                }
                // classical / 裸域名列表
                val parts = line.split(",")
                val head = parts[0].trim().uppercase()
                if (parts.size >= 2 && KNOWN_CLASSICAL_TYPES.contains(head)) {
                    if (head == "IP-CIDR" || head == "IP-CIDR6") sawCidr = true
                    else sawDomain = true
                    sawClassical = true
                    valid++
                } else if (parts.size == 1 && isDomainEntry(line)) {
                    sawDomain = true
                    sawClassical = true
                    valid++
                } else {
                    skipped++
                }
            }
            if (valid == 0) return Analysis(0, skipped, null)
            val behavior = when {
                payloadMode -> if (sawCidr && !sawDomain) "ipcidr" else "domain"
                sawCidr && !sawDomain -> "ipcidr"
                sawClassical -> "classical"
                else -> "domain"
            }
            return Analysis(valid, skipped, behavior)
        }

        private val KNOWN_CLASSICAL_TYPES = setOf(
            "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD", "DOMAIN-REGEX",
            "IP-CIDR", "IP-CIDR6", "GEOSITE", "GEOIP", "SRC-IP-CIDR",
            "DST-PORT", "SRC-PORT", "PROCESS-NAME", "PROCESS-PATH",
            "USER-AGENT", "URL-REGEX", "AND", "OR", "NOT"
        )

        private fun isCidrEntry(e: String): Boolean {
            val slash = e.indexOf('/')
            if (slash < 0) return false
            val ip = e.substring(0, slash)
            val prefix = e.substring(slash + 1).toIntOrNull() ?: return false
            if (prefix < 0 || prefix > 128) return false
            if (ip.contains(":")) return ip.matches(Regex("^[0-9a-fA-F:]+$"))
            val octets = ip.split(".")
            if (octets.size != 4) return false
            return octets.all { o ->
                val n = o.toIntOrNull()
                n != null && n in 0..255
            }
        }

        private fun isDomainEntry(e: String): Boolean {
            var d = e.trim()
            if (d.startsWith("+.")) d = d.substring(2)
            if (d.isEmpty() || d.length > 253) return false
            if (d.startsWith(".") || d.endsWith(".")) return false
            val label = Regex("^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?$")
            return d.split(".").all { label.matches(it) }
        }

        /**
         * 写进配置的 rule-providers 条目：key 是订阅名，value 是
         * {type: http, behavior, url, path, interval}。返回的 map 里
         * 带一个 "name" 键供 ConfigGen 取 key 用，写配置时去掉。
         */
        @JvmStatic
        fun providerMap(s: Sub): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            m["name"] = s.name
            m["type"] = "http"
            m["behavior"] = s.behavior
            m["url"] = s.url
            m["path"] = s.cachePath()
            m["interval"] = UPDATE_INTERVAL_SEC
            return m
        }

        /** 启用的订阅转成配置里的 RULE-SET 规则行（按订阅顺序）。 */
        @JvmStatic
        fun toRuleLines(subs: List<Sub>?): List<String> {
            val out = ArrayList<String>()
            if (subs == null) return out
            for (s in subs) {
                if (!s.enabled) continue
                if (validate(s) != null) continue
                out.add(s.ruleLine())
            }
            return out
        }

        /** 启用的订阅转成 rule-providers 条目（按订阅顺序）。 */
        @JvmStatic
        fun toProviderMaps(subs: List<Sub>?): List<Map<String, Any?>> {
            val out = ArrayList<Map<String, Any?>>()
            if (subs == null) return out
            for (s in subs) {
                if (!s.enabled) continue
                if (validate(s) != null) continue
                out.add(providerMap(s))
            }
            return out
        }

        /** 存回 prefs 的 JSON。 */
        @JvmStatic
        fun toStored(subs: List<Sub>?): String {
            if (subs.isNullOrEmpty()) return "[]"
            val sb = StringBuilder("[")
            for ((i, s) in subs.withIndex()) {
                if (i > 0) sb.append(",")
                sb.append("{\"n\":").append(ConfigGen.jsonQuote(s.name))
                    .append(",\"u\":").append(ConfigGen.jsonQuote(s.url))
                    .append(",\"b\":").append(ConfigGen.jsonQuote(s.behavior))
                    .append(",\"p\":").append(ConfigGen.jsonQuote(s.target))
                    .append(",\"e\":").append(if (s.enabled) "true" else "false")
                    .append(",\"t\":").append(s.updatedAtMs)
                    .append(",\"c\":").append(s.ruleCount).append("}")
            }
            return sb.append("]").toString()
        }

        /** 解析存着的 JSON（坏了返回空列表，不抛异常）。 */
        @JvmStatic
        fun parseStored(json: String?): List<Sub> {
            if (json.isNullOrBlank()) return emptyList()
            try {
                val arr = Json.arr(Json.parse(json)) ?: return emptyList()
                val out = ArrayList<Sub>()
                for (item in arr) {
                    val m = Json.obj(item) ?: continue
                    val s = Sub(
                        Json.str(m, "n", ""),
                        Json.str(m, "u", ""),
                        Json.str(m, "b", "domain"),
                        Json.str(m, "p", "PROXY"),
                        (m["e"] as? Boolean) ?: true,
                        Json.num(m, "t", 0L),
                        Json.num(m, "c", 0L).toInt()
                    )
                    if (validate(s) == null) out.add(s)
                }
                return out
            } catch (ignored: Exception) {
                return emptyList()
            }
        }

        /** 加载：parseStored 的别名（与 UserRules.load 对仗）。 */
        @JvmStatic
        fun load(json: String?): List<Sub> = parseStored(json)

        /** 按名更新一条订阅的更新时间与条数（没找到返回原列表）。 */
        @JvmStatic
        fun updateTimestamp(subs: List<Sub>, name: String, nowMs: Long, count: Int): List<Sub> {
            return subs.map { if (it.name == name) it.withUpdatedAt(nowMs, count) else it }
        }

        /**
         * 下载列表文本：只走 https，超时 15 秒连接 / 60 秒读取。
         * 非 200 或异常返回 null（调用方保留旧缓存、报错）。
         */
        @JvmStatic
        fun fetchText(url: String): String? {
            if (!url.startsWith("https://")) return null
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection)
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "JCGo/2.7.0")
                conn.setRequestProperty("Accept", "text/plain, */*")
                if (conn.responseCode != 200) return null
                val sb = StringBuilder()
                BufferedReader(
                    InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)
                ).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        sb.append(line).append('\n')
                    }
                }
                return sb.toString()
            } catch (e: Exception) {
                return null
            } finally {
                try {
                    conn?.disconnect()
                } catch (ignored: Exception) {
                }
            }
        }
    }
}
