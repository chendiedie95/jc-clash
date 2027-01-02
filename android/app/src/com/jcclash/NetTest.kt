package com.jcclash

/**
 * v2.7.5 网络测试页（安卓，对标 Verge 的 Test 专页）：
 * 直连 vs 代理的 IPv4/IPv6 并排对比、站点探针、Route Probe、钉规则。
 *
 * 本文件只放纯逻辑（域名规整、IP 解析、连接表匹配、钉规则条目构造），
 * 不依赖 Android API，可在 JVM 上单测。联网动作在 NetTestActivity 里：
 * 直连走 VpnService.protect 绕过 TUN 的 socket，代理走 127.0.0.1:7890
 * 混合端口；Route Probe 触发请求后读 127.0.0.1:9090/connections。
 *
 * 诚实显示规矩（见 docs/ui-spec.md）：测不到的项一律是“未知”，
 * 绝不写 0、不编数字；IP 拿不到就空着 + 给原因。
 */
object NetTest {

    const val IP4_URL = "https://api.ipify.org?format=json"
    const val IP6_URL = "https://api64.ipify.org?format=json"
    const val CONTROLLER_CONNECTIONS_URL = "http://127.0.0.1:9090/connections"
    const val MIX_PORT = 7890
    const val PROBE_TIMEOUT_MS = 8000

    private val DOMAIN_RE =
        Regex("^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$")
    private val IP_JSON_RE = Regex("\"ip\"\\s*:\\s*\"([^\"]+)\"")

    /** 一次 IP 查询的结果。ip 为空表示未知（不是 0.0.0.0）。 */
    class IpOutcome(
        @JvmField val ip: String,
        @JvmField val ms: Long,
        @JvmField val error: String
    ) {
        companion object {
            @JvmStatic
            fun unknown(error: String): IpOutcome = IpOutcome("", -1, error)

            /** 从 fetch 结果映射：wantV6 时拿到 IPv4 地址也算未知。 */
            @JvmStatic
            fun from(ip: String?, ms: Long, error: String?, wantV6: Boolean): IpOutcome {
                if (error != null || ip.isNullOrEmpty()) {
                    return unknown(error ?: "未知错误")
                }
                if (wantV6 && !isIPv6(ip)) {
                    return unknown("只拿到了 IPv4 地址，本机没有 IPv6 出口")
                }
                if (!wantV6 && isIPv6(ip)) {
                    return unknown("拿到的是 IPv6 地址，不是 IPv4")
                }
                return IpOutcome(ip, ms, "")
            }
        }
    }

    /** 一次站点探针的结果。status 为 0 表示没拿到响应。 */
    class ProbeOutcome(
        @JvmField val status: Int,
        @JvmField val ms: Long,
        @JvmField val error: String
    ) {
        companion object {
            @JvmStatic
            fun unknown(error: String): ProbeOutcome = ProbeOutcome(0, -1, error)
        }
    }

    /** Route Probe 命中的连接：规则与链路。 */
    class RouteMatch(
        @JvmField val host: String,
        @JvmField val rule: String,
        @JvmField val chains: List<String>
    )

    /** 用户输入的域名规整成裸域名（去 scheme/路径/端口）；非法返回 null。 */
    @JvmStatic
    fun normalizeDomain(input: String?): String? {
        if (input == null) return null
        var s = input.trim().lowercase()
        if (s.isEmpty()) return null
        s = s.removePrefix("https://").removePrefix("http://")
        val slash = s.indexOf('/')
        if (slash >= 0) s = s.substring(0, slash)
        val colon = s.indexOf(':')
        if (colon >= 0) s = s.substring(0, colon)
        s = s.trimEnd('.')
        if (s.length > 253 || !DOMAIN_RE.matches(s)) return null
        return s
    }

    /** 从 ipify 的 {"ip": "..."} 里取 IP，取不到返回 null。 */
    @JvmStatic
    fun parseIpJson(json: String?): String? {
        if (json == null) return null
        return IP_JSON_RE.find(json)?.groupValues?.getOrNull(1)
    }

    /** 字符串是不是 IPv6 地址。 */
    @JvmStatic
    fun isIPv6(ip: String): Boolean {
        return try {
            val addr = java.net.InetAddress.getByName(ip)
            addr is java.net.Inet6Address
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 在核心连接表 JSON 里找与域名对应的那条连接。
     * mihomo GET /connections 的格式：
     * {"connections": [{"metadata": {"host": "..."}, "rule": "...",
     *   "chains": ["...", "..."]}]}。
     * 精确匹配优先，其次是子域名后缀匹配；都没找到返回 null。
     */
    @JvmStatic
    fun matchRouteConn(domain: String, connectionsJson: String?): RouteMatch? {
        if (connectionsJson.isNullOrEmpty()) return null
        val root = MiniJson.asMap(MiniJson.parse(connectionsJson)) ?: return null
        val list = MiniJson.asList(root["connections"]) ?: return null
        var suffixMatch: RouteMatch? = null
        for (item in list) {
            val m = MiniJson.asMap(item) ?: continue
            val meta = MiniJson.asMap(m["metadata"])
            val host = (MiniJson.str(meta, "host") ?: "").lowercase()
            if (host.isEmpty()) continue
            val rule = MiniJson.str(m, "rule") ?: ""
            val chains = MiniJson.asList(m["chains"])
                ?.mapNotNull { it?.toString() } ?: emptyList()
            if (host == domain) return RouteMatch(host, rule, chains)
            if (host.endsWith(".$domain") && suffixMatch == null) {
                suffixMatch = RouteMatch(host, rule, chains)
            }
        }
        return suffixMatch
    }

    /** 钉规则：把域名写进自定义规则（DOMAIN-SUFFIX，默认走代理）。 */
    @JvmStatic
    fun pinRuleEntry(domain: String, target: String): UserRules.Entry {
        val t = target.uppercase().trim()
        val action = if (t == "DIRECT" || t == "REJECT") t else "PROXY"
        return UserRules.Entry("DOMAIN-SUFFIX", domain, action, true, 0L)
    }

    /** 这条域名是不是已经钉过规则了（避免重复加）。 */
    @JvmStatic
    fun alreadyPinned(domain: String, entries: List<UserRules.Entry>?): Boolean {
        if (entries == null) return false
        return entries.any {
            it.type == "DOMAIN-SUFFIX" && it.value.equals(domain, ignoreCase = true)
        }
    }
}
