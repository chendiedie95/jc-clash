package com.jcclash

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * 配置云同步：局域网同步（并入“配置云同步”）。
 *
 * 同步方式说明（诚实边界）：
 * - iCloud：安卓上没有 iCloud，**不做**——苹果的云盘只在苹果
 *   设备上有，安卓装不上 iCloud 客户端，这部分没法做；
 * - WebDAV：上一轮已做（SyncShare，用户自备服务器）；
 * - 局域网同步（本文件）：同一 Wi-Fi 下两台设备互相同步——
 *   一台开“局域网同步服务”（只监听本机 Wi-Fi IP，不对外网），
 *   另一台填对方 IP 点“同步”，配置（订阅链接列表 + 节点选择 +
 *   分流模式 + 自建规则）以 JSON 发过去；只同步配置，不同步
 *   密码、token、订阅链接里的敏感参数以外的东西——订阅链接
 *   本身就是凭证，只在用户主动点同步时发，不自动广播。
 *
 * 纯 Java（java.net），不依赖 Android API，可在 JVM 上单测
 * （测试用 127.0.0.1 回环直连）。
 */
class LanSync private constructor() {

    /** 一份同步载荷。 */
    class Payload(
        /** 设备名。 */
        @JvmField val device: String,
        /** 订阅链接列表。 */
        @JvmField val subUrls: List<String>,
        /** 当前选的节点。 */
        @JvmField val selectedNode: String,
        /** 分流模式（rule/global/direct）。 */
        @JvmField val mode: String,
        /** 自建规则（custom_rules 文本）。 */
        @JvmField val customRules: String,
        /** 时间戳（毫秒）。 */
        @JvmField val timeMs: Long
    )

    companion object {
        /** 局域网同步端口。 */
        const val DEFAULT_PORT = 18082

        /** prefs 开关。 */
        const val PREF_ENABLED = "lan_sync_enabled"

        /** 校验同步目标：返回中文错误，null 表示可用。 */
        @JvmStatic
        fun validateTarget(host: String?, port: Int): String? {
            val h = host?.trim() ?: ""
            if (h.isEmpty()) return "请填对方设备的 IP 地址"
            if (!h.matches(Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$"))) {
                return "IP 地址格式不对，如 192.168.1.5"
            }
            if (h == "127.0.0.1" || h.startsWith("127.")) {
                return "填对方设备的局域网 IP，不是 127.0.0.1"
            }
            if (port < 1 || port > 65535) return "端口应在 1–65535 之间"
            return null
        }

        /** 载荷转 JSON（最小拼装，不引 JSON 库）。 */
        @JvmStatic
        fun toJson(p: Payload): String {
            val sb = StringBuilder()
            sb.append("{\"device\":").append(ConfigGen.jsonQuote(p.device))
            sb.append(",\"subUrls\":[")
            sb.append(p.subUrls.joinToString(",") { ConfigGen.jsonQuote(it) })
            sb.append("],\"selectedNode\":").append(ConfigGen.jsonQuote(p.selectedNode))
            sb.append(",\"mode\":").append(ConfigGen.jsonQuote(p.mode))
            sb.append(",\"customRules\":").append(ConfigGen.jsonQuote(p.customRules))
            sb.append(",\"timeMs\":").append(p.timeMs).append("}")
            return sb.toString()
        }

        /** JSON 解析回载荷（最小解析，解析失败返回 null）。 */
        @JvmStatic
        fun fromJson(json: String?): Payload? {
            if (json.isNullOrBlank()) return null
            fun str(key: String): String? {
                val m = Regex("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(json)
                    ?: return null
                return m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
            }
            fun arr(key: String): List<String> {
                val m = Regex("\"" + key + "\"\\s*:\\s*\\[([^]]*)]").find(json)
                    ?: return emptyList()
                if (m.groupValues[1].trim().isEmpty()) return emptyList()
                return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(m.groupValues[1])
                    .map { it.groupValues[1] }.toList()
            }
            val timeM = Regex("\"timeMs\"\\s*:\\s*(\\d+)").find(json)
                ?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val device = str("device") ?: return null
            return Payload(
                device, arr("subUrls"), str("selectedNode") ?: "",
                str("mode") ?: "rule", str("customRules") ?: "", timeM
            )
        }

        /**
         * 推一次同步（阻塞调用，只能在后台线程里用）：
         * POST http://<host>:<port>/sync，返回对方回的 JSON。
         */
        @JvmStatic
        fun push(host: String, port: Int, payload: Payload, timeoutMs: Int): String? {
            if (validateTarget(host, port) != null) return null
            var conn: HttpURLConnection? = null
            try {
                val url = URL("http://$host:$port/sync")
                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val body = toJson(payload).toByteArray(StandardCharsets.UTF_8)
                conn.setRequestProperty("Content-Length", body.size.toString())
                conn.outputStream.use { os: OutputStream -> os.write(body) }
                if (conn.responseCode != 200) return null
                return BufferedReader(
                    InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)
                ).use { it.readText() }
            } catch (ignored: Exception) {
                return null
            } finally {
                conn?.disconnect()
            }
        }

        /** 收到同步时的处理：解析载荷，成功返回 Payload，失败返回 null。 */
        @JvmStatic
        fun handleSyncRequest(body: String?): Payload? {
            return fromJson(body)
        }
    }

    /** 局域网同步服务端（只监听指定的局域网 IP，不绑 0.0.0.0）。 */
    class Server(
        private val bindIp: String,
        private val port: Int,
        private val onPayload: (Payload) -> String
    ) {
        @Volatile
        private var server: ServerSocket? = null

        val isRunning: Boolean get() = server != null && !server!!.isClosed

        @Synchronized
        fun start(): Boolean {
            if (isRunning) return true
            return try {
                val ss = ServerSocket(port, 8, InetAddress.getByName(bindIp))
                server = ss
                val t = Thread {
                    while (!ss.isClosed) {
                        try {
                            val sock = ss.accept()
                            val th = Thread { handle(sock) }
                            th.isDaemon = true
                            th.start()
                        } catch (ignored: Exception) {
                            break
                        }
                    }
                }
                t.isDaemon = true
                t.start()
                true
            } catch (e: Exception) {
                false
            }
        }

        @Synchronized
        fun stop() {
            try {
                server?.close()
            } catch (ignored: Exception) {
            }
            server = null
        }

        private fun handle(sock: Socket) {
            try {
                sock.soTimeout = 5000
                // 注意：Content-Length 是字节数，不是字符数。body 里有中文时
                // 按字符读会死等到超时——整段请求都按字节读（与 McpServer 同款修法）。
                val input = sock.getInputStream()
                val headBytes = readUntilEmptyLine(input) ?: return
                val headText = String(headBytes, StandardCharsets.UTF_8)
                val headLines = headText.split("\r\n")
                val requestLine = headLines.firstOrNull() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2 || parts[0] != "POST" || parts[1] != "/sync") {
                    writeResponse(sock.getOutputStream(), 404, "{\"ok\":false}")
                    return
                }
                var contentLength = 0
                for (line in headLines.drop(1)) {
                    val h = line.split(":", limit = 2)
                    if (h.size == 2 && h[0].trim().equals("Content-Length", true)) {
                        contentLength = h[1].trim().toIntOrNull() ?: 0
                    }
                }
                val bytes = ByteArray(maxOf(0, contentLength))
                var read = 0
                while (read < contentLength) {
                    val n = input.read(bytes, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                val payload = handleSyncRequest(
                    String(bytes, 0, read, StandardCharsets.UTF_8)
                )
                if (payload == null) {
                    writeResponse(sock.getOutputStream(), 400, "{\"ok\":false}")
                } else {
                    val resp = onPayload(payload)
                    writeResponse(sock.getOutputStream(), 200, resp)
                }
            } catch (ignored: Exception) {
            } finally {
                try {
                    sock.close()
                } catch (ignored: Exception) {
                }
            }
        }

        /** 从流里读到第一个空行（\r\n\r\n）为止，返回头部分的字节；读不到返回 null。 */
        private fun readUntilEmptyLine(input: InputStream): ByteArray? {
            val out = ByteArrayOutputStream()
            var lastFour = 0
            while (true) {
                val b = input.read()
                if (b < 0) return null
                out.write(b)
                lastFour = ((lastFour shl 8) or (b and 0xFF))
                if (out.size() >= 4 && lastFour == 0x0D0A0D0A) {
                    return out.toByteArray()
                }
                if (out.size() > 8192) return null
            }
        }

        private fun writeResponse(out: OutputStream, code: Int, body: String) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            val head = "HTTP/1.1 $code OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            out.write(head.toByteArray(StandardCharsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }
}
