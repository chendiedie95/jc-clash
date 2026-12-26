package com.jcclash

import org.yaml.snakeyaml.Yaml
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * 单节点分享 URI 解析（小火箭 Shadowrocket 分享码等）：
 * vless / vmess / trojan / ss / hysteria2(hy2) / tuic / anytls /
 * socks5 / http（带账号密码时才是代理节点）。
 * 输出与订阅 YAML 里的节点 map 同一个形状，直接进 SubParser.validate
 * 与 ConfigGen.buildConfig；扫码入口在 ScanImport。
 *
 * 支持的写法：
 * - 明文 URI：vless://uuid@host:port?参数#名字
 * - vmess：vmess://base64(JSON)，base64 可能是 URL-safe、缺 padding
 * - ss：ss://base64(加密方式:密码)@host:port、ss://base64(加密方式:密码@host:port)、
 *   明文 ss://加密方式:密码@host:port，以及 ?plugin= 插件参数
 * - 整条 URI 再包一层 base64（没有 :// 前缀时由 ScanImport 先解开）
 * - ssr://：核心不支持，明确报错，不静默失败
 *
 * 纯 Kotlin（不依赖 Android API），可在 JVM 上单测。
 */
class NodeUriParser private constructor() {

    companion object {
        /** 解析一条节点 URI，返回节点 map；解析不了就抛异常（message 直接给用户看）。 */
        @JvmStatic
        @Throws(Exception::class)
        fun parse(text: String): Map<String, Any?> {
            val t = text.trim()
            val schemeEnd = t.indexOf("://")
            if (schemeEnd < 0) throw Exception("这不是节点码")
            val scheme = t.substring(0, schemeEnd).lowercase()
            val rest = t.substring(schemeEnd + 3)
            val proxy: MutableMap<String, Any?> = when (scheme) {
                "vless" -> parseVless(rest)
                "vmess" -> parseVmess(rest)
                "trojan" -> parseTrojan(rest)
                "ss" -> parseSs(rest)
                "ssr" -> throw Exception("SSR 协议核心不支持，导不进来")
                "hysteria2", "hy2" -> parseHy2(rest)
                "tuic" -> parseTuic(rest)
                "anytls" -> parseAnyTls(rest)
                "socks5", "socks" -> parseSocks5(rest)
                "http" -> parseHttp(rest)
                "https" -> throw Exception("https 链接是订阅，不是节点码")
                else -> throw Exception("不支持的协议：$scheme")
            }
            // 复用订阅解析器的校验：缺 uuid/密码/加密方式等直接报原因
            val problem = SubParser.validate(proxy)
            if (problem != null) throw Exception(problem)
            return proxy
        }

        // ---- 各协议 ----

        private fun parseVless(rest: String): MutableMap<String, Any?> {
            val parts = splitUri(rest)
            val uuid = urlDecode(parts.userinfo)
            if (uuid.isEmpty()) throw Exception("缺少 uuid")
            val m = linkedMap("vless")
            m["server"] = parts.host
            m["port"] = parts.port
            m["uuid"] = uuid
            m["name"] = parts.name ?: defaultName(parts.host, parts.port)
            val q = parts.query
            val enc = q["encryption"]
            if (!enc.isNullOrEmpty()) m["encryption"] = enc
            val flow = q["flow"]
            if (!flow.isNullOrEmpty()) m["flow"] = flow
            val security = q["security"]?.lowercase() ?: ""
            val sni = q["sni"]
            if (security == "tls" || security == "reality") {
                m["tls"] = true
                if (!sni.isNullOrEmpty()) m["servername"] = sni
                val fp = q["fp"]
                if (!fp.isNullOrEmpty()) m["fingerprint"] = fp
                val alpn = q["alpn"]
                if (!alpn.isNullOrEmpty()) m["alpn"] = alpn.split(",")
                if (security == "reality") {
                    val reality = LinkedHashMap<String, Any?>()
                    val pbk = q["pbk"]
                    if (!pbk.isNullOrEmpty()) reality["public-key"] = pbk
                    val sid = q["sid"]
                    if (!sid.isNullOrEmpty()) reality["short-id"] = sid
                    if (reality.isNotEmpty()) m["reality-opts"] = reality
                }
            }
            applyTransport(m, q)
            return m
        }

        private fun parseVmess(rest: String): MutableMap<String, Any?> {
            // vmess:// 后面是 base64(JSON)，# 后面的名字不用（JSON 里有 ps）
            val raw = rest.substringBefore("#")
            val json = try {
                String(b64decode(raw), StandardCharsets.UTF_8)
            } catch (e: Exception) {
                throw Exception("vmess 分享码 base64 解码失败")
            }
            val obj = try {
                @Suppress("UNCHECKED_CAST")
                Yaml().load<Map<String, Any?>>(json) as? Map<String, Any?>
                    ?: throw Exception("vmess 分享码不是有效的 JSON")
            } catch (e: Exception) {
                throw Exception("vmess 分享码不是有效的 JSON")
            }
            val m = linkedMap("vmess")
            m["server"] = str(obj["add"]) ?: throw Exception("缺少服务器地址")
            m["port"] = num(obj["port"]) ?: throw Exception("缺少端口")
            val uuid = str(obj["id"]) ?: throw Exception("缺少 uuid")
            m["uuid"] = uuid
            m["name"] = str(obj["ps"]) ?: defaultName(m["server"].toString(), m["port"] as Int)
            val aid = num(obj["aid"])
            if (aid != null) m["alterId"] = aid
            val cipher = str(obj["scy"])
            if (!cipher.isNullOrEmpty()) m["cipher"] = cipher
            val net = str(obj["net"]) ?: "tcp"
            m["network"] = net
            val tls = str(obj["tls"])
            if (tls == "tls") {
                m["tls"] = true
                val sni = str(obj["sni"])
                if (!sni.isNullOrEmpty()) m["servername"] = sni
                val fp = str(obj["fp"])
                if (!fp.isNullOrEmpty()) m["fingerprint"] = fp
                val alpn = str(obj["alpn"])
                if (!alpn.isNullOrEmpty()) m["alpn"] = alpn.split(",")
            }
            val host = str(obj["host"])
            val path = str(obj["path"])
            when (net) {
                "ws" -> {
                    val ws = LinkedHashMap<String, Any?>()
                    if (!path.isNullOrEmpty()) ws["path"] = path
                    if (!host.isNullOrEmpty()) {
                        ws["headers"] = mapOf("Host" to host)
                    }
                    if (ws.isNotEmpty()) m["ws-opts"] = ws
                }
                "http" -> {
                    val http = LinkedHashMap<String, Any?>()
                    if (!path.isNullOrEmpty()) http["path"] = listOf(path)
                    if (!host.isNullOrEmpty()) {
                        http["headers"] = mapOf("Host" to host)
                    }
                    if (http.isNotEmpty()) m["http-opts"] = http
                }
                "grpc" -> {
                    val grpc = LinkedHashMap<String, Any?>()
                    val serviceName = str(obj["path"])
                    if (!serviceName.isNullOrEmpty()) {
                        grpc["grpc-service-name"] = serviceName
                    }
                    if (grpc.isNotEmpty()) m["grpc-opts"] = grpc
                }
            }
            return m
        }

        private fun parseTrojan(rest: String): MutableMap<String, Any?> {
            val parts = splitUri(rest)
            val password = urlDecode(parts.userinfo)
            if (password.isEmpty()) throw Exception("缺少密码")
            val m = linkedMap("trojan")
            m["server"] = parts.host
            m["port"] = parts.port
            m["password"] = password
            m["name"] = parts.name ?: defaultName(parts.host, parts.port)
            val q = parts.query
            val sni = q["sni"]
            if (!sni.isNullOrEmpty()) m["sni"] = sni
            val alpn = q["alpn"]
            if (!alpn.isNullOrEmpty()) m["alpn"] = alpn.split(",")
            if (isTrue(q["allowInsecure"]) || isTrue(q["skip-cert-verify"])) {
                m["skip-cert-verify"] = true
            }
            applyTransport(m, q)
            return m
        }

        private fun parseSs(rest: String): MutableMap<String, Any?> {
            val parts = splitUri(rest)
            val m = linkedMap("ss")
            m["server"] = parts.host
            m["port"] = parts.port
            m["name"] = parts.name ?: defaultName(parts.host, parts.port)
            // 加密方式与密码：三种写法
            // 1) ss://base64(方式:密码)@host:port
            // 2) ss://base64(方式:密码@host:port)
            // 3) ss://方式:密码@host:port（明文）
            val creds = decodeSsUserinfo(parts.userinfo, parts.host, parts.port)
            m["cipher"] = creds.first
            m["password"] = creds.second
            val plugin = parts.query["plugin"]
            if (!plugin.isNullOrEmpty()) {
                val segs = plugin.split(";")
                if (segs.isNotEmpty() && segs[0].isNotEmpty()) {
                    m["plugin"] = segs[0]
                    val opts = LinkedHashMap<String, Any?>()
                    for (seg in segs.drop(1)) {
                        val eq = seg.indexOf("=")
                        if (eq > 0) opts[seg.substring(0, eq)] = seg.substring(eq + 1)
                        else if (seg.isNotEmpty()) opts[seg] = "true"
                    }
                    if (opts.isNotEmpty()) m["plugin-opts"] = opts
                }
            }
            return m
        }

        /**
         * ss 的 userinfo 解码：第 1 种写法先试 base64（方式:密码），
         * 解不开或解出来没冒号就按明文“方式:密码”处理。
         * 第 2 种写法（整段 base64 含 host:port）已在 splitUri 里
         * 解开，到这里时 userinfo 就是明文“方式:密码”。
         */
        private fun decodeSsUserinfo(
            userinfo: String, host: String, port: Int
        ): Pair<String, String> {
            // 第 1 种：base64(方式:密码)
            val b64 = try {
                String(b64decode(userinfo), StandardCharsets.UTF_8)
            } catch (e: Exception) {
                null
            }
            if (b64 != null && b64.contains(":")) return splitCreds(b64)
            // 第 3 种：明文“方式:密码”（第 2 种写法到这里也是明文）
            val plain = urlDecode(userinfo)
            if (plain.contains(":")) return splitCreds(plain)
            throw Exception("ss 分享码里没有加密方式和密码")
        }

        private fun splitCreds(s: String): Pair<String, String> {
            val i = s.indexOf(":")
            if (i <= 0) throw Exception("ss 分享码里没有加密方式和密码")
            return Pair(s.substring(0, i), s.substring(i + 1))
        }

        private fun parseHy2(rest: String): MutableMap<String, Any?> {
            val parts = splitUri(rest)
            val password = urlDecode(parts.userinfo)
            if (password.isEmpty()) throw Exception("缺少密码")
            val m = linkedMap("hysteria2")
            m["server"] = parts.host
            m["port"] = parts.port
            m["password"] = password
            m["name"] = parts.name ?: defaultName(parts.host, parts.port)
            val q = parts.query
            val sni = q["sni"]
            if (!sni.isNullOrEmpty()) m["sni"] = sni
            val alpn = q["alpn"]
            if (!alpn.isNullOrEmpty()) m["alpn"] = alpn.split(",")
            val obfs = q["obfs"]
            if (!obfs.isNullOrEmpty()) m["obfs"] = obfs
            val obfsPass = q["obfs-password"]
            if (!obfsPass.isNullOrEmpty()) m["obfs-password"] = obfsPass
            if (isTrue(q["insecure"]) || isTrue(q["skip-cert-verify"])) {
                m["skip-cert-verify"] = true
            }
            return m
        }

        private fun parseTuic(rest: String): MutableMap<String, Any?> {
            val parts = splitUri(rest)
            val raw = urlDecode(parts.userinfo)
            val colon = raw.indexOf(":")
            if (colon <= 0) throw Exception("缺少 uuid 或密码")
            val m = linkedMap("tuic")
            m["server"] = parts.host
            m["port"] = parts.port
            m["uuid"] = raw.substring(0, colon)
            m["password"] = raw.substring(colon + 1)
            m["name"] = parts.name ?: defaultName(parts.host, parts.port)
            val q = parts.query
            val sni = q["sni"]
            if (!sni.isNullOrEmpty()) m["sni"] = sni
            val alpn = q["alpn"]
            if (!alpn.isNullOrEmpty()) m["alpn"] = alpn.split(",")
            val cc = q["congestion-control"] ?: q["congestion_control"]
            if (!cc.isNullOrEmpty()) m["congestion-controller"] = cc
            val urm = q["udp-relay-mode"]
            if (!urm.isNullOrEmpty()) m["udp-relay-mode"] = urm
            return m
        }

        private fun parseAnyTls(rest: String): MutableMap<String, Any?> {
            val parts = splitUri(rest)
            val password = urlDecode(parts.userinfo)
            if (password.isEmpty()) throw Exception("缺少密码")
            val m = linkedMap("anytls")
            m["server"] = parts.host
            m["port"] = parts.port
            m["password"] = password
            m["name"] = parts.name ?: defaultName(parts.host, parts.port)
            val q = parts.query
            val sni = q["sni"]
            if (!sni.isNullOrEmpty()) m["sni"] = sni
            val alpn = q["alpn"]
            if (!alpn.isNullOrEmpty()) m["alpn"] = alpn.split(",")
            if (isTrue(q["insecure"]) || isTrue(q["skip-cert-verify"])) {
                m["skip-cert-verify"] = true
            }
            return m
        }

        private fun parseSocks5(rest: String): MutableMap<String, Any?> {
            val parts = splitUri(rest)
            val m = linkedMap("socks5")
            m["server"] = parts.host
            m["port"] = parts.port
            m["name"] = parts.name ?: defaultName(parts.host, parts.port)
            val raw = urlDecode(parts.userinfo)
            if (raw.isNotEmpty()) {
                val colon = raw.indexOf(":")
                if (colon >= 0) {
                    m["username"] = raw.substring(0, colon)
                    m["password"] = raw.substring(colon + 1)
                } else {
                    m["username"] = raw
                }
            }
            return m
        }

        private fun parseHttp(rest: String): MutableMap<String, Any?> {
            val parts = splitUri(rest)
            if (parts.userinfo.isEmpty()) {
                throw Exception("http 链接没有账号密码，不是代理节点码")
            }
            val m = linkedMap("http")
            m["server"] = parts.host
            m["port"] = parts.port
            m["name"] = parts.name ?: defaultName(parts.host, parts.port)
            val raw = urlDecode(parts.userinfo)
            val colon = raw.indexOf(":")
            if (colon >= 0) {
                m["username"] = raw.substring(0, colon)
                m["password"] = raw.substring(colon + 1)
            } else {
                m["username"] = raw
            }
            return m
        }

        // ---- 传输层（vless / trojan 共用） ----

        private fun applyTransport(m: MutableMap<String, Any?>, q: Map<String, String>) {
            val type = q["type"]?.lowercase() ?: "tcp"
            when (type) {
                "ws" -> {
                    m["network"] = "ws"
                    val ws = LinkedHashMap<String, Any?>()
                    val path = q["path"]
                    if (!path.isNullOrEmpty()) ws["path"] = path
                    val host = q["host"]
                    if (!host.isNullOrEmpty()) ws["headers"] = mapOf("Host" to host)
                    if (ws.isNotEmpty()) m["ws-opts"] = ws
                }
                "grpc" -> {
                    m["network"] = "grpc"
                    val grpc = LinkedHashMap<String, Any?>()
                    val serviceName = q["serviceName"] ?: q["service-name"]
                    if (!serviceName.isNullOrEmpty()) {
                        grpc["grpc-service-name"] = serviceName
                    }
                    if (grpc.isNotEmpty()) m["grpc-opts"] = grpc
                }
                "http" -> {
                    m["network"] = "http"
                    val http = LinkedHashMap<String, Any?>()
                    val path = q["path"]
                    if (!path.isNullOrEmpty()) http["path"] = listOf(path)
                    val host = q["host"]
                    if (!host.isNullOrEmpty()) http["headers"] = mapOf("Host" to host)
                    if (http.isNotEmpty()) m["http-opts"] = http
                }
                else -> {
                    // tcp（默认）：什么都不用加
                }
            }
        }

        // ---- 拆 URI ----

        private class Parts(
            val userinfo: String,
            val host: String,
            val port: Int,
            val query: Map<String, String>,
            val name: String?
        )

        /**
         * 拆 rest（scheme:// 后面的部分）：[userinfo@]host:port[?query][#name]。
         * ss 第 2 种写法（整段 base64、没有 @）单独处理：host/port 留空，
         * 由 parseSs 从解码结果里重算。
         */
        private fun splitUri(rest: String): Parts {
            var s = rest
            var name: String? = null
            val hash = s.indexOf("#")
            if (hash >= 0) {
                name = urlDecode(s.substring(hash + 1)).ifEmpty { null }
                s = s.substring(0, hash)
            }
            var query = emptyMap<String, String>()
            val qm = s.indexOf("?")
            if (qm >= 0) {
                query = parseQuery(s.substring(qm + 1))
                s = s.substring(0, qm)
            }
            // ss 第 2 种写法：没有 @，整段是 base64(方式:密码@host:port)
            val at = s.lastIndexOf("@")
            var userinfo = ""
            var hostPort = s
            if (at >= 0) {
                userinfo = s.substring(0, at)
                hostPort = s.substring(at + 1)
            } else if (!s.contains(":") || looksLikeBase64(s)) {
                // 没有 @ 且冒号前那段像 base64：先按第 2 种写法解
                val decoded = try {
                    String(b64decode(s), StandardCharsets.UTF_8)
                } catch (e: Exception) {
                    null
                }
                if (decoded != null && decoded.contains("@")) {
                    val dat = decoded.lastIndexOf("@")
                    val creds = decoded.substring(0, dat)
                    val hp = decoded.substring(dat + 1)
                    val colon = hp.lastIndexOf(":")
                    if (colon > 0) {
                        return Parts(
                            creds, hp.substring(0, colon),
                            parsePort(hp.substring(colon + 1)),
                            query, name
                        )
                    }
                }
                // 解不开就当普通 host:port 处理，下游校验会报错
            }
            val host: String
            val port: Int
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf("]")
                if (close < 0) throw Exception("服务器地址格式不对")
                host = hostPort.substring(1, close)
                val after = hostPort.substring(close + 1)
                if (!after.startsWith(":")) throw Exception("缺少端口")
                port = parsePort(after.substring(1))
            } else {
                val colon = hostPort.lastIndexOf(":")
                if (colon < 0) throw Exception("缺少端口")
                host = hostPort.substring(0, colon)
                port = parsePort(hostPort.substring(colon + 1))
            }
            if (host.isEmpty()) throw Exception("缺少服务器地址")
            return Parts(userinfo, host, port, query, name)
        }

        private fun looksLikeBase64(s: String): Boolean {
            val t = s.trim()
            if (t.length < 8) return false
            return t.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '-' || it == '_' || it == '=' }
        }

        private fun parsePort(s: String): Int {
            val p = s.toIntOrNull() ?: throw Exception("端口不是数字：$s")
            if (p < 1 || p > 65535) throw Exception("端口超出范围：$s")
            return p
        }

        private fun parseQuery(q: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (pair in q.split("&")) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf("=")
                if (eq < 0) out[urlDecode(pair)] = ""
                else out[urlDecode(pair.substring(0, eq))] = urlDecode(pair.substring(eq + 1))
            }
            return out
        }

        private fun urlDecode(s: String): String {
            return try {
                URLDecoder.decode(s, StandardCharsets.UTF_8.name())
            } catch (e: Exception) {
                s
            }
        }

        /** base64：标准与 URL-safe 通吃，缺 padding 自动补。 */
        private fun b64decode(s: String): ByteArray {
            val t = s.trim().replace("\\s+".toRegex(), "")
                .replace('-', '+').replace('_', '/')
            val padded = t + "=".repeat((4 - t.length % 4) % 4)
            return Base64.getDecoder().decode(padded)
        }

        private fun str(v: Any?): String? = v?.toString()

        private fun num(v: Any?): Int? {
            return when (v) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull()
                else -> null
            }
        }

        private fun isTrue(v: String?): Boolean {
            return v == "1" || v.equals("true", ignoreCase = true)
        }

        private fun linkedMap(type: String): MutableMap<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            m["type"] = type
            return m
        }

        private fun defaultName(host: String, port: Int): String = "$host:$port"
    }
}
