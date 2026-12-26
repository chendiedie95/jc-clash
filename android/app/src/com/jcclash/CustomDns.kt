package com.jcclash

/**
 * 自定义 DNS（v2.3.4）：DoH / DoT / 明文自选，填地址。
 * 拼进 ConfigGen 的 dns 一节；默认仍是 1.1.1.1 / 8.8.8.8。
 * mihomo 的 nameserver 支持 https://（DoH）与 tls://（DoT）写法。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class CustomDns private constructor() {

    enum class Kind(val label: String) { DOH("DoH"), DOT("DoT"), PLAIN("明文") }

    class DnsSetting(val kind: Kind, val servers: List<String>)

    companion object {
        val DEFAULT_SERVERS: List<String> = listOf("1.1.1.1", "8.8.8.8")

        @JvmStatic
        fun kindFrom(raw: String?): Kind? = when (raw?.trim()?.uppercase()) {
            "DOH" -> Kind.DOH
            "DOT" -> Kind.DOT
            "PLAIN", "明文" -> Kind.PLAIN
            else -> null
        }

        /** 校验一条服务器地址：返回 null 表示可用，否则是中文错误。 */
        @JvmStatic
        fun validateServer(kind: Kind?, server: String?): String? {
            if (kind == null) return "请选择 DNS 类型"
            val s = server?.trim() ?: ""
            if (s.isEmpty()) return "DNS 地址不能为空"
            return when (kind) {
                Kind.DOH -> if (s.startsWith("https://") && s.length > 8) null
                    else "DoH 地址必须是 https:// 开头的链接"
                Kind.DOT -> if (s.matches(Regex("^[A-Za-z0-9.-]+(:[0-9]{1,5})?$"))) null
                    else "DoT 地址填域名或 IP，可带端口，如 dns.example.com 或 1.1.1.1:853"
                Kind.PLAIN -> if (s.matches(Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$"))) null
                    else "明文 DNS 填 IPv4 地址，如 223.5.5.5"
            }
        }

        /** 校验整组设置：返回中文错误列表，空表示可用。 */
        @JvmStatic
        fun validate(setting: DnsSetting?): List<String> {
            val errs = ArrayList<String>()
            if (setting == null) { errs.add("DNS 设置为空"); return errs }
            if (setting.servers.isEmpty()) errs.add("至少填一个 DNS 地址")
            if (setting.servers.size > 4) errs.add("DNS 地址最多 4 个")
            for (s in setting.servers) {
                val e = validateServer(setting.kind, s)
                if (e != null) errs.add(e)
            }
            return errs
        }

        /** 用户输入的多行文本（每行一个地址）解析成设置；空行忽略。 */
        @JvmStatic
        fun parse(kindRaw: String?, text: String?): DnsSetting? {
            val kind = kindFrom(kindRaw) ?: return null
            val servers = ArrayList<String>()
            for (line in (text ?: "").split("\n")) {
                val t = line.trim()
                if (t.isNotEmpty()) servers.add(t)
            }
            return DnsSetting(kind, servers)
        }

        /** 从 prefs 读自定义 DNS：没设类型或没填地址返回 null（用默认 DNS）。 */
        @JvmStatic
        fun fromPrefs(kindRaw: String?, serversText: String?): DnsSetting? {
            val s = parse(kindRaw, serversText) ?: return null
            if (s.servers.isEmpty()) return null
            if (validate(s).isNotEmpty()) return null
            return s
        }

        /** 转 mihomo dns.nameserver 列表（DoH 原样、DoT 补 tls://、明文原样）。 */
        @JvmStatic
        fun nameservers(setting: DnsSetting?): List<String> {
            if (setting == null) return DEFAULT_SERVERS
            return setting.servers.map { s ->
                when (setting.kind) {
                    Kind.DOH -> s.trim()
                    Kind.DOT -> if (s.trim().startsWith("tls://")) s.trim()
                        else "tls://" + s.trim()
                    Kind.PLAIN -> s.trim()
                }
            }
        }

        /** 生成 dns 一节的 map（供 ConfigGen 用）。 */
        @JvmStatic
        fun dnsYamlMap(setting: DnsSetting?): Map<String, Any?> {
            val dns = LinkedHashMap<String, Any?>()
            dns["enable"] = true
            dns["ipv6"] = false
            dns["enhanced-mode"] = "fake-ip"
            dns["fake-ip-range"] = "198.18.0.1/16"
            dns["nameserver"] = ArrayList(nameservers(setting))
            return dns
        }

        // ---- v2.3.4：每个代理单独指定 DNS ----

        /** prefs 键：每代理 DNS（一行一个“节点名|类型|地址1,地址2”）。 */
        const val PREF_PER_PROXY = "per_proxy_dns"

        /** 解析每代理 DNS 文本（坏行跳过）。 */
        @JvmStatic
        fun parsePerProxy(text: String?): Map<String, DnsSetting> {
            val out = LinkedHashMap<String, DnsSetting>()
            if (text.isNullOrBlank()) return out
            for (line in text.split("\n")) {
                val parts = line.split("|")
                if (parts.size != 3) continue
                val node = parts[0].trim()
                if (node.isEmpty()) continue
                val setting = parse(parts[1].trim(), parts[2].replace(",", "\n"))
                if (setting != null && validate(setting).isEmpty()) {
                    out[node] = setting
                }
            }
            return out
        }

        /** 每代理 DNS 存回 prefs 的格式。 */
        @JvmStatic
        fun perProxyToStored(map: Map<String, DnsSetting>): String {
            return map.entries.joinToString("\n") { (node, s) ->
                node.replace("|", "").replace("\n", "") + "|" +
                    s.kind.name + "|" + s.servers.joinToString(",")
            }
        }

        /**
         * 当前节点用的 DNS：该节点单独设了就用它的，没设就用全局
         * 自定义 DNS（再没设就用默认 1.1.1.1 / 8.8.8.8）。
         * 注意：mihomo 的 dns 是全局一节，没有按代理分的字段——
         * 这里的实现是“当前选中的节点生效时用它的 DNS”，切节点
         * 后重建配置即换 DNS；策略组内部多节点混用时仍以当前
         * 选中项为准，这一点界面上会明说。
         */
        @JvmStatic
        fun resolveFor(
            node: String?,
            perProxy: Map<String, DnsSetting>,
            global: DnsSetting?
        ): DnsSetting? {
            if (!node.isNullOrBlank()) {
                val own = perProxy[node.trim()]
                if (own != null) return own
            }
            return global
        }
    }
}
