package com.jcclash

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * MCP 服务 / AI 智能体接口（v2.3.4 追加①；v2.8.0 扩容 + 安全加固）。
 *
 * 本机 HTTP API + MCP（JSON-RPC 2.0 over HTTP），**默认关闭**，
 * 只监听 127.0.0.1（回环），绝不对外网暴露；噜噜（本机助手）可
 * 通过它查节点状态、切节点、跑诊断、看连接记录。
 *
 * 安全边界：
 * - 只绑 127.0.0.1：外网、局域网其他设备都连不上；
 * - 默认关闭：用户在“更多”里打开才监听，关了就停；
 * - 只读本机自己的数据 + 切自己选的节点：不读通讯录、不读别的
 *   App、不上传任何东西；不监视别人；
 * - v2.8.0 静态 token 鉴权（默认关闭，可开关；不要上 OAuth 2.1
 *   全套——对本机回环太重）：开了之后请求须带
 *   `Authorization: Bearer <token>` 或 `?token=<token>`；
 * - v2.8.0 读接口脱敏：节点密码、UUID、私钥、订阅 URL、控制器
 *   secret 等敏感字段不出回环（值一律打成 ***）；
 * - v2.8.0 写操作二次确认：不带 `confirmed: true` 就只返回
 *   影响说明，不执行；
 * - v2.8.0 操作审计：每次 MCP 调用都记一笔（最近 100 条），
 *   可用 audit_log 工具查。
 *
 * 接口：
 * - GET  /status /nodes /diagnosis /connections /rules /logs
 *   /traffic /subscriptions /failover-events /audit
 * - POST /switch?node=xxx   切节点（代理在跑时不断流切换；本机
 *   界面/直调接口，不走二次确认——二次确认只针对 MCP tools/call
 *   里的写工具）
 * - POST /mcp        MCP JSON-RPC：tools/list / tools/call
 *   （18 个工具：get_status / list_nodes / switch_node /
 *   run_diagnosis / list_connections / list_rules / get_logs /
 *   speed_test / explain_rule / traffic_stats / list_subscriptions /
 *   get_failover_events / audit_log / add_rule / close_connection /
 *   switch_mode / switch_subscription / revert_failover）
 *
 * 纯 Java（java.net），不依赖 Android API，可在 JVM 上单测
 * （测试用临时端口 + 127.0.0.1 回环直连）。
 */
class McpServer(
    private val port: Int,
    private val provider: Provider,
    private val tokenEnabled: Boolean = false,
    private val token: String = ""
) {
    /** 数据来源：调用方（MiniVpnService / MainActivity）注入本机真实数据。 */
    interface Provider {
        fun statusJson(): String
        fun nodesJson(): String
        fun diagnosisJson(): String
        fun connectionsJson(): String
        /** 切节点：成功返回 true。 */
        fun switchNode(name: String): Boolean

        // ---- v2.8.0 新增：默认实现返回“不可用”，老调用方不用改 ----
        /** 本机当前连接列表 JSON。 */
        fun connectionsListJson(): String = "[]"
        /** 自定义规则列表 JSON。 */
        fun rulesJson(): String = "[]"
        /** 最近日志行 JSON。 */
        fun logsJson(): String = "[]"
        /** 给指定节点测速（返回 {"node","ms","method"} 等）。 */
        fun speedTestJson(node: String): String =
            "{\"ok\":false,\"error\":\"测速不可用\"}"
        /** 解释某域名会走哪条规则（返回 {"domain","rule","target"} 等）。 */
        fun explainRuleJson(domain: String): String =
            "{\"ok\":false,\"error\":\"规则解释不可用\"}"
        /** 流量统计 JSON（今日/本月等）。 */
        fun trafficJson(): String = "{}"
        /** 订阅列表 JSON（只含名字与节点数，不含 URL）。 */
        fun subscriptionsJson(): String = "[]"
        /** 故障转移事件 JSON。 */
        fun failoverEventsJson(): String = "[]"
        /** 操作审计 JSON（默认走 McpServer 的静态审计记录）。 */
        fun auditJson(): String = McpServer.auditJson()

        /** 加一条自定义规则：成功返回 true。 */
        fun addRule(type: String, value: String, action: String): Boolean = false
        /** 关一条连接：成功返回 true。 */
        fun closeConnection(id: String): Boolean = false
        /** 换模式（rule/global/direct）：成功返回 true。 */
        fun switchMode(mode: String): Boolean = false
        /** 切订阅：成功返回 true。 */
        fun switchSubscription(name: String): Boolean = false
        /** 撤销上次故障转移（切回原节点）：成功返回 true。 */
        fun revertFailover(): Boolean = false
    }

    /** MCP 调用上下文：全部工具的数据来源（调用方注入）。 */
    class McpContext(
        @JvmField val statusJson: () -> String = { "{}" },
        @JvmField val nodesJson: () -> String = { "[]" },
        @JvmField val diagnosisJson: () -> String = { "\"\"" },
        @JvmField val switchNode: (String) -> Boolean = { false },
        @JvmField val connectionsJson: () -> String = { "[]" },
        @JvmField val rulesJson: () -> String = { "[]" },
        @JvmField val logsJson: () -> String = { "[]" },
        @JvmField val speedTestJson: (String) -> String =
            { "{\"ok\":false,\"error\":\"测速不可用\"}" },
        @JvmField val explainRuleJson: (String) -> String =
            { "{\"ok\":false,\"error\":\"规则解释不可用\"}" },
        @JvmField val trafficJson: () -> String = { "{}" },
        @JvmField val subscriptionsJson: () -> String = { "[]" },
        @JvmField val failoverEventsJson: () -> String = { "[]" },
        @JvmField val auditJson: () -> String = { McpServer.auditJson() },
        @JvmField val addRule: (String, String, String) -> Boolean =
            { _, _, _ -> false },
        @JvmField val closeConnection: (String) -> Boolean = { false },
        @JvmField val switchMode: (String) -> Boolean = { false },
        @JvmField val switchSubscription: (String) -> Boolean = { false },
        @JvmField val revertFailover: () -> Boolean = { false }
    )

    companion object {
        /** 默认端口（只监听本机）。 */
        const val DEFAULT_PORT = 18081
        /** prefs 开关。 */
        const val PREF_ENABLED = "mcp_enabled"
        const val PREF_PORT = "mcp_port"
        /** v2.8.0：静态 token 鉴权开关与 token（默认关闭）。 */
        const val PREF_TOKEN_ENABLED = "mcp_token_enabled"
        const val PREF_TOKEN = "mcp_token"

        /** 生成一个随机静态 token（32 位十六进制，本机保存）。 */
        @JvmStatic
        fun generateToken(): String {
            val rnd = java.security.SecureRandom()
            val bytes = ByteArray(16)
            rnd.nextBytes(bytes)
            val sb = StringBuilder()
            for (b in bytes) sb.append(String.format("%02x", b))
            return sb.toString()
        }

        /** 鉴权：token 没开直接放行；开了要 Bearer 头或 ?token= 对上。 */
        @JvmStatic
        fun authorized(
            tokenEnabled: Boolean, token: String,
            headers: Map<String, String>?, query: String?
        ): Boolean {
            if (!tokenEnabled) return true
            if (token.isEmpty()) return false
            val auth = headers?.entries?.firstOrNull {
                it.key.equals("authorization", ignoreCase = true)
            }?.value?.trim() ?: ""
            if (auth.startsWith("Bearer ")) {
                if (auth.substring(7).trim() == token) return true
            }
            if (!query.isNullOrBlank()) {
                for (part in query.split("&")) {
                    val kv = part.split("=", limit = 2)
                    if (kv.size == 2 && kv[0] == "token") {
                        val v = try {
                            java.net.URLDecoder.decode(kv[1], "UTF-8")
                        } catch (e: Exception) {
                            kv[1]
                        }
                        if (v == token) return true
                    }
                }
            }
            return false
        }

        @JvmStatic
        fun clampPort(p: Int): Int = if (p in 1024..65535) p else DEFAULT_PORT

        /** JSON 字符串最小转义。 */
        @JvmStatic
        fun jsonQuote(s: String?): String = ConfigGen.jsonQuote(s)

        /** 从查询串 / JSON 体里取 node 参数（两种写法都认）。 */
        @JvmStatic
        fun extractNode(query: String?, body: String?): String? {
            return extractStringParam(query, body, "node")
        }

        /** 从查询串 / JSON 体里取指定字符串参数。 */
        @JvmStatic
        fun extractStringParam(query: String?, body: String?, key: String): String? {
            if (!query.isNullOrBlank()) {
                for (part in query.split("&")) {
                    val kv = part.split("=", limit = 2)
                    if (kv.size == 2 && kv[0] == key) {
                        return try {
                            java.net.URLDecoder.decode(kv[1], "UTF-8")
                        } catch (e: Exception) {
                            kv[1]
                        }
                    }
                }
            }
            if (!body.isNullOrBlank()) {
                val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"([^\"]*)\"").find(body)
                if (m != null) return m.groupValues[1]
            }
            return null
        }

        /** 从 JSON 体里取布尔参数（confirmed 这类）。 */
        @JvmStatic
        fun extractBoolParam(body: String?, key: String): Boolean {
            if (body.isNullOrBlank()) return false
            val m = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(true|false)").find(body)
            return m?.groupValues?.getOrNull(1) == "true"
        }

        /** 敏感字段清单：这些键的值一律不出回环，打成 ***。 */
        @JvmField
        val SENSITIVE_KEYS: Set<String> = setOf(
            "password", "passwd", "uuid", "private-key", "private_key",
            "secret", "token", "authorization", "auth",
            "sub_url", "subscription_url", "subscription", "url"
        )

        /**
         * 读接口脱敏：把 JSON 里敏感键的值打成 ***。
         * 只处理 `"key": "value"` 这种字符串值；不是 JSON 的原样返回。
         */
        @JvmStatic
        fun redactJson(json: String?): String {
            if (json.isNullOrBlank()) return json ?: ""
            var out: String = json ?: ""
            for (key in SENSITIVE_KEYS) {
                val re = Regex(
                    "\"" + Regex.escape(key) + "\"\\s*:\\s*\"[^\"]*\"",
                    RegexOption.IGNORE_CASE
                )
                out = re.replace(out, "\"$key\":\"***\"")
            }
            return out
        }

        // ---- v2.8.0 操作审计（静态环，最近 100 条） ----
        private const val AUDIT_MAX = 100
        private val auditEvents = ArrayList<String>()

        /** 记一笔审计（tool：工具名；ok：是否执行成功；detail：简短说明）。 */
        @JvmStatic
        @Synchronized
        fun recordAudit(tool: String, ok: Boolean, detail: String) {
            val entry = "{\"t\":" + System.currentTimeMillis() +
                ",\"tool\":" + jsonQuote(tool) +
                ",\"ok\":" + ok +
                ",\"detail\":" + jsonQuote(detail.take(200)) + "}"
            auditEvents.add(entry)
            while (auditEvents.size > AUDIT_MAX) auditEvents.removeAt(0)
        }

        /** 审计记录 JSON（新→旧）。 */
        @JvmStatic
        @Synchronized
        fun auditJson(): String {
            return "{\"events\":[" + auditEvents.reversed().joinToString(",") + "]}"
        }

        /** 单测用：清掉审计记录。 */
        @JvmStatic
        @Synchronized
        fun clearAuditForTest() {
            auditEvents.clear()
        }

        /** MCP 工具清单（v2.8.0：18 个）。 */
        @JvmField
        val TOOL_NAMES: List<String> = listOf(
            "get_status", "list_nodes", "switch_node", "run_diagnosis",
            "list_connections", "list_rules", "get_logs", "speed_test",
            "explain_rule", "traffic_stats", "list_subscriptions",
            "get_failover_events", "audit_log",
            "add_rule", "close_connection", "switch_mode",
            "switch_subscription", "revert_failover"
        )

        /** 写操作（要二次确认的工具）。 */
        @JvmField
        val WRITE_TOOLS: Set<String> = setOf(
            "switch_node", "add_rule", "close_connection",
            "switch_mode", "switch_subscription", "revert_failover"
        )

        /** MCP tools/list 的返回体（18 个工具）。 */
        @JvmStatic
        fun toolsListJson(): String {
            val descs = mapOf(
                "get_status" to "查询代理开关状态与当前节点",
                "list_nodes" to "列出全部节点",
                "switch_node" to "切换到指定节点（写操作，需 confirmed 确认）",
                "run_diagnosis" to "跑一次一键诊断",
                "list_connections" to "列出本机当前连接",
                "list_rules" to "列出自定义规则",
                "get_logs" to "读取最近日志",
                "speed_test" to "给指定节点测速",
                "explain_rule" to "解释某域名会走哪条规则",
                "traffic_stats" to "流量统计（今日/本月）",
                "list_subscriptions" to "列出订阅（不含链接）",
                "get_failover_events" to "故障转移事件记录",
                "audit_log" to "MCP 操作审计记录",
                "add_rule" to "加一条自定义规则（写操作，需 confirmed 确认）",
                "close_connection" to "关闭一条连接（写操作，需 confirmed 确认）",
                "switch_mode" to "切换模式 rule/global/direct（写操作，需 confirmed 确认）",
                "switch_subscription" to "切换订阅（写操作，需 confirmed 确认）",
                "revert_failover" to "撤销上次故障转移，切回原节点（写操作，需 confirmed 确认）"
            )
            val sb = StringBuilder("{\"jsonrpc\":\"2.0\",\"result\":{\"tools\":[")
            for ((i, name) in TOOL_NAMES.withIndex()) {
                if (i > 0) sb.append(",")
                sb.append("{\"name\":").append(jsonQuote(name))
                    .append(",\"description\":")
                    .append(jsonQuote(descs[name] ?: name)).append("}")
            }
            return sb.append("]}}").toString()
        }

        /**
         * MCP tools/call 的路由（纯函数，可单测）：返回 (httpCode, body)。
         * 老签名（5 个参数）保留兼容：新工具走默认“不可用”，switch_node
         * 不带 confirmed 时只返回影响说明（V234PlusTest 的旧调用只断言
         * HTTP 200，不受影响）。
         */
        @JvmStatic
        fun routeMcpCall(
            body: String?,
            statusJson: () -> String,
            nodesJson: () -> String,
            diagnosisJson: () -> String,
            switchNode: (String) -> Boolean
        ): Pair<Int, String> {
            return routeMcpCall(
                body,
                McpContext(
                    statusJson = statusJson,
                    nodesJson = nodesJson,
                    diagnosisJson = diagnosisJson,
                    switchNode = switchNode
                )
            )
        }


        /** 写操作没带 confirmed 时返回的影响说明（不执行）。 */
        @JvmStatic
        fun needsConfirmationJson(tool: String, impact: String): String {
            return okJson(
                "{\"ok\":false,\"requires_confirmation\":true," +
                    "\"tool\":" + jsonQuote(tool) +
                    ",\"impact\":" + jsonQuote(impact) + "}"
            )
        }

        /**
         * 从 JSON-RPC 体里取 params.arguments 那个对象（没有就返回整份 body）。
         * 标准格式 {"method":"tools/call","params":{"name":...,"arguments":{...}}}
         * 里工具名和参数可能同名（如 switch_subscription 的参数也叫 name），
         * 参数必须从 arguments 对象里取，不能在整份 body 里抓第一个。
         */
        @JvmStatic
        fun argumentsBody(body: String?): String? {
            if (body.isNullOrBlank()) return body
            val idx = body.indexOf("\"arguments\"")
            if (idx < 0) return body
            var i = body.indexOf('{', idx)
            if (i < 0) return body
            var depth = 0
            var inStr = false
            var esc = false
            val start = i
            while (i < body.length) {
                val c = body[i]
                if (inStr) {
                    if (esc) esc = false
                    else if (c == '\\') esc = true
                    else if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) return body.substring(start, i + 1)
                        }
                    }
                }
                i++
            }
            return body
        }

        /**
         * MCP tools/call 的路由（新签名，走 McpContext）。
         * 只读工具直接执行；写工具没带 confirmed:true 只返回影响说明。
         */
        @JvmStatic
        fun routeMcpCall(body: String?, ctx: McpContext): Pair<Int, String> {
            Regex("\"method\"\\s*:\\s*\"tools/call\"").find(body ?: "")
                ?: return Pair(-32601, errorJson(-32601, "只支持 tools/call"))
            val tool = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").find(body ?: "")
                ?.groupValues?.getOrNull(1) ?: ""
            // 参数从 params.arguments 里取（没有 arguments 就用整份 body）。
            val args = argumentsBody(body)
            val confirmed = extractBoolParam(args, "confirmed")
            // 写操作二次确认（不带 confirmed 就只返回影响说明，不执行）。
            if (tool in WRITE_TOOLS && !confirmed) {
                val impact = when (tool) {
                    "switch_node" -> {
                        val node = extractNode(null, args) ?: ""
                        "将切换到节点“$node”。确认后执行（confirmed=true）。"
                    }
                    "add_rule" -> {
                        val t = extractStringParam(null, args, "type") ?: ""
                        val v = extractStringParam(null, args, "value") ?: ""
                        val a = extractStringParam(null, args, "action")
                            ?: extractStringParam(null, args, "target") ?: ""
                        "将添加规则：$t,$v → $a。确认后执行（confirmed=true）。"
                    }
                    "close_connection" -> {
                        val id = extractStringParam(null, args, "id") ?: ""
                        "将关闭连接 $id。确认后执行（confirmed=true）。"
                    }
                    "switch_mode" -> {
                        val m = extractStringParam(null, args, "mode") ?: ""
                        "将切换模式为 $m。确认后执行（confirmed=true）。"
                    }
                    "switch_subscription" -> {
                        val n = extractStringParam(null, args, "name") ?: ""
                        "将切换到订阅“$n”并重新加载节点。确认后执行（confirmed=true）。"
                    }
                    "revert_failover" -> "将切回上次故障转移前的原节点。确认后执行（confirmed=true）。"
                    else -> "该操作需要确认（confirmed=true）。"
                }
                recordAudit(tool, false, "需二次确认，未执行")
                return Pair(200, needsConfirmationJson(tool, impact))
            }
            val result: Pair<Int, String> = when (tool) {
                "get_status" -> Pair(200, okJson(redactJson(ctx.statusJson())))
                "list_nodes" -> Pair(200, okJson(redactJson(ctx.nodesJson())))
                "run_diagnosis" -> Pair(200, okJson(redactJson(ctx.diagnosisJson())))
                "list_connections" -> Pair(200, okJson(redactJson(ctx.connectionsJson())))
                "list_rules" -> Pair(200, okJson(redactJson(ctx.rulesJson())))
                "get_logs" -> Pair(200, okJson(redactJson(ctx.logsJson())))
                "traffic_stats" -> Pair(200, okJson(redactJson(ctx.trafficJson())))
                "list_subscriptions" -> Pair(200, okJson(redactJson(ctx.subscriptionsJson())))
                "get_failover_events" -> Pair(200, okJson(redactJson(ctx.failoverEventsJson())))
                "audit_log" -> Pair(200, okJson(redactJson(ctx.auditJson())))
                "speed_test" -> {
                    val node = extractNode(null, args)
                    if (node.isNullOrBlank()) {
                        Pair(200, errorJson(-32602, "缺 node 参数"))
                    } else {
                        Pair(200, okJson(redactJson(ctx.speedTestJson(node))))
                    }
                }
                "explain_rule" -> {
                    val domain = extractStringParam(null, args, "domain")
                    if (domain.isNullOrBlank()) {
                        Pair(200, errorJson(-32602, "缺 domain 参数"))
                    } else {
                        Pair(200, okJson(redactJson(ctx.explainRuleJson(domain))))
                    }
                }
                "switch_node" -> {
                    val node = extractNode(null, args)
                    if (node.isNullOrBlank()) {
                        Pair(200, errorJson(-32602, "缺 node 参数"))
                    } else {
                        val ok = ctx.switchNode(node)
                        Pair(200, okJson("{\"switched\":" + ok + ",\"node\":" + jsonQuote(node) + "}"))
                    }
                }
                "add_rule" -> {
                    val t = extractStringParam(null, args, "type") ?: ""
                    val v = extractStringParam(null, args, "value") ?: ""
                    val a = extractStringParam(null, args, "action")
                        ?: extractStringParam(null, args, "target") ?: ""
                    if (t.isBlank() || v.isBlank() || a.isBlank()) {
                        Pair(200, errorJson(-32602, "缺 type/value/action 参数"))
                    } else {
                        val ok = ctx.addRule(t, v, a)
                        Pair(200, okJson("{\"added\":" + ok + "}"))
                    }
                }
                "close_connection" -> {
                    val id = extractStringParam(null, args, "id")
                    if (id.isNullOrBlank()) {
                        Pair(200, errorJson(-32602, "缺 id 参数"))
                    } else {
                        val ok = ctx.closeConnection(id)
                        Pair(200, okJson("{\"closed\":" + ok + "}"))
                    }
                }
                "switch_mode" -> {
                    val m = extractStringParam(null, args, "mode") ?: ""
                    if (m.isBlank()) {
                        Pair(200, errorJson(-32602, "缺 mode 参数"))
                    } else {
                        val ok = ctx.switchMode(m)
                        Pair(200, okJson("{\"switched\":" + ok + ",\"mode\":" + jsonQuote(m) + "}"))
                    }
                }
                "switch_subscription" -> {
                    val n = extractStringParam(null, args, "name")
                    if (n.isNullOrBlank()) {
                        Pair(200, errorJson(-32602, "缺 name 参数"))
                    } else {
                        val ok = ctx.switchSubscription(n)
                        Pair(200, okJson("{\"switched\":" + ok + ",\"name\":" + jsonQuote(n) + "}"))
                    }
                }
                "revert_failover" -> {
                    val ok = ctx.revertFailover()
                    Pair(200, okJson("{\"reverted\":" + ok + "}"))
                }
                else -> Pair(200, errorJson(-32601, "未知工具：" + tool))
            }
            val okFlag = result.second.contains("\"error\"").not()
            recordAudit(tool, okFlag, if (tool in WRITE_TOOLS) "已执行" else "只读")
            return result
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
            val headers = HashMap<String, String>()
            for (line in headLines.drop(1)) {
                val h = line.split(":", limit = 2)
                if (h.size == 2) {
                    headers[h[0].trim().lowercase()] = h[1].trim()
                    if (h[0].trim().equals("Content-Length", true)) {
                        contentLength = h[1].trim().toIntOrNull() ?: 0
                    }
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
            val (code, respBody) = route(method, path, query, body, headers)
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

    /** 路由（4 参数老签名，headers 为空；鉴权默认放行）。 */
    fun route(method: String, path: String, query: String?, body: String?): Pair<Int, String> {
        return route(method, path, query, body, emptyMap())
    }

    /** 路由（纯逻辑抽出来方便单测 handle 之外的部分）。 */
    fun route(
        method: String, path: String, query: String?, body: String?,
        headers: Map<String, String>
    ): Pair<Int, String> {
        // v2.8.0：静态 token 鉴权开了就先验 token（默认关闭时直接放行）。
        if (!authorized(tokenEnabled, token, headers, query)) {
            return Pair(401, "{\"ok\":false,\"error\":\"MCP token 未通过\"}")
        }
        return when {
            method == "GET" && path == "/status" -> Pair(200, redactJson(provider.statusJson()))
            method == "GET" && path == "/nodes" -> Pair(200, redactJson(provider.nodesJson()))
            method == "GET" && path == "/diagnosis" -> Pair(200, redactJson(provider.diagnosisJson()))
            method == "GET" && path == "/connections" ->
                Pair(200, redactJson(provider.connectionsListJson()))
            method == "GET" && path == "/rules" -> Pair(200, redactJson(provider.rulesJson()))
            method == "GET" && path == "/logs" -> Pair(200, redactJson(provider.logsJson()))
            method == "GET" && path == "/traffic" -> Pair(200, redactJson(provider.trafficJson()))
            method == "GET" && path == "/subscriptions" ->
                Pair(200, redactJson(provider.subscriptionsJson()))
            method == "GET" && path == "/failover-events" ->
                Pair(200, redactJson(provider.failoverEventsJson()))
            method == "GET" && path == "/audit" -> Pair(200, redactJson(provider.auditJson()))
            method == "POST" && path == "/switch" -> {
                val node = extractNode(query, body)
                if (node.isNullOrBlank()) {
                    Pair(400, "{\"ok\":false,\"error\":\"缺 node 参数\"}")
                } else {
                    val ok = provider.switchNode(node)
                    recordAudit("switch_node(rest)", ok, node)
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
                        McpContext(
                            statusJson = { provider.statusJson() },
                            nodesJson = { provider.nodesJson() },
                            diagnosisJson = { provider.diagnosisJson() },
                            switchNode = { provider.switchNode(it) },
                            connectionsJson = { provider.connectionsListJson() },
                            rulesJson = { provider.rulesJson() },
                            logsJson = { provider.logsJson() },
                            speedTestJson = { provider.speedTestJson(it) },
                            explainRuleJson = { provider.explainRuleJson(it) },
                            trafficJson = { provider.trafficJson() },
                            subscriptionsJson = { provider.subscriptionsJson() },
                            failoverEventsJson = { provider.failoverEventsJson() },
                            auditJson = { provider.auditJson() },
                            addRule = { t, v, a -> provider.addRule(t, v, a) },
                            closeConnection = { provider.closeConnection(it) },
                            switchMode = { provider.switchMode(it) },
                            switchSubscription = { provider.switchSubscription(it) },
                            revertFailover = { provider.revertFailover() }
                        )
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
