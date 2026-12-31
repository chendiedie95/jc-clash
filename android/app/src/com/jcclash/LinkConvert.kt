package com.jcclash

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * 订阅 / 分享链接转换（v2.3.7，第 4 项；对应 FlClash 的
 * convert.subscription / convert.encodeLinks / convert.decodeLinks）。
 *
 * 位置：核心层共享模块（Kotlin，纯逻辑，不依赖 Android API）。
 * UI 只管展示，转换全在这里；Windows 端 Go 实现按同一份字段映射
 * 移植（见下）。注意：Windows 端目前只有解析方向（scanimport.go），
 * 还没有 encode 方向——本文件就是两端共用的行为定义：encode 出来
 * 的链接必须能被 NodeUriParser.parse 原样解析回来（往返一致），
 * 单测里对每个协议都做了往返断言。
 *
 * 三个入口：
 * - convertSubscription(text)：订阅文本 → 节点列表（复用
 *   SubParser.parse：YAML / base64 订阅都认；同时把顶层未知键
 *   的忽略说明带出来，见 ConfigCompat）。
 * - decodeLinks(text)：多行分享链接 → 节点列表（每行一个
 *   vless/vmess/trojan/ss/hy2/tuic/anytls/socks5/http 链接，
 *   复用 NodeUriParser.parse；整段 base64 先解开再按订阅处理）。
 * - encodeLinks(proxies)：节点 map → 分享链接（字段映射与
 *   NodeUriParser.parse 严格镜像：parse 认什么字段，encode 就
 *   写什么字段；trusttunnel 没有标准分享链接格式，跳过并记原因）。
 *
 * 红线：订阅只走 HTTPS——convertSubscription 不负责下载，只解析
 * 已拿到手的文本；下载仍在 SubFetcher 里校验 https。
 */
class LinkConvert private constructor() {

    /** 转换结果：可用节点 + 跳过/失败记录。 */
    class ConvertResult(
        @JvmField val proxies: List<Map<String, Any?>>,
        /** 每条形如 "节点名：原因"（订阅解析的跳过）或 "行内容：原因"。 */
        @JvmField val skipped: List<String>,
        /** 订阅顶层被忽略的键（ConfigCompat 的说明，诊断里显示）。 */
        @JvmField val ignoredKeys: List<ConfigCompat.IgnoredKey>
    )

    /** 编码结果：编出来的链接 + 编不出来的节点（名字 + 原因）。 */
    class EncodeResult(
        @JvmField val links: List<String>,
        @JvmField val failed: List<String>
    )

    companion object {
        /** 订阅下载文本 → 节点 + 可存盘的 YAML（见 parseSubscriptionDownload）。 */
        class SubscriptionText(
            @JvmField val yaml: String,
            @JvmField val result: ConvertResult
        )

        /**
         * convert.subscription：订阅文本 → 节点。
         * v2.7.2：先按 Clash YAML 解析；抛错或 0 节点时按分享链接 /
         * sing-box JSON / Surge [Proxy] 再试一次（见
         * parseSubscriptionDownload）；两边都没节点就抛回 YAML 解析
         * 的原始错误（调用方按原路报错、不写文件）。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun convertSubscription(text: String?): ConvertResult {
            return parseSubscriptionDownload(text).result
        }

        /**
         * 订阅下载文本 → 节点 + 可存盘的 YAML 文本。
         * YAML 原样返回；链接类格式（纯 URI 列表、sing-box、Surge、
         * SIP008）拼成 `proxies:` YAML 再存——SubStore 只认 YAML，
         * 直接存链接行下次读不出来。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun parseSubscriptionDownload(text: String?): SubscriptionText {
            if (text.isNullOrBlank()) throw Exception("订阅内容为空")
            var yamlError: Exception? = null
            var emptyParsed: SubParser.ParseResult? = null
            try {
                val parsed = SubParser.parse(text)
                if (parsed.proxies.isNotEmpty()) {
                    return SubscriptionText(
                        text,
                        ConvertResult(parsed.proxies, parsed.skipped, parsed.ignoredKeys)
                    )
                }
                emptyParsed = parsed
            } catch (e: Exception) {
                yamlError = e
            }
            val links = decodeLinks(text)
            if (links.proxies.isNotEmpty()) {
                return SubscriptionText(ScanImport.proxiesYaml(links.proxies), links)
            }
            val empty = emptyParsed
            if (empty != null && empty.skipped.isNotEmpty()) {
                throw Exception("订阅里没有可用节点（跳过 " + empty.skipped.size + " 个）")
            }
            // 两边都没认出节点：统一报“没有可用节点”（旧 normalizeToYaml
            // 与旧 convertSubscription 都是这个口径，调用方按它提示），
            // 括号里附上 YAML 原始错误，方便排查是格式错还是内容错。
            val detail = yamlError?.message
            val skippedNote = if (links.skipped.isNotEmpty()) {
                "（跳过 " + links.skipped.size + " 个）"
            } else ""
            throw Exception(
                "订阅里没有可用节点" + skippedNote +
                    if (detail != null) "：$detail" else ""
            )
        }

        /**
         * convert.decodeLinks：多行分享链接文本 → 节点。
         * v2.7.2 嗅探分流（按顺序，只认一种，互不干扰）：
         * 1. 整段 JSON 且顶层含 outbounds → sing-box JSON 解析；
         * 2. 整段 base64（没有 ://）→ 解开后按订阅处理（老行为）；
         * 3. 含 [Proxy] / [server_local] 分段 → Surge / Loon / QX 解析；
         * 4. 逐行 URI（老行为），其中 ss:// 包着 SIP008 JSON 时展开；
         * 5. 订阅 YAML 混在链接里时整段按订阅处理（老行为）。
         * 解析失败的节点记入 skipped，不静默丢；空输入返回 0 节点
         * （调用方按“订阅里没有可用节点”报错）。
         */
        @JvmStatic
        fun decodeLinks(text: String?): ConvertResult {
            val proxies = ArrayList<Map<String, Any?>>()
            val failed = ArrayList<String>()
            if (text.isNullOrBlank()) {
                return ConvertResult(proxies, failed, emptyList())
            }
            val trimmed = text.trim()
            // 1) sing-box JSON：整段是 JSON 对象时先试（不是就继续往下走）。
            if (trimmed.startsWith("{")) {
                val sb = trySingBox(trimmed)
                if (sb != null) return sb
            }
            // 2) 整段是 base64 订阅（没有 ://）：先解开，按订阅处理。
            if (!trimmed.contains("://") && !trimmed.contains("proxies")) {
                val decoded = tryBase64Decode(trimmed)
                if (decoded != null) {
                    return try {
                        convertSubscription(decoded)
                    } catch (e: Exception) {
                        ConvertResult(proxies, listOf("订阅解码失败：" + (e.message ?: "")), emptyList())
                    }
                }
            }
            // 3) Surge / Loon / Quantumult X 的 [Proxy] 分段。
            if (hasProxySection(trimmed)) {
                return parseSurgeProxies(text)
            }
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                // 订阅 YAML（带 proxies:）混在链接里时整段按订阅处理
                if (line.startsWith("proxies:") || line.startsWith("port:") ||
                    line.startsWith("mixed-port:")
                ) {
                    return try {
                        // 直接调 SubParser.parse（不走 convertSubscription，
                        // 否则 YAML 分支会与 parseSubscriptionDownload
                        // 的回落互相调、死循环）。
                        val parsed = SubParser.parse(text)
                        ConvertResult(parsed.proxies, parsed.skipped, parsed.ignoredKeys)
                    } catch (e: Exception) {
                        ConvertResult(proxies, listOf("订阅解析失败：" + (e.message ?: "")), emptyList())
                    }
                }
                // 4) ss:// 里包着 SIP008 JSON（{"servers": [...]}）时展开
                if (line.lowercase().startsWith("ss://") &&
                    trySip008(line, proxies, failed)
                ) continue
                try {
                    proxies.add(NodeUriParser.parse(line))
                } catch (e: Exception) {
                    failed.add(shortLine(line) + "：" + (e.message ?: "解析失败"))
                }
            }
            return ConvertResult(proxies, failed, emptyList())
        }

        /** 行内容截到 40 字（失败记录里用，不把整行链接打出来）。 */
        private fun shortLine(line: String): String {
            return if (line.length > 40) line.substring(0, 40) + "…" else line
        }

        /** 文本里有没有 Surge / Loon / QX 的代理分段头。 */
        private fun hasProxySection(text: String): Boolean {
            for (line in text.lines()) {
                val t = line.trim()
                if (t.equals("[Proxy]", ignoreCase = true) ||
                    t.equals("[server_local]", ignoreCase = true)
                ) return true
            }
            return false
        }

        /**
         * sing-box JSON → 节点；不是 sing-box（解析失败 / 顶层无
         * outbounds）返回 null，调用方继续走其他格式。
         * 只取 outbounds 里的节点：direct / block / dns / selector /
         * urltest 是分流与分组、不是节点，静默跳过；其他不支持的
         * 协议（wireguard / hysteria v1 / shadowtls / ssh / tor…）
         * 记入 skipped。字段映射与 SubParser.validate 复用同一套
         * 校验（缺 uuid / 密码 / 加密方式的节点同样记 skipped）。
         */
        private fun trySingBox(text: String): ConvertResult? {
            val root = try {
                MiniJson.asMap(MiniJson.parse(text))
            } catch (e: Exception) {
                return null
            } ?: return null
            val outbounds = root["outbounds"] ?: return null
            val list = MiniJson.asList(outbounds)
                ?: return ConvertResult(
                    emptyList(), listOf("sing-box 配置：outbounds 不是列表"), emptyList()
                )
            val proxies = ArrayList<Map<String, Any?>>()
            val skipped = ArrayList<String>()
            for (item in list) {
                val ob = MiniJson.asMap(item)
                if (ob == null) {
                    skipped.add("未知节点：不是一个出站对象")
                    continue
                }
                val rawType = MiniJson.str(ob, "type")?.lowercase() ?: ""
                if (SINGBOX_NON_NODE_TYPES.contains(rawType)) continue
                val mapped = when (rawType) {
                    "shadowsocks" -> "ss"
                    "socks" -> "socks5"
                    else -> rawType
                }
                val server = MiniJson.str(ob, "server") ?: ""
                val port = MiniJson.intVal(ob, "server_port")
                val name = MiniJson.str(ob, "tag")
                    ?: if (server.isNotEmpty() && port != null) "$server:$port" else "未命名节点"
                if (!SubParser.SUPPORTED_TYPES.contains(mapped)) {
                    skipped.add(name + "：不支持的协议类型：" + rawType)
                    continue
                }
                if (mapped == "socks5") {
                    val version = MiniJson.str(ob, "version")
                    if (version != null && version != "5") {
                        skipped.add(name + "：只支持 SOCKS5，version 是 $version")
                        continue
                    }
                }
                val m = LinkedHashMap<String, Any?>()
                m["name"] = name
                m["type"] = mapped
                m["server"] = server
                if (port != null) m["port"] = port
                applySingBoxFields(m, ob, mapped)
                val problem = SubParser.validate(m)
                if (problem != null) {
                    skipped.add(name + "：" + problem)
                    continue
                }
                proxies.add(m)
            }
            return ConvertResult(proxies, skipped, emptyList())
        }

        /** sing-box 出站里不是节点的类型（分流与分组，静默跳过）。 */
        private val SINGBOX_NON_NODE_TYPES = setOf(
            "direct", "block", "dns", "selector", "urltest"
        )

        /** sing-box 出站对象 → JCGo 节点 map 的字段映射（协议相关部分）。 */
        @Suppress("UNCHECKED_CAST")
        private fun applySingBoxFields(
            m: MutableMap<String, Any?>, ob: Map<String, Any?>, type: String
        ) {
            when (type) {
                "vless" -> {
                    MiniJson.str(ob, "uuid")?.let { m["uuid"] = it }
                    MiniJson.str(ob, "flow")?.let { m["flow"] = it }
                }
                "vmess" -> {
                    MiniJson.str(ob, "uuid")?.let { m["uuid"] = it }
                    MiniJson.intVal(ob, "alter_id")?.let { m["alterId"] = it }
                    MiniJson.str(ob, "security")?.let { m["cipher"] = it }
                }
                "trojan" -> MiniJson.str(ob, "password")?.let { m["password"] = it }
                "ss" -> {
                    MiniJson.str(ob, "method")?.let { m["cipher"] = it }
                    MiniJson.str(ob, "password")?.let { m["password"] = it }
                    MiniJson.str(ob, "plugin")?.let { m["plugin"] = it }
                    val po = ob["plugin_opts"]
                    when (po) {
                        is String -> m["plugin-opts"] = parsePluginOpts(po)
                        is Map<*, *> -> m["plugin-opts"] = po as Map<String, Any?>
                    }
                }
                "hysteria2" -> {
                    MiniJson.str(ob, "password")?.let { m["password"] = it }
                    val obfs = MiniJson.asMap(ob["obfs"])
                    if (obfs != null) {
                        MiniJson.str(obfs, "type")?.let { m["obfs"] = it }
                        MiniJson.str(obfs, "password")?.let { m["obfs-password"] = it }
                    }
                }
                "tuic" -> {
                    MiniJson.str(ob, "uuid")?.let { m["uuid"] = it }
                    MiniJson.str(ob, "password")?.let { m["password"] = it }
                    MiniJson.str(ob, "congestion_control")
                        ?.let { m["congestion-controller"] = it }
                    MiniJson.str(ob, "udp_relay_mode")
                        ?.let { m["udp-relay-mode"] = it }
                }
                "socks5", "http" -> {
                    MiniJson.str(ob, "username")?.let { m["username"] = it }
                    MiniJson.str(ob, "password")?.let { m["password"] = it }
                }
                "anytls" -> MiniJson.str(ob, "password")?.let { m["password"] = it }
            }
            // TLS（vless / vmess / trojan / hy2 / tuic / anytls 通用）。
            val tls = MiniJson.asMap(ob["tls"])
            if (tls != null && MiniJson.boolVal(tls, "enabled") != false) {
                m["tls"] = true
                MiniJson.str(tls, "server_name")?.let { m["servername"] = it }
                if (MiniJson.boolVal(tls, "insecure") == true) {
                    m["skip-cert-verify"] = true
                }
                val alpn = tls["alpn"]
                when (alpn) {
                    is List<*> -> m["alpn"] = alpn.map { it.toString() }
                    is String -> m["alpn"] = listOf(alpn)
                }
                MiniJson.str(tls, "fingerprint")?.let { m["fingerprint"] = it }
                val reality = MiniJson.asMap(tls["reality"])
                if (reality != null && MiniJson.boolVal(reality, "enabled") != false) {
                    val ro = LinkedHashMap<String, Any?>()
                    MiniJson.str(reality, "public_key")?.let { ro["public-key"] = it }
                    MiniJson.str(reality, "short_id")?.let { ro["short-id"] = it }
                    if (ro.isNotEmpty()) m["reality-opts"] = ro
                }
            }
            // 传输层（ws / grpc / http；tcp 不用写）。
            val transport = MiniJson.asMap(ob["transport"])
            if (transport != null) {
                when (MiniJson.str(transport, "type")?.lowercase()) {
                    "ws" -> {
                        m["network"] = "ws"
                        val ws = LinkedHashMap<String, Any?>()
                        MiniJson.str(transport, "path")?.let { ws["path"] = it }
                        val host = transportHeaderHost(transport)
                        if (host != null) ws["headers"] = mapOf("Host" to host)
                        if (ws.isNotEmpty()) m["ws-opts"] = ws
                    }
                    "grpc" -> {
                        m["network"] = "grpc"
                        val grpc = LinkedHashMap<String, Any?>()
                        MiniJson.str(transport, "service_name")
                            ?.let { grpc["grpc-service-name"] = it }
                        if (grpc.isNotEmpty()) m["grpc-opts"] = grpc
                    }
                    "http" -> {
                        m["network"] = "http"
                        val http = LinkedHashMap<String, Any?>()
                        MiniJson.str(transport, "path")
                            ?.let { http["path"] = listOf(it) }
                        val host = transportHeaderHost(transport)
                        if (host != null) http["headers"] = mapOf("Host" to host)
                        if (http.isNotEmpty()) m["http-opts"] = http
                    }
                }
            }
        }

        /** sing-box 传输层 headers 里的 Host（{"Host": "..."}）。 */
        private fun transportHeaderHost(transport: Map<String, Any?>): String? {
            val headers = MiniJson.asMap(transport["headers"]) ?: return null
            return MiniJson.str(headers, "Host")
        }

        /** "k=v;k2=v2" → map（插件参数用；没有 = 的段当 true）。 */
        private fun parsePluginOpts(s: String): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            for (seg in s.split(";")) {
                val t = seg.trim()
                if (t.isEmpty()) continue
                val eq = t.indexOf("=")
                if (eq > 0) out[t.substring(0, eq).trim()] = t.substring(eq + 1).trim()
                else out[t] = "true"
            }
            return out
        }

        /**
         * Surge / Loon / Quantumult X 的 [Proxy] 分段解析。
         * 行格式：`名字 = 类型, 服务器, 端口, 参数=值, …`。
         * ss / ssr 拒绝（ssr 明确记 skipped）、vmess / vless /
         * trojan / hy2 / tuic / anytls / socks5 / http 按常见参数
         * 映射；解析失败的节点记 skipped。只解析 [Proxy] /
         * [server_local] 分段里的行，其他分段（规则、分组）不动。
         */
        private fun parseSurgeProxies(text: String): ConvertResult {
            val proxies = ArrayList<Map<String, Any?>>()
            val skipped = ArrayList<String>()
            var inProxy = false
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
                if (line.startsWith("[")) {
                    inProxy = line.equals("[Proxy]", ignoreCase = true) ||
                        line.equals("[server_local]", ignoreCase = true)
                    continue
                }
                if (!inProxy) continue
                val eq = line.indexOf("=")
                if (eq <= 0) {
                    skipped.add(shortLine(line) + "：格式不对（应为 名字 = 类型, 服务器, 端口, 参数…）")
                    continue
                }
                val name = line.substring(0, eq).trim()
                val parts = line.substring(eq + 1).split(",")
                    .map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size < 3) {
                    skipped.add(name + "：格式不对（缺服务器或端口）")
                    continue
                }
                val rawType = parts[0].lowercase()
                if (rawType == "ssr") {
                    skipped.add(name + "：SSR 协议核心不支持，导不进来")
                    continue
                }
                val mapped = when (rawType) {
                    "ss", "shadowsocks" -> "ss"
                    "hy2" -> "hysteria2"
                    "socks" -> "socks5"
                    "hysteria" -> ""
                    else -> rawType
                }
                if (mapped.isEmpty() || !SubParser.SUPPORTED_TYPES.contains(mapped)) {
                    skipped.add(name + "：不支持的协议类型：" + rawType)
                    continue
                }
                val host = parts[1]
                val port = parts[2].toIntOrNull()
                if (port == null) {
                    skipped.add(name + "：端口不是数字：" + parts[2])
                    continue
                }
                val params = LinkedHashMap<String, String>()
                for (p in parts.drop(3)) {
                    val i = p.indexOf("=")
                    if (i > 0) {
                        params[p.substring(0, i).trim().lowercase()] =
                            p.substring(i + 1).trim()
                    } else if (p.isNotEmpty()) {
                        params[p.lowercase()] = "true"
                    }
                }
                val m = LinkedHashMap<String, Any?>()
                m["name"] = name
                m["type"] = mapped
                m["server"] = host
                m["port"] = port
                applySurgeParams(m, params, mapped)
                val problem = SubParser.validate(m)
                if (problem != null) {
                    skipped.add(name + "：" + problem)
                    continue
                }
                proxies.add(m)
            }
            return ConvertResult(proxies, skipped, emptyList())
        }

        /** Surge / Loon / QX 的 k=v 参数 → JCGo 节点 map。 */
        private fun applySurgeParams(
            m: MutableMap<String, Any?>, p: Map<String, String>, type: String
        ) {
            fun v(vararg keys: String): String? {
                for (k in keys) {
                    val x = p[k]
                    if (!x.isNullOrEmpty()) return x
                }
                return null
            }
            fun isTrue(vararg keys: String): Boolean {
                for (k in keys) {
                    val x = p[k]?.lowercase()
                    if (x == "true" || x == "1" || x == "yes") return true
                }
                return false
            }
            when (type) {
                "vless", "vmess" -> {
                    v("uuid", "username")?.let { m["uuid"] = it }
                    if (type == "vmess") {
                        v("alterid", "alter-id", "aid")?.toIntOrNull()
                            ?.let { m["alterId"] = it }
                        v("encrypt-method", "method", "security")
                            ?.let { m["cipher"] = it }
                    }
                    v("flow")?.let { m["flow"] = it }
                }
                "trojan", "anytls" -> v("password")?.let { m["password"] = it }
                "ss" -> {
                    v("encrypt-method", "method")?.let { m["cipher"] = it }
                    v("password")?.let { m["password"] = it }
                }
                "hysteria2" -> {
                    v("password")?.let { m["password"] = it }
                    v("obfs")?.let { m["obfs"] = it }
                    v("obfs-password")?.let { m["obfs-password"] = it }
                }
                "tuic" -> {
                    v("uuid")?.let { m["uuid"] = it }
                    v("password")?.let { m["password"] = it }
                    v("congestion-controller", "congestion-control")
                        ?.let { m["congestion-controller"] = it }
                    v("udp-relay-mode")?.let { m["udp-relay-mode"] = it }
                }
                "socks5", "http" -> {
                    v("username")?.let { m["username"] = it }
                    v("password")?.let { m["password"] = it }
                }
            }
            // TLS：tls=true 显式开；trojan 本身就走 TLS、sni 出现也
            // 意味着要开 TLS（Surge 的 trojan 行常不写 tls=true）。
            if (isTrue("tls") || type == "trojan" || v("sni", "servername") != null) {
                m["tls"] = true
                v("sni", "servername")?.let { m["servername"] = it }
                if (isTrue("skip-cert-verify")) m["skip-cert-verify"] = true
                v("alpn")?.let { m["alpn"] = it.split(",").map { a -> a.trim() } }
                v("fingerprint", "fp")?.let { m["fingerprint"] = it }
            }
            // 传输层：ws=true / transport=ws + ws-path + ws-headers(Host)，
            // transport=grpc + serviceName。
            val transport = v("transport")?.lowercase()
            if (transport == "ws" || isTrue("ws")) {
                m["network"] = "ws"
                val ws = LinkedHashMap<String, Any?>()
                v("ws-path", "path")?.let { ws["path"] = it }
                val host = v("ws-headers", "host")?.let { parseWsHostHeader(it) }
                if (host != null) ws["headers"] = mapOf("Host" to host)
                if (ws.isNotEmpty()) m["ws-opts"] = ws
            } else if (transport == "grpc") {
                m["network"] = "grpc"
                val grpc = LinkedHashMap<String, Any?>()
                v("servicename", "service-name", "grpc-service-name")
                    ?.let { grpc["grpc-service-name"] = it }
                if (grpc.isNotEmpty()) m["grpc-opts"] = grpc
            }
        }

        /** Surge ws-headers 里的 Host："Host: xxx" / "Host=xxx" / 直接写域名都认。 */
        private fun parseWsHostHeader(s: String): String? {
            val t = s.trim()
            if (t.isEmpty()) return null
            for (seg in t.split(",")) {
                val segT = seg.trim()
                val lower = segT.lowercase()
                if (lower.startsWith("host:") || lower.startsWith("host=")) {
                    val host = segT.substring(5).trim()
                    if (host.isNotEmpty()) return host
                }
            }
            return if (t.contains(":") || t.contains("=")) null else t
        }

        /**
         * ss:// 里包着 SIP008 JSON（{"servers": [...]}）时展开成多条
         * ss 节点；不是 SIP008（解不开 / 不是 JSON / 没有 servers）
         * 返回 false，调用方走普通 ss:// 解析。坏服务器记 skipped。
         */
        @Suppress("UNCHECKED_CAST")
        private fun trySip008(
            line: String,
            proxies: MutableList<Map<String, Any?>>,
            failed: MutableList<String>
        ): Boolean {
            val after = line.substring(5) // 去掉 ss://
            val payload = tryBase64Decode(after.substringBefore("#").substringBefore("?"))
                ?: return false
            val t = payload.trim()
            if (!t.startsWith("{")) return false
            val root = try {
                MiniJson.asMap(MiniJson.parse(t))
            } catch (e: Exception) {
                return false
            } ?: return false
            val servers = MiniJson.asList(root["servers"]) ?: return false
            if (servers.isEmpty()) {
                failed.add("ss://…：SIP008 里没有服务器")
                return true
            }
            for (s in servers) {
                val sm = MiniJson.asMap(s)
                if (sm == null) {
                    failed.add("ss://…：SIP008 里有个服务器不是对象")
                    continue
                }
                val server = MiniJson.str(sm, "server") ?: ""
                val port = MiniJson.intVal(sm, "server_port")
                val name = MiniJson.str(sm, "remarks")
                    ?: if (server.isNotEmpty() && port != null) "$server:$port" else "未命名节点"
                val m = LinkedHashMap<String, Any?>()
                m["name"] = name
                m["type"] = "ss"
                m["server"] = server
                if (port != null) m["port"] = port
                MiniJson.str(sm, "method")?.let { m["cipher"] = it }
                MiniJson.str(sm, "password")?.let { m["password"] = it }
                val plugin = MiniJson.str(sm, "plugin")
                if (!plugin.isNullOrEmpty()) {
                    m["plugin"] = plugin
                    val po = sm["plugin_opts"]
                    when (po) {
                        is String -> m["plugin-opts"] = parsePluginOpts(po)
                        is Map<*, *> -> m["plugin-opts"] = po as Map<String, Any?>
                    }
                }
                val problem = SubParser.validate(m)
                if (problem != null) {
                    failed.add(name + "：" + problem)
                    continue
                }
                proxies.add(m)
            }
            return true
        }

        /** convert.encodeLinks：节点 map → 分享链接。 */
        @JvmStatic
        fun encodeLinks(proxies: List<Map<String, Any?>>?): EncodeResult {
            val links = ArrayList<String>()
            val failed = ArrayList<String>()
            if (proxies == null) return EncodeResult(links, failed)
            for (p in proxies) {
                val name = p["name"]?.toString() ?: ""
                try {
                    links.add(encodeOne(p))
                } catch (e: Exception) {
                    failed.add(
                        (if (name.isEmpty()) "未命名节点" else name) + "：" +
                            (e.message ?: "编码失败")
                    )
                }
            }
            return EncodeResult(links, failed)
        }

        /** 编一个节点的分享链接（字段映射与 NodeUriParser.parse 镜像）。 */
        @JvmStatic
        @Throws(Exception::class)
        fun encodeOne(p: Map<String, Any?>): String {
            val type = p["type"]?.toString()?.lowercase() ?: throw Exception("缺少 type")
            val server = p["server"]?.toString() ?: throw Exception("缺少服务器地址")
            val port = toInt(p["port"]) ?: throw Exception("缺少端口")
            val name = p["name"]?.toString() ?: "$server:$port"
            val frag = "#" + urlEncode(name)
            return when (type) {
                "vless" -> {
                    val uuid = p["uuid"]?.toString() ?: throw Exception("缺少 uuid")
                    val q = LinkedHashMap<String, String>()
                    val enc = p["encryption"]?.toString()
                    if (!enc.isNullOrEmpty()) q["encryption"] = enc
                    val flow = p["flow"]?.toString()
                    if (!flow.isNullOrEmpty()) q["flow"] = flow
                    putTlsQuery(q, p)
                    putTransportQuery(q, p)
                    "vless://" + urlEncode(uuid) + "@" + hostPort(server, port) +
                        queryString(q) + frag
                }
                "vmess" -> {
                    val uuid = p["uuid"]?.toString() ?: throw Exception("缺少 uuid")
                    val net = p["network"]?.toString() ?: "tcp"
                    val obj = LinkedHashMap<String, Any?>()
                    obj["v"] = "2"
                    obj["ps"] = name
                    obj["add"] = server
                    obj["port"] = port
                    obj["id"] = uuid
                    val aid = toInt(p["alterId"])
                    if (aid != null) obj["aid"] = aid
                    val cipher = p["cipher"]?.toString()
                    if (!cipher.isNullOrEmpty()) obj["scy"] = cipher
                    obj["net"] = net
                    obj["type"] = "none"
                    if (p["tls"] == true) {
                        obj["tls"] = "tls"
                        val sni = p["servername"]?.toString()
                        if (!sni.isNullOrEmpty()) obj["sni"] = sni
                        val fp = p["fingerprint"]?.toString()
                        if (!fp.isNullOrEmpty()) obj["fp"] = fp
                        val alpn = alpnString(p["alpn"])
                        if (!alpn.isNullOrEmpty()) obj["alpn"] = alpn
                    }
                    val wsOpts = mapOf(p, "ws-opts")
                    if (net == "ws" && wsOpts != null) {
                        val path = wsOpts["path"]?.toString()
                        if (!path.isNullOrEmpty()) obj["path"] = path
                        val host = wsHost(wsOpts)
                        if (!host.isNullOrEmpty()) obj["host"] = host
                    }
                    if (net == "grpc") {
                        val grpc = mapOf(p, "grpc-opts")
                        val sn = grpc?.get("grpc-service-name")?.toString()
                        if (!sn.isNullOrEmpty()) obj["path"] = sn
                    }
                    val json = encodeJson(obj)
                    "vmess://" + b64UrlNoPad(json.toByteArray(StandardCharsets.UTF_8))
                }
                "trojan" -> {
                    val password = p["password"]?.toString() ?: throw Exception("缺少密码")
                    val q = LinkedHashMap<String, String>()
                    val sni = p["sni"]?.toString()
                    if (!sni.isNullOrEmpty()) q["sni"] = sni
                    val alpn = alpnString(p["alpn"])
                    if (!alpn.isNullOrEmpty()) q["alpn"] = alpn
                    if (p["skip-cert-verify"] == true) q["allowInsecure"] = "1"
                    putTransportQuery(q, p)
                    "trojan://" + urlEncode(password) + "@" + hostPort(server, port) +
                        queryString(q) + frag
                }
                "ss" -> {
                    val cipher = p["cipher"]?.toString() ?: throw Exception("缺少加密方式")
                    val password = p["password"]?.toString() ?: throw Exception("缺少密码")
                    val creds = b64UrlNoPad(
                        "$cipher:$password".toByteArray(StandardCharsets.UTF_8)
                    )
                    val q = LinkedHashMap<String, String>()
                    val plugin = p["plugin"]?.toString()
                    if (!plugin.isNullOrEmpty()) {
                        var pluginStr = plugin
                        val opts = mapOf(p, "plugin-opts")
                        if (opts != null) {
                            for ((k, v) in opts) {
                                pluginStr += ";" + k + "=" + v.toString()
                            }
                        }
                        q["plugin"] = pluginStr
                    }
                    "ss://" + creds + "@" + hostPort(server, port) + queryString(q) + frag
                }
                "hysteria2", "hy2" -> {
                    val password = p["password"]?.toString() ?: throw Exception("缺少密码")
                    val q = LinkedHashMap<String, String>()
                    val sni = p["sni"]?.toString()
                    if (!sni.isNullOrEmpty()) q["sni"] = sni
                    val alpn = alpnString(p["alpn"])
                    if (!alpn.isNullOrEmpty()) q["alpn"] = alpn
                    val obfs = p["obfs"]?.toString()
                    if (!obfs.isNullOrEmpty()) q["obfs"] = obfs
                    val obfsPass = p["obfs-password"]?.toString()
                    if (!obfsPass.isNullOrEmpty()) q["obfs-password"] = obfsPass
                    if (p["skip-cert-verify"] == true) q["insecure"] = "1"
                    "hysteria2://" + urlEncode(password) + "@" + hostPort(server, port) +
                        queryString(q) + frag
                }
                "tuic" -> {
                    val uuid = p["uuid"]?.toString() ?: throw Exception("缺少 uuid")
                    val password = p["password"]?.toString() ?: throw Exception("缺少密码")
                    val q = LinkedHashMap<String, String>()
                    val sni = p["sni"]?.toString()
                    if (!sni.isNullOrEmpty()) q["sni"] = sni
                    val alpn = alpnString(p["alpn"])
                    if (!alpn.isNullOrEmpty()) q["alpn"] = alpn
                    val cc = p["congestion-controller"]?.toString()
                    if (!cc.isNullOrEmpty()) q["congestion-control"] = cc
                    val urm = p["udp-relay-mode"]?.toString()
                    if (!urm.isNullOrEmpty()) q["udp-relay-mode"] = urm
                    "tuic://" + urlEncode("$uuid:$password") + "@" +
                        hostPort(server, port) + queryString(q) + frag
                }
                "anytls" -> {
                    val password = p["password"]?.toString() ?: throw Exception("缺少密码")
                    val q = LinkedHashMap<String, String>()
                    val sni = p["sni"]?.toString()
                    if (!sni.isNullOrEmpty()) q["sni"] = sni
                    val alpn = alpnString(p["alpn"])
                    if (!alpn.isNullOrEmpty()) q["alpn"] = alpn
                    if (p["skip-cert-verify"] == true) q["insecure"] = "1"
                    "anytls://" + urlEncode(password) + "@" + hostPort(server, port) +
                        queryString(q) + frag
                }
                "socks5", "socks" -> {
                    val user = p["username"]?.toString() ?: ""
                    val pass = p["password"]?.toString() ?: ""
                    val ui = if (user.isEmpty()) "" else urlEncode("$user:$pass") + "@"
                    "socks5://" + ui + hostPort(server, port) + frag
                }
                "http" -> {
                    val user = p["username"]?.toString() ?: ""
                    val pass = p["password"]?.toString() ?: ""
                    if (user.isEmpty()) throw Exception("http 节点没有账号密码，编不出来")
                    "http://" + urlEncode("$user:$pass") + "@" +
                        hostPort(server, port) + frag
                }
                else -> throw Exception("不支持的协议，编不出来：$type")
            }
        }

        /** TLS 相关字段 → 查询参数（与 parseVless 的 security 处理镜像）。 */
        private fun putTlsQuery(q: MutableMap<String, String>, p: Map<String, Any?>) {
            if (p["tls"] != true) return
            @Suppress("UNCHECKED_CAST")
            val reality = p["reality-opts"] as? Map<String, Any?>
            if (reality != null) {
                q["security"] = "reality"
                val pbk = reality["public-key"]?.toString()
                if (!pbk.isNullOrEmpty()) q["pbk"] = pbk
                val sid = reality["short-id"]?.toString()
                if (!sid.isNullOrEmpty()) q["sid"] = sid
            } else {
                q["security"] = "tls"
            }
            val sni = p["servername"]?.toString()
            if (!sni.isNullOrEmpty()) q["sni"] = sni
            val fp = p["fingerprint"]?.toString()
            if (!fp.isNullOrEmpty()) q["fp"] = fp
            val alpn = alpnString(p["alpn"])
            if (!alpn.isNullOrEmpty()) q["alpn"] = alpn
        }

        /** 传输层字段 → 查询参数（与 NodeUriParser.applyTransport 镜像）。 */
        private fun putTransportQuery(q: MutableMap<String, String>, p: Map<String, Any?>) {
            when (p["network"]?.toString()?.lowercase()) {
                "ws" -> {
                    q["type"] = "ws"
                    val ws = mapOf(p, "ws-opts")
                    if (ws != null) {
                        val path = ws["path"]?.toString()
                        if (!path.isNullOrEmpty()) q["path"] = path
                        val host = wsHost(ws)
                        if (!host.isNullOrEmpty()) q["host"] = host
                    }
                }
                "grpc" -> {
                    q["type"] = "grpc"
                    val grpc = mapOf(p, "grpc-opts")
                    val sn = grpc?.get("grpc-service-name")?.toString()
                    if (!sn.isNullOrEmpty()) q["serviceName"] = sn
                }
                "http" -> {
                    q["type"] = "http"
                    val http = mapOf(p, "http-opts")
                    if (http != null) {
                        val path = http["path"]
                        val first = when (path) {
                            is List<*> -> path.firstOrNull()?.toString()
                            else -> path?.toString()
                        }
                        if (!first.isNullOrEmpty()) q["path"] = first
                        val host = wsHost(http)
                        if (!host.isNullOrEmpty()) q["host"] = host
                    }
                }
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun mapOf(p: Map<String, Any?>, key: String): Map<String, Any?>? {
            return p[key] as? Map<String, Any?>
        }

        /** ws-opts / http-opts 里 headers.Host 的取值。 */
        @Suppress("UNCHECKED_CAST")
        private fun wsHost(opts: Map<String, Any?>): String? {
            val headers = opts["headers"] as? Map<String, Any?> ?: return null
            return headers["Host"]?.toString()
        }

        private fun alpnString(v: Any?): String {
            return when (v) {
                is List<*> -> v.joinToString(",") { it.toString() }
                is String -> v
                else -> ""
            }
        }

        private fun hostPort(server: String, port: Int): String {
            return if (server.contains(":")) "[$server]:$port" else "$server:$port"
        }

        private fun queryString(q: Map<String, String>): String {
            if (q.isEmpty()) return ""
            val sb = StringBuilder("?")
            var first = true
            for ((k, v) in q) {
                if (!first) sb.append("&")
                first = false
                sb.append(urlEncode(k)).append("=").append(urlEncode(v))
            }
            return sb.toString()
        }

        private fun urlEncode(s: String): String {
            return URLEncoder.encode(s, StandardCharsets.UTF_8.name())
                .replace("+", "%20")
        }

        private fun b64UrlNoPad(bytes: ByteArray): String {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        private fun toInt(v: Any?): Int? {
            return when (v) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull()
                else -> null
            }
        }

        /** 最小 JSON 编码（只够 vmess 分享码用：string / int / bool）。 */
        private fun encodeJson(v: Any?): String {
            return when (v) {
                null -> "null"
                is String -> ConfigGen.jsonQuote(v)
                is Number, is Boolean -> v.toString()
                is Map<*, *> -> {
                    val sb = StringBuilder("{")
                    var first = true
                    for ((k, value) in v) {
                        if (!first) sb.append(",")
                        first = false
                        sb.append(ConfigGen.jsonQuote(k.toString()))
                        sb.append(":").append(encodeJson(value))
                    }
                    sb.append("}").toString()
                }
                is List<*> -> {
                    val sb = StringBuilder("[")
                    var first = true
                    for (item in v) {
                        if (!first) sb.append(",")
                        first = false
                        sb.append(encodeJson(item))
                    }
                    sb.append("]").toString()
                }
                else -> ConfigGen.jsonQuote(v.toString())
            }
        }

        private fun tryBase64Decode(text: String): String? {
            return try {
                val t = text.trim().replace("\\s+".toRegex(), "")
                    .replace('-', '+').replace('_', '/')
                val padded = t + "=".repeat((4 - t.length % 4) % 4)
                String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
            } catch (e: Exception) {
                null
            }
        }
    }
}
