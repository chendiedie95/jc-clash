package com.jcclash

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * MCP 服务 / AI 智能体接口（v2.3.4 追加①）。
 *
 * 本机 HTTP API + MCP（JSON-RPC 2.0 over HTTP），**默认关闭**，
 * 只监听 127.0.0.1（回环），绝不对外网暴露；噜噜（本机助手）可
 * 通过它查节点状态、切节点、跑诊断、看连接记录。
 *
 * 安全边界：
 * - 只绑 127.0.0.1：外网、局域网其他设备都连不上；
 * - 默认关闭：用户在“更多”里打开才监听，关了就停；
 * - 只读本机自己的数据 + 切自己选的节点：不读通讯录、不读别的
 *   App、不上传任何东西；没有任何鉴权绕过（本机回环本身就是边界，
 *   不额外放开权限）。
 *
 * 接口：
 * - GET  /status      代理开/关、当前节点、上下行累计
 * - GET  /nodes       节点列表（名字 + 协议）
 * - GET  /diagnosis   一键诊断文本
 * - GET  /connections 本机当前连接（只在连接页采集时才有内容）
 * - POST /switch?node=xxx   切节点（代理在跑时不断流切换）
 * - POST /mcp        MCP JSON-RPC：tools/list / tools/call
 *   （tools：get_status / list_nodes / switch_node / run_diagnosis）
 *
 * 纯 Java（java.net），不依赖 Android API，可在 JVM 上单测
 * （测试用临时端口 + 127.0.0.1 回环直连）。
 */
class McpServer(
    private val port: Int,
    private val provider: Provider
) {
    /** 数据来源：调用方（MiniVpnService）注入本机真实数据。 */
    interface Provider {
        fun statusJson(): String
        fun nodesJson(): String
        fun diagnosisJson(): String
        fun connectionsJson(): String
        /** 切节点：成功返回 true。 */
        fun switchNode(name: String): Boolean
    }

    companion object {
        /** 默认端口（只监听本机）。 */
        const val DEFAULT_PORT = 18081
        /** prefs 开关。 */
        const val PREF_ENABLED = "mcp_enabled"
        const val PREF_PORT = "mcp_port"

        @JvmStatic
        fun clampPort(p: Int): Int = if (p in 1024..65535) p else DEFAULT_PORT

        /** JSON 字符串最小转义。 */
        @JvmStatic
        fun jsonQuote(s: String?): String = ConfigGen.jsonQuote(s)

        /** 从查询串 / JSON 体里取 node 参数（两种写法都认）。 */
        @JvmStatic
        fun extractNode(query: String?, body: String?): String? {
            if (!query.isNullOrBlank()) {
                for (part in query.split("&")) {
                    val kv = part.split("=", limit = 2)
                    if (kv.size == 2 && kv[0] == "node") {
                        return try {
                            java.net.URLDecoder.decode(kv[1], "UTF-8")
                        } catch (e: Exception) {
                            kv[1]
                        }
                    }
                }
            }
            if (!body.isNullOrBlank()) {
                val m = Regex("\"node\"\\s*:\\s*\"([^\"]*)\"").find(body)
                if (m != null) return m.groupValues[1]
            }
            return null
        }

        /** MCP tools/list 的返回体（固定 4 个工具）。 */
        @JvmStatic
        fun toolsListJson(): String {
            return "{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[" +
                "{\"name\":\"get_status\",\"description\":\"查询代理开关状态与当前节点\"}," +
                "{\"name\":\"list_nodes\",\"description\":\"列出全部节点\"}," +
                "{\"name\":\"switch_node\",\"description\":\"切换到指定节点\"}," +
                "{\"name\":\"run_diagnosis\",\"description\":\"跑一次一键诊断\"}" +
                "]}}"
        }

        /**
         * MCP tools/call 的路由（纯函数，可单测）：返回 (httpCode, body)。
         * switch_node 缺 node 参数返回 -32602（无效参数）。
         */
        @JvmStatic
        fun routeMcpCall(
            body: String?,
            statusJson: () -> String,
            nodesJson: () -> String,
            diagnosisJson: () -> String,
            switchNode: (String) -> Boolean
        ): Pair<Int, String> {
            val name = Regex("\"method\"\\s*:\\s*\"tools/call\"").find(body ?: "")
                ?: return Pair(-32601, errorJson(-32601, "只支持 tools/call"))
            val tool = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").find(body ?: "")
                ?.groupValues?.getOrNull(1) ?: ""
            return when (tool) {
                "get_status" -> Pair(200, okJson(statusJson()))
                "list_nodes" -> Pair(200, okJson(nodesJson()))
                "run_diagnosis" -> Pair(200, okJson(diagnosisJson()))
                "switch_node" -> {
                    val node = extractNode(null, body)
                    if (node.isNullOrBlank()) {
                        return Pair(200, errorJson(-32602, "缺 node 参数"))
                    }
                    val ok = switchNode(node)
                    Pair(200, okJson("{\"switched\":" + ok + ",\"node\":" + jsonQuote(node) + "}"))
                }
                else -> Pair(200, errorJson(-32601, "未知工具：" + tool))
            }
        }

        @JvmStatic
        fun okJson(resultJson: String): String {
            return "{\"jsonrpc\":\"2.0\",\"result\":" + resultJson + "}"
        }

        @JvmStatic
        fun errorJson(code: Int, message: String): String {
            return "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":" + code +
                ",\"message\":" + jsonQuote(message) + "}}"
        }
    }

    @Volatile
    private var server: ServerSocket? = null
    @Volatile
    private var acceptThread: Thread? = null

    val isRunning: Boolean get() = server != null && !server!!.isClosed

    /** 只绑 127.0.0.1：传错 host 直接拒绝，绝不绑 0.0.0.0。 */
    @Synchronized
    fun start(): Boolean {
        if (isRunning) return true
        return try {
            val ss = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
            server = ss
            val t = Thread { acceptLoop(ss) }
            t.isDaemon = true
            t.start()
            acceptThread = t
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

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            try {
                val sock = ss.accept()
                val t = Thread { handle(sock) }
                t.isDaemon = true
                t.start()
            } catch (ignored: Exception) {
                break
            }
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 5000
            // 注意：Content-Length 是字节数，不是字符数。body 里有中文时
            // 按字符读会死等到超时——所以整段请求都按字节读：先读到
            // 空行（头结束），再按 Content-Length 精确读 body 字节，
            // 最后按 UTF-8 解码。
            val input = sock.getInputStream()
            val headBytes = readUntilEmptyLine(input) ?: return
            val headText = String(headBytes, StandardCharsets.UTF_8)
            val headLines = headText.split("\r\n")
            val requestLine = headLines.firstOrNull() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val rawPath = parts[1]
            val path = rawPath.substringBefore("?")
            val query = if (rawPath.contains("?")) rawPath.substringAfter("?") else null
            var contentLength = 0
            for (line in headLines.drop(1)) {
                val h = line.split(":", limit = 2)
                if (h.size == 2 && h[0].trim().equals("Content-Length", true)) {
                    contentLength = h[1].trim().toIntOrNull() ?: 0
                }
            }
            val body = if (contentLength > 0) {
                val bytes = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(bytes, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                String(bytes, 0, read, StandardCharsets.UTF_8)
            } else {
                ""
            }
            val (code, respBody) = route(method, path, query, body)
            writeResponse(sock.getOutputStream(), code, respBody)
        } catch (ignored: Exception) {
        } finally {
            try {
                sock.close()
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * 从流里读到第一个空行（\r\n\r\n）为止，返回头部分的字节；
     * 读不到返回 null。一次只读一个字节，头很小，不心疼。
     */
    private fun readUntilEmptyLine(input: java.io.InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var lastFour = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            lastFour = ((lastFour shl 8) or (b and 0xFF)) and 0xFFFFFFFF.toInt()
            if (out.size() >= 4 && lastFour == 0x0D0A0D0A) {
                return out.toByteArray()
            }
            if (out.size() > 8192) return null
        }
    }

    /** 路由（纯逻辑抽出来方便单测 handle 之外的部分）。 */
    fun route(method: String, path: String, query: String?, body: String?): Pair<Int, String> {
        return when {
            method == "GET" && path == "/status" -> Pair(200, provider.statusJson())
            method == "GET" && path == "/nodes" -> Pair(200, provider.nodesJson())
            method == "GET" && path == "/diagnosis" -> Pair(200, provider.diagnosisJson())
            method == "GET" && path == "/connections" -> Pair(200, provider.connectionsJson())
            method == "POST" && path == "/switch" -> {
                val node = extractNode(query, body)
                if (node.isNullOrBlank()) {
                    Pair(400, "{\"ok\":false,\"error\":\"缺 node 参数\"}")
                } else {
                    val ok = provider.switchNode(node)
                    Pair(200, "{\"ok\":" + ok + ",\"node\":" + jsonQuote(node) + "}")
                }
            }
            method == "POST" && path == "/mcp" -> {
                if ((body ?: "").contains("\"tools/list\"")) {
                    Pair(200, toolsListJson())
                } else {
                    // JSON-RPC 错误码（-32601 等）是 body 里的概念，不能当
                    // HTTP 状态码写出去：HTTP 层一律 200，错误放 JSON 里。
                    val (code, respBody) = routeMcpCall(
                        body,
                        { provider.statusJson() },
                        { provider.nodesJson() },
                        { provider.diagnosisJson() },
                        { provider.switchNode(it) }
                    )
                    Pair(if (code < 100) 200 else code, respBody)
                }
            }
            else -> Pair(404, "{\"ok\":false,\"error\":\"未知接口\"}")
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
