package com.jcclash

import com.jcclash.core.CoreConfig
import com.jcclash.core.CoreDelayMethod
import com.jcclash.core.CoreException
import com.jcclash.core.CoreMode
import com.jcclash.core.CoreNode
import com.jcclash.core.CoreState
import com.jcclash.core.JcCore
import com.jcclash.core.JcCorePort
import com.jcclash.core.isJcCoreEligible
import com.jcclash.core.explainJcCoreIneligible

/**
 * 自研核适配器单测（2b 第 4 步）。
 * 用 FakeJcCorePort 注入，不加载 native 库；只验 JSON 编解码、
 * Go 错误到 CoreException 的映射与 Core 接口语义。
 */
object JcCoreTest {

    private var checks = 0

    private fun check(cond: Boolean, label: String) {
        checks++
        if (!cond) throw AssertionError("JcCoreTest 失败：" + label)
    }

    private class FakePort : JcCorePort {
        var stateValue = "idle"
        var socksValue = ""
        var startJson: String? = null
        var startError: Exception? = null
        var stopCalls = 0
        var selectError: Exception? = null
        var modeValue: String? = null
        var delayJson = "{\"ms\":123,\"method\":\"connect\",\"reason\":\"\",\"retried\":false}"
        var endpointJson = "{\"server\":\"127.0.0.1\",\"port\":443,\"proto\":\"vless\"}"
        var trafficJson = "{\"upTotal\":100,\"downTotal\":200,\"upSpeed\":10,\"downSpeed\":20,\"atMs\":1700000000000}"
        var connectionsJson = "[]"
        var logsJson = "[]"
        var verifyError: Exception? = null
        var paddingMode: String? = null

        override fun name(): String = "jc-core"
        override fun version(): String = "v0.2.0-dev"
        override fun socksAddr(): String = socksValue
        override fun start(configJson: String) {
            startJson = configJson
            startError?.let { throw it }
            stateValue = "running"
            socksValue = "127.0.0.1:12345"
        }

        override fun stop() {
            stopCalls++
            stateValue = "idle"
            socksValue = ""
        }

        override fun state(): String = stateValue
        override fun applyConfig(configJson: String) {
            startJson = configJson
            startError?.let { throw it }
        }

        override fun validate(configJson: String) {
            startError?.let { throw it }
        }

        override fun selectNode(name: String) {
            selectError?.let { throw it }
        }

        override fun setMode(mode: String) {
            modeValue = mode
        }

        override fun testDelay(nodeName: String, testUrl: String, timeoutMs: Long): String = delayJson
        override fun nodeEndpoint(nodeName: String): String = endpointJson
        override fun traffic(): String = trafficJson
        override fun connections(): String = connectionsJson
        override fun logs(n: Long, level: String): String = logsJson
        override fun verify() {
            verifyError?.let { throw it }
        }

        override fun setUplinkPadding(mode: String, max: Long) {
            paddingMode = mode
        }
    }

    private fun testNode() = CoreNode(
        type = "vless", name = "占位节点", server = "127.0.0.1", port = 443,
        uuid = "00000000-0000-0000-0000-000000000000", tls = true,
        serverName = "example.com", fingerprint = "chrome",
        flow = "xtls-r-vision", network = "tcp",
        realityPublicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
        realityShortId = "00"
    )

    private fun testConfig() = CoreConfig(
        nodes = listOf(testNode()), selectedNode = "占位节点",
        mode = CoreMode.RULE, homeDir = "/tmp/jc"
    )

    @JvmStatic
    fun main(args: Array<String>) {
        // ---- 基本信息与能力自述 ----
        val fake = FakePort()
        val jc = JcCore(fake)
        check(jc.name() == "jc-core", "name 应为 jc-core")
        check(jc.version() == "v0.2.0-dev", "version 应透传")
        val caps = jc.capabilities()
        check(caps.outboundOnly, "应是纯出站引擎")
        check(caps.protocols == listOf("vless"), "协议应只有 vless")
        check(caps.seamlessSwitch && caps.delayViaCore && caps.traffic, "应支持切换/测速/流量")
        check(caps.connections && caps.logs, "应支持连接快照与日志")
        check(!caps.hotSetMode, "不应支持热改模式")
        check(jc.state() == CoreState.IDLE, "初始状态应为 IDLE")
        check(jc.socksAddr() == "", "启动前 socksAddr 应为空")

        // ---- configJson 编码：字段名与 Go tag 对齐，敏感字段原样进 JSON ----
        val json = JcCore.configJson(testConfig())
        val parsed = Json.obj(Json.parse(json))
        check(parsed != null, "configJson 应是合法 JSON 对象")
        check(Json.str(parsed, "selectedNode", "") == "占位节点", "selectedNode 应进 JSON")
        check(Json.str(parsed, "mode", "") == "rule", "mode 应进 JSON")
        val nodes = Json.arr(parsed?.get("nodes"))
        check(nodes?.size == 1, "nodes 应有 1 条")
        val node = Json.obj(nodes?.get(0))
        check(Json.str(node, "type", "") == "vless", "节点 type 应进 JSON")
        check(Json.str(node, "server", "") == "127.0.0.1", "节点 server 应进 JSON")
        check(Json.num(node, "port", 0) == 443L, "节点 port 应进 JSON")
        check(Json.str(node, "realityPublicKey", "").length == 43, "公钥应进 JSON")
        check(Json.str(node, "realityShortId", "") == "00", "short-id 应进 JSON")
        check(Json.str(node, "flow", "") == "xtls-r-vision", "flow 应进 JSON")
        // 转义：名字含引号与反斜杠时不破 JSON。
        val tricky = JcCore.configJson(
            CoreConfig(
                nodes = listOf(
                    CoreNode(
                        type = "vless", name = "节\"点\\A", server = "127.0.0.1", port = 443,
                        uuid = "00000000-0000-0000-0000-000000000000", tls = true,
                        serverName = "example.com", fingerprint = "chrome",
                        flow = "xtls-r-vision", network = "tcp",
                        realityPublicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                        realityShortId = "00"
                    )
                ),
                selectedNode = "节\"点\\A", mode = CoreMode.RULE
            )
        )
        val trickyParsed = Json.obj(Json.parse(tricky))
        check(Json.str(trickyParsed, "selectedNode", "") == "节\"点\\A", "引号与反斜杠应正确转义")

        // ---- Hy2 带宽字段：fromMap 解析（up/down 字符串 → 字节/秒）、
        // configJson 序列化（字段名与 Go tag 对齐）、准入（负数不适用）----
        val hy2Map = mapOf<String, Any?>(
            "type" to "hysteria2", "name" to "hy2", "server" to "127.0.0.1", "port" to 443,
            "password" to "auth", "sni" to "www.microsoft.com",
            "obfs" to "salamander", "obfs-password" to "psk-1234",
            "ports" to "20000-50000", "hop-interval" to "60s",
            "up" to "100 Mbps", "down" to "200 Mbps"
        )
        val hy2 = CoreNode.fromMap(hy2Map)
        check(hy2 != null, "Hy2 fromMap 不应为空")
        check(hy2!!.upBandwidthBps == 12500000L, "up \"100 Mbps\" 应解析为 12500000 Bps，得到 ${hy2.upBandwidthBps}")
        check(hy2.downBandwidthBps == 25000000L, "down \"200 Mbps\" 应解析为 25000000 Bps，得到 ${hy2.downBandwidthBps}")
        check(hy2.hopPorts == "20000-50000" && hy2.hopIntervalSeconds == 60, "跳跃字段不应被带宽解析弄坏")
        check(isJcCoreEligible(hy2), "带合法带宽的 Hy2 节点应适用")
        val hy2Json = JcCore.configJson(CoreConfig(nodes = listOf(hy2), selectedNode = "hy2", mode = CoreMode.RULE, homeDir = "/tmp/jc"))
        val hy2Parsed = Json.obj(Json.parse(hy2Json))
        val hy2NodeJson = Json.obj(Json.arr(hy2Parsed?.get("nodes"))?.get(0))
        check(Json.num(hy2NodeJson, "upBandwidthBps", 0) == 12500000L, "upBandwidthBps 应进 JSON")
        check(Json.num(hy2NodeJson, "downBandwidthBps", 0) == 25000000L, "downBandwidthBps 应进 JSON")
        // 数字直取、字节单位、解析失败回 0。
        check(CoreNode.fromMap(hy2Map + ("up" to "10 MB/s"))?.upBandwidthBps == 10000000L, "up \"10 MB/s\" 应为 10000000 Bps")
        check(CoreNode.fromMap(hy2Map + ("up" to 12345))?.upBandwidthBps == 12345L, "up 数字应直取为字节/秒")
        check(CoreNode.fromMap(hy2Map + ("up" to "abc"))?.upBandwidthBps == 0L, "up 解析失败应回 0")
        check(CoreNode.fromMap(hy2Map - "up")?.upBandwidthBps == 0L, "缺 up 应为 0（不限）")
        // 负带宽不适用（Go 侧 ValidateNode 也拒）。
        val hy2Neg = CoreNode.fromMap(hy2Map + ("up" to "-5 Mbps"))
        check(hy2Neg != null && hy2Neg.upBandwidthBps < 0, "负带宽应原样解析出来")
        check(!isJcCoreEligible(hy2Neg!!), "负上行带宽的 Hy2 节点应不适用")

        // ---- TrustTunnel client_random key：fromMap 解析（kebab 与 snake 两键）、
        // configJson 序列化（字段名与 Go tag 对齐）、准入（显式 h3 + key 不适用）----
        val ttMap = mapOf<String, Any?>(
            "type" to "trusttunnel", "name" to "tt", "server" to "127.0.0.1", "port" to 443,
            "username" to "u", "password" to "p", "sni" to "tt.example.test",
            "alpn" to listOf("h2"), "client-random-auth-key" to "00112233445566778899aabbccddeeff"
        )
        val tt = CoreNode.fromMap(ttMap)
        check(tt != null, "TT fromMap 不应为空")
        check(tt!!.clientRandomAuthKey == "00112233445566778899aabbccddeeff", "client-random-auth-key 应解析出来，得到 ${tt.clientRandomAuthKey}")
        check(isJcCoreEligible(tt), "h2 + key 的 TT 节点应适用")
        check(explainJcCoreIneligible(tt).isEmpty(), "h2 + key 的 TT 节点不应有不适用原因")
        val ttJson = JcCore.configJson(CoreConfig(nodes = listOf(tt), selectedNode = "tt", mode = CoreMode.RULE, homeDir = "/tmp/jc"))
        val ttParsed = Json.obj(Json.parse(ttJson))
        val ttNodeJson = Json.obj(Json.arr(ttParsed?.get("nodes"))?.get(0))
        check(Json.str(ttNodeJson, "clientRandomAuthKey", "") == "00112233445566778899aabbccddeeff", "clientRandomAuthKey 应进 JSON")
        // snake_case 键也认；显式 h3 + key 不适用，auto + key 适用，不带 key 的 h3 适用。
        check(CoreNode.fromMap(ttMap + ("client-random-auth-key" to null) + ("client_random_auth_key" to "aabbcc"))?.clientRandomAuthKey == "aabbcc", "snake_case 键应被认出来")
        val ttH3 = CoreNode.fromMap(ttMap + ("alpn" to listOf("h3")))
        check(ttH3 != null && !isJcCoreEligible(ttH3), "显式 h3 + key 的 TT 节点应不适用")
        check(explainJcCoreIneligible(ttH3!!).contains("HTTP/2"), "显式 h3 + key 应报 HTTP/2 原因，得到 ${explainJcCoreIneligible(ttH3)}")
        val ttAuto = CoreNode.fromMap(ttMap + ("alpn" to listOf("h2", "h3")))
        check(ttAuto != null && isJcCoreEligible(ttAuto), "auto + key 的 TT 节点应适用")
        val ttH3NoKey = CoreNode.fromMap(ttMap - "client-random-auth-key" + ("alpn" to listOf("h3")))
        check(ttH3NoKey != null && isJcCoreEligible(ttH3NoKey), "显式 h3 不带 key 的 TT 节点应适用")

        // ---- start / stop / state ----
        jc.start(testConfig())
        check(fake.startJson == json, "start 应把同一份 JSON 传给绑定层")
        check(jc.state() == CoreState.RUNNING, "start 后状态应为 RUNNING")
        check(jc.socksAddr() == "127.0.0.1:12345", "start 后 socksAddr 应透传")
        jc.setMode(CoreMode.GLOBAL)
        check(fake.modeValue == "global", "setMode 应传 label")
        jc.setUplinkPadding("disabled", 0)
        check(fake.paddingMode == "disabled", "填充开关应透传")
        jc.stop()
        check(fake.stopCalls == 1, "stop 应调一次")
        check(jc.state() == CoreState.IDLE, "stop 后状态应为 IDLE")
        check(jc.socksAddr() == "", "stop 后 socksAddr 应为空")
        fake.stateValue = "bogus"
        check(jc.state() == CoreState.IDLE, "未知状态串应映射为 IDLE")

        // ---- 错误映射：Go 哨兵错误 → CoreException code ----
        check(
            JcCore.errorCode(Exception("coreapi: node is not eligible for this core")) ==
                CoreException.NODE_NOT_ELIGIBLE,
            "not eligible 应映射"
        )
        check(
            JcCore.errorCode(Exception("coreapi: core is already running")) ==
                CoreException.ALREADY_RUNNING,
            "already running 应映射"
        )
        check(
            JcCore.errorCode(Exception("coreapi: core is not running")) ==
                CoreException.NOT_RUNNING,
            "not running 应映射"
        )
        check(
            JcCore.errorCode(Exception("coreapi: invalid config: bad json")) ==
                CoreException.INVALID_CONFIG,
            "invalid config 应映射"
        )
        check(JcCore.errorCode(Exception("something else")) == null, "未知错误不应乱映射")
        fake.startError = Exception("coreapi: node \"x\" is not eligible for this core")
        try {
            jc.start(testConfig())
            check(false, "不适用节点启动应抛")
        } catch (e: CoreException) {
            check(e.code == CoreException.NODE_NOT_ELIGIBLE, "启动不适用节点应报 NODE_NOT_ELIGIBLE")
        }
        fake.startError = null
        fake.verifyError = Exception("hash mismatch")
        try {
            jc.verify()
            check(false, "验真失败应抛")
        } catch (e: CoreException) {
            check(e.code == CoreException.VERIFY_FAILED, "验真失败应报 VERIFY_FAILED")
        }
        fake.verifyError = null
        jc.verify()

        // ---- selectNode：成功 true，失败 false（不抛）----
        check(jc.selectNode("占位节点"), "selectNode 成功应返回 true")
        fake.selectError = Exception("coreapi: node \"x\" not found")
        check(!jc.selectNode("不存在"), "selectNode 失败应返回 false")
        fake.selectError = null

        // ---- testDelay：成功与三种失败 JSON ----
        var r = jc.testDelay("占位节点", "https://www.microsoft.com/", 8000)
        check(r.ms == 123 && r.reason.isEmpty(), "测速成功应解析 ms")
        check(r.method == CoreDelayMethod.CONNECT, "测速方法应为 connect")
        fake.delayJson = "{\"ms\":-1,\"method\":\"connect\",\"reason\":\"节点拉测速地址超时\",\"error\":\"dial timeout\"}"
        r = jc.testDelay("占位节点", "https://www.microsoft.com/", 8000)
        check(r.ms == -1 && r.reason == "节点拉测速地址超时", "测速失败应保留 Go 侧 reason")
        fake.delayJson = "{\"ms\":-1,\"method\":\"connect\",\"reason\":\"核心没启动\",\"error\":\"coreapi: core is not running\"}"
        r = jc.testDelay("占位节点", "https://www.microsoft.com/", 8000)
        check(r.ms == -1 && r.reason == "核心没启动", "核心没启动应报对应原因")
        fake.delayJson = "{\"ms\":-1,\"method\":\"connect\",\"reason\":\"\",\"error\":\"coreapi: node is not eligible for this core\"}"
        r = jc.testDelay("占位节点", "https://www.microsoft.com/", 8000)
        check(r.reason == "节点不适用", "reason 为空时应按错误串补原因")
        fake.delayJson = "{\"ms\":123,\"method\":\"connect\",\"reason\":\"\",\"retried\":false}"

        // ---- nodeEndpoint：成功 Triple，带 error 返回 null ----
        val ep = jc.nodeEndpoint("占位节点")
        check(ep == Triple("127.0.0.1", 443, "vless"), "端点应解析")
        fake.endpointJson = "{\"error\":\"coreapi: node \\\"x\\\" not found\"}"
        check(jc.nodeEndpoint("不存在") == null, "端点带 error 应返回 null")
        fake.endpointJson = "{\"server\":\"127.0.0.1\",\"port\":443,\"proto\":\"vless\"}"

        // ---- traffic：快照解析；带 error 抛 NOT_RUNNING ----
        val snap = jc.traffic()
        check(snap.upTotal == 100L && snap.downTotal == 200L, "流量累计应解析")
        check(snap.upSpeed == 10L && snap.downSpeed == 20L, "流量速率应解析")
        check(snap.atMs == 1700000000000L, "流量时间戳应解析")
        fake.trafficJson = "{\"error\":\"coreapi: core is not running\"}"
        try {
            jc.traffic()
            check(false, "核心没启动时 traffic 应抛")
        } catch (e: CoreException) {
            check(e.code == CoreException.NOT_RUNNING, "traffic 没启动应报 NOT_RUNNING")
        }
        fake.trafficJson = "{\"upTotal\":100,\"downTotal\":200,\"upSpeed\":10,\"downSpeed\":20,\"atMs\":1700000000000}"

        // ---- connections：数组解析，node 取 chains 最后一跳 ----
        fake.connectionsJson = "[" +
            "{\"id\":\"jc-1\",\"host\":\"example.com\",\"rule\":\"\",\"chains\":[\"PROXY\",\"占位节点\"]," +
            "\"upload\":11,\"download\":22,\"upSpeed\":1,\"downSpeed\":2,\"startedAtMs\":1700000001000}]"
        val conns = jc.connections()
        check(conns.size == 1, "connections 应返回 1 条")
        check(conns[0].node == "占位节点", "出口节点应是 chains 最后一跳")
        check(conns[0].upload == 11L && conns[0].download == 22L, "上下行应解析")
        check(conns[0].startedAtMs == 1700000001000L, "开始时间应解析")
        fake.connectionsJson = "{\"error\":\"coreapi: core is not running\"}"
        try {
            jc.connections()
            check(false, "核心没启动时 connections 应抛")
        } catch (e: CoreException) {
            check(e.code == CoreException.NOT_RUNNING, "connections 没启动应报 NOT_RUNNING")
        }
        fake.connectionsJson = "[]"

        // ---- logs：数组解析 ----
        fake.logsJson = "[" +
            "{\"atMs\":1700000002000,\"level\":\"info\",\"message\":\"target switched\"}," +
            "{\"atMs\":1700000003000,\"level\":\"warning\",\"message\":\"slow\"}]"
        val logs = jc.logs(10, "")
        check(logs.size == 2, "logs 应返回 2 条")
        check(logs[0].level == "info" && logs[0].message == "target switched", "日志内容应解析")
        check(logs[1].atMs == 1700000003000L, "日志时间应解析")

        println("JcCoreTest OK ($checks checks)")
    }
}
