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
        /** convert.subscription：订阅文本 → 节点。 */
        @JvmStatic
        @Throws(Exception::class)
        fun convertSubscription(text: String?): ConvertResult {
            val parsed = SubParser.parse(text)
            val compat = ConfigCompat.check(text)
            return ConvertResult(parsed.proxies, parsed.skipped, compat.ignored)
        }

        /** convert.decodeLinks：多行分享链接文本 → 节点。 */
        @JvmStatic
        fun decodeLinks(text: String?): ConvertResult {
            val proxies = ArrayList<Map<String, Any?>>()
            val failed = ArrayList<String>()
            if (text.isNullOrBlank()) {
                return ConvertResult(proxies, failed, emptyList())
            }
            // 整段是 base64 订阅（没有 ://）：先解开，按订阅处理。
            val trimmed = text.trim()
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
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                // 订阅 YAML（带 proxies:）混在链接里时整段按订阅处理
                if (line.startsWith("proxies:") || line.startsWith("port:") ||
                    line.startsWith("mixed-port:")
                ) {
                    return try {
                        convertSubscription(text)
                    } catch (e: Exception) {
                        ConvertResult(proxies, listOf("订阅解析失败：" + (e.message ?: "")), emptyList())
                    }
                }
                try {
                    proxies.add(NodeUriParser.parse(line))
                } catch (e: Exception) {
                    val shown = if (line.length > 40) line.substring(0, 40) + "…" else line
                    failed.add(shown + "：" + (e.message ?: "解析失败"))
                }
            }
            return ConvertResult(proxies, failed, emptyList())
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
