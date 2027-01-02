package com.jcclash

/**
 * JVM 单测：v2.8.0 MCP 扩容 + 安全加固。
 * 覆盖：18 个工具清单、静态 token 鉴权（默认关）、读接口脱敏、
 * 写操作二次确认（不带 confirmed 不执行）、操作审计记录。
 */
object Mcp280Test {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testToolsList()
        testRedact()
        testAuth()
        testConfirm()
        testReadTools()
        testWriteTools()
        testAudit()
        testOldSignature()
        println("TOTAL PASSED: $passed")
    }

    private fun fullCtx(): McpServer.McpContext {
        return McpServer.McpContext(
            statusJson = { "{\"running\":true,\"node\":\"节点A\"}" },
            nodesJson = { "[\"节点A\",\"节点B\"]" },
            diagnosisJson = { "\"诊断OK\"" },
            switchNode = { it == "节点A" || it == "节点B" },
            connectionsJson = { "[{\"id\":\"1\",\"host\":\"example.com\"}]" },
            rulesJson = { "[{\"type\":\"DOMAIN-SUFFIX\",\"value\":\"example.com\"}]" },
            logsJson = { "[\"INFO 启动\"]" },
            speedTestJson = { "{\"node\":\"$it\",\"ms\":120}" },
            explainRuleJson = { "{\"domain\":\"$it\",\"rule\":\"DOMAIN-SUFFIX,example.com,PROXY\"}" },
            trafficJson = { "{\"today_up\":100,\"today_down\":200}" },
            subscriptionsJson = { "[{\"name\":\"订阅1\",\"nodes\":3}]" },
            failoverEventsJson = { "[]" },
            auditJson = { McpServer.auditJson() },
            addRule = { _, _, _ -> true },
            closeConnection = { it == "1" },
            switchMode = { it == "rule" || it == "global" || it == "direct" },
            switchSubscription = { it == "订阅1" },
            revertFailover = { true }
        )
    }

    private fun call(body: String): Pair<Int, String> {
        return McpServer.routeMcpCall(body, fullCtx())
    }

    private fun testToolsList() {
        check(McpServer.TOOL_NAMES.size == 18, "MCP 工具扩到 18 个")
        for (t in listOf(
            "list_connections", "list_rules", "get_logs", "speed_test",
            "explain_rule", "traffic_stats", "list_subscriptions",
            "get_failover_events", "audit_log", "add_rule",
            "close_connection", "switch_mode", "switch_subscription",
            "revert_failover"
        )) {
            check(McpServer.TOOL_NAMES.contains(t), "MCP 工具清单含 $t")
        }
        val list = McpServer.toolsListJson()
        check(list.contains("speed_test") && list.contains("audit_log"), "MCP tools/list 含新工具")
    }

    private fun testRedact() {
        val dirty = "{\"name\":\"节点A\",\"password\":\"p@ss\",\"uuid\":\"abc-123\"," +
            "\"secret\":\"s3cr3t\",\"sub_url\":\"https://example.com/sub?token=x\"," +
            "\"server\":\"1.2.3.4\",\"token\":\"tok123\"}"
        val clean = McpServer.redactJson(dirty)
        check(!clean.contains("p@ss") && !clean.contains("abc-123"), "脱敏：密码与 UUID 不出回环")
        check(!clean.contains("s3cr3t") && !clean.contains("tok123"), "脱敏：secret 与 token 不出回环")
        check(!clean.contains("token=x"), "脱敏：订阅 URL 不出回环")
        check(clean.contains("1.2.3.4") && clean.contains("节点A"), "脱敏：非敏感字段保留")
        check(clean.contains("\"password\":\"***\""), "脱敏：打成 ***")
        check(McpServer.redactJson("") == "", "脱敏：空串原样返回")
    }

    private fun testAuth() {
        check(
            McpServer.authorized(false, "", emptyMap(), null),
            "鉴权：默认关闭直接放行"
        )
        check(
            !McpServer.authorized(true, "tok123", emptyMap(), null),
            "鉴权：开了没带 token 拒绝"
        )
        check(
            McpServer.authorized(true, "tok123", mapOf("authorization" to "Bearer tok123"), null),
            "鉴权：Bearer token 对上放行"
        )
        check(
            !McpServer.authorized(true, "tok123", mapOf("authorization" to "Bearer wrong"), null),
            "鉴权：Bearer token 不对拒绝"
        )
        check(
            McpServer.authorized(true, "tok123", emptyMap(), "token=tok123"),
            "鉴权：?token= 对上放行"
        )
        check(
            !McpServer.authorized(true, "", emptyMap(), "token=tok123"),
            "鉴权：服务端 token 为空拒绝"
        )
        check(McpServer.generateToken().length == 32, "鉴权：生成的 token 是 32 位十六进制")
        check(McpServer.generateToken() != McpServer.generateToken(), "鉴权：两次生成的 token 不同")
    }

    private fun testConfirm() {
        McpServer.clearAuditForTest()
        var switched = false
        val ctx = McpServer.McpContext(
            switchNode = { switched = true; true },
            addRule = { _, _, _ -> true }
        )
        // 不带 confirmed：只返回影响说明，不执行。
        val noConfirm = McpServer.routeMcpCall(
            "{\"method\":\"tools/call\",\"name\":\"switch_node\",\"node\":\"节点A\"}", ctx
        )
        check(noConfirm.second.contains("requires_confirmation"), "二次确认：不带 confirmed 返回影响说明")
        check(!switched, "二次确认：不带 confirmed 不执行切换")
        check(noConfirm.second.contains("节点A"), "二次确认：影响说明里写清要切哪个节点")
        // 带 confirmed：执行。
        val yesConfirm = McpServer.routeMcpCall(
            "{\"method\":\"tools/call\",\"name\":\"switch_node\",\"node\":\"节点A\",\"confirmed\":true}", ctx
        )
        check(switched && yesConfirm.second.contains("\"switched\":true"), "二次确认：带 confirmed 执行切换")
        // add_rule 同样要确认。
        var added = false
        val ctx2 = McpServer.McpContext(addRule = { _, _, _ -> added = true; true })
        val addNo = McpServer.routeMcpCall(
            "{\"method\":\"tools/call\",\"name\":\"add_rule\",\"type\":\"DOMAIN-SUFFIX\"," +
                "\"value\":\"example.com\",\"action\":\"DIRECT\"}", ctx2
        )
        check(addNo.second.contains("requires_confirmation") && !added, "二次确认：加规则不带 confirmed 不执行")
    }

    private fun testReadTools() {
        val conns = call("{\"method\":\"tools/call\",\"name\":\"list_connections\"}")
        check(conns.second.contains("example.com"), "读工具：连接列表")
        val rules = call("{\"method\":\"tools/call\",\"name\":\"list_rules\"}")
        check(rules.second.contains("DOMAIN-SUFFIX"), "读工具：规则列表")
        val logs = call("{\"method\":\"tools/call\",\"name\":\"get_logs\"}")
        check(logs.second.contains("启动"), "读工具：日志")
        val speed = call("{\"method\":\"tools/call\",\"name\":\"speed_test\",\"node\":\"节点A\"}")
        check(speed.second.contains("\"ms\":120"), "读工具：测速")
        val speedBad = call("{\"method\":\"tools/call\",\"name\":\"speed_test\"}")
        check(speedBad.second.contains("-32602"), "读工具：测速缺 node 报 -32602")
        val explain = call("{\"method\":\"tools/call\",\"name\":\"explain_rule\",\"domain\":\"example.com\"}")
        check(explain.second.contains("PROXY"), "读工具：解释规则")
        val explainBad = call("{\"method\":\"tools/call\",\"name\":\"explain_rule\"}")
        check(explainBad.second.contains("-32602"), "读工具：解释规则缺 domain 报 -32602")
        val traffic = call("{\"method\":\"tools/call\",\"name\":\"traffic_stats\"}")
        check(traffic.second.contains("today_up"), "读工具：流量统计")
        val subs = call("{\"method\":\"tools/call\",\"name\":\"list_subscriptions\"}")
        check(subs.second.contains("订阅1"), "读工具：订阅列表")
        val events = call("{\"method\":\"tools/call\",\"name\":\"get_failover_events\"}")
        check(events.second.contains("\"result\":[]"), "读工具：故障转移事件（空）")
        val unknown = call("{\"method\":\"tools/call\",\"name\":\"no_such_tool\"}")
        check(unknown.second.contains("-32601"), "读工具：未知工具报 -32601")
    }

    private fun testWriteTools() {
        val close = call(
            "{\"method\":\"tools/call\",\"name\":\"close_connection\",\"id\":\"1\",\"confirmed\":true}"
        )
        check(close.second.contains("\"closed\":true"), "写工具：关连接（确认后执行）")
        val closeBad = call(
            "{\"method\":\"tools/call\",\"name\":\"close_connection\",\"id\":\"9\",\"confirmed\":true}"
        )
        check(closeBad.second.contains("\"closed\":false"), "写工具：关不存在的连接返回 false")
        val mode = call(
            "{\"method\":\"tools/call\",\"name\":\"switch_mode\",\"mode\":\"global\",\"confirmed\":true}"
        )
        check(mode.second.contains("\"switched\":true"), "写工具：换模式（确认后执行）")
        val sub = call(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"," +
                "\"params\":{\"name\":\"switch_subscription\"," +
                "\"arguments\":{\"name\":\"订阅1\",\"confirmed\":true}}}"
        )
        check(sub.second.contains("\"switched\":true"), "写工具：切订阅（确认后执行）")
        val revert = call(
            "{\"method\":\"tools/call\",\"name\":\"revert_failover\",\"confirmed\":true}"
        )
        check(revert.second.contains("\"reverted\":true"), "写工具：撤销切备（确认后执行）")
        val add = call(
            "{\"method\":\"tools/call\",\"name\":\"add_rule\",\"type\":\"DOMAIN-SUFFIX\"," +
                "\"value\":\"example.com\",\"action\":\"DIRECT\",\"confirmed\":true}"
        )
        check(add.second.contains("\"added\":true"), "写工具：加规则（确认后执行）")
        val addBad = call(
            "{\"method\":\"tools/call\",\"name\":\"add_rule\",\"type\":\"DOMAIN-SUFFIX\",\"confirmed\":true}"
        )
        check(addBad.second.contains("-32602"), "写工具：加规则缺参数报 -32602")
    }

    private fun testAudit() {
        McpServer.clearAuditForTest()
        call("{\"method\":\"tools/call\",\"name\":\"get_status\"}")
        call("{\"method\":\"tools/call\",\"name\":\"switch_node\",\"node\":\"节点A\",\"confirmed\":true}")
        val audit = McpServer.auditJson()
        check(audit.contains("get_status"), "审计：只读调用记下来了")
        check(audit.contains("switch_node"), "审计：写调用记下来了")
        val viaTool = call("{\"method\":\"tools/call\",\"name\":\"audit_log\"}")
        check(viaTool.second.contains("get_status"), "审计：audit_log 工具能查到记录")
    }

    private fun testOldSignature() {
        // 老 5 参数签名仍可用（V234PlusTest 的调用方式）。
        val r = McpServer.routeMcpCall(
            "{\"method\":\"tools/call\",\"name\":\"get_status\"}",
            { "{\"running\":true}" }, { "[]" }, { "{}" }, { false }
        )
        check(r.second.contains("running"), "兼容：老签名查状态仍可用")
        val bad = McpServer.routeMcpCall(
            "{\"method\":\"tools/list\"}",
            { "{}" }, { "[]" }, { "{}" }, { false }
        )
        check(bad.first == -32601, "兼容：老签名不支持的方法仍报 -32601")
    }
}
