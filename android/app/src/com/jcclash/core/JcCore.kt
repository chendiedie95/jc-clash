package com.jcclash.core

import com.jcclash.Json

/**
 * 自研核适配器（2b 第 4 步）：gomobile AAR（`mobile.Core`）的 Kotlin 包装，
 * 实现 `Core` 接口的独立引擎形态（SOCKS5 入口 + 单个适用节点出站 +
 * 流量累计）。
 *
 * 接线方式（DESIGN.md §5.3 方案 A 的 gomobile 变体）：
 * - Go 侧 `jc-core/mobile` 只暴露不带 `context.Context` 的薄 API，
 *   配置与结果都以 JSON 字符串往返（见 `mobile.go` 注释）；
 * - 本类只做 JSON 编解码与 Go 错误到 `CoreException` 的映射，
 *   不改任何语义；超时用毫秒数传（启动 30 秒、测速默认 8 秒）。
 *
 * 组合适配器（mihomo 前端 + jc-core 出站）是第 5 步的工作：
 * 本类现在是独立引擎，不启动 mihomo 前端、不改 `core_choice`、
 * 不接任何调用点（MiniVpnService / MainActivity 仍走 MihomoCore）。
 * `socksAddr()` 供第 5 步生成 mihomo 配置里的 socks5 条目用。
 *
 * 纯 Kotlin + 可注入的 `JcCorePort`，JVM 单测用假实现，不加载 native 库。
 * 真机上 `RealJcCorePort` 首次实例化时会加载 AAR 里的 libgojni.so。
 */

/**
 * gomobile 绑定端口（`mobile.Core` 的方法表，JSON 字符串往返）。
 * Go 侧返回 error 时 gobind 在 Java 侧抛 Exception，
 * message 即 Go 错误串（`coreapi: ...` 前缀），由 `JcCore` 映射成
 * `CoreException` 的 code；结果 JSON 里自带的 `"error"` 字段
 * （TestDelay / Traffic / Connections / Logs / NodeEndpoint）
 * 由 `JcCore` 直接解析，不经异常。
 */
interface JcCorePort {
    fun name(): String
    fun version(): String
    fun socksAddr(): String
    fun start(configJson: String)
    fun stop()
    fun state(): String
    fun applyConfig(configJson: String)
    fun validate(configJson: String)
    fun selectNode(name: String)
    fun setMode(mode: String)
    fun testDelay(nodeName: String, testUrl: String, timeoutMs: Long): String
    fun nodeEndpoint(nodeName: String): String
    fun traffic(): String
    fun connections(): String
    fun logs(n: Long, level: String): String
    fun verify()
    fun setUplinkPadding(mode: String, max: Long)
}

/** 真实端口：直调 gomobile 生成的 `mobile.Core`。 */
class RealJcCorePort : JcCorePort {
    private val core: mobile.Core = mobile.Mobile.new_()

    override fun name(): String = core.name()
    override fun version(): String = core.version()
    override fun socksAddr(): String = core.socksAddr()
    override fun start(configJson: String) = core.start(configJson)
    override fun stop() = core.stop()
    override fun state(): String = core.state()
    override fun applyConfig(configJson: String) = core.applyConfig(configJson)
    override fun validate(configJson: String) = core.validate(configJson)
    override fun selectNode(name: String) = core.selectNode(name)
    override fun setMode(mode: String) = core.setMode(mode)
    override fun testDelay(nodeName: String, testUrl: String, timeoutMs: Long): String =
        core.testDelay(nodeName, testUrl, timeoutMs)

    override fun nodeEndpoint(nodeName: String): String = core.nodeEndpoint(nodeName)
    override fun traffic(): String = core.traffic()
    override fun connections(): String = core.connections()
    override fun logs(n: Long, level: String): String = core.logs(n, level)
    override fun verify() = core.verify()
    override fun setUplinkPadding(mode: String, max: Long) = core.setUplinkPadding(mode, max)
}

class JcCore(
    private val port: JcCorePort = RealJcCorePort()
) : Core {

    override fun name(): String = port.name()

    override fun version(): String = port.version()

    override fun capabilities(): CoreCapabilities = CoreCapabilities(
        outboundOnly = true,
        protocols = listOf("vless"),
        seamlessSwitch = true,
        delayViaCore = true,
        traffic = true,
        connections = true,
        logs = true,
        hotSetMode = false
    )

    override fun start(cfg: CoreConfig) {
        try {
            port.start(configJson(cfg))
        } catch (e: Exception) {
            throw toCoreException(e, CoreException.INVALID_CONFIG)
        }
    }

    override fun stop() {
        try {
            port.stop()
        } catch (e: Exception) {
            throw toCoreException(e, CoreException.INVALID_CONFIG)
        }
    }

    override fun state(): CoreState = when (port.state().lowercase().trim()) {
        "starting" -> CoreState.STARTING
        "running" -> CoreState.RUNNING
        "stopping" -> CoreState.STOPPING
        else -> CoreState.IDLE
    }

    override fun applyConfig(cfg: CoreConfig) {
        try {
            port.applyConfig(configJson(cfg))
        } catch (e: Exception) {
            throw toCoreException(e, CoreException.INVALID_CONFIG)
        }
    }

    override fun validate(cfg: CoreConfig) {
        try {
            port.validate(configJson(cfg))
        } catch (e: Exception) {
            throw toCoreException(e, CoreException.INVALID_CONFIG)
        }
    }

    override fun selectNode(name: String): Boolean {
        return try {
            port.selectNode(name)
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun setMode(mode: CoreMode) {
        try {
            port.setMode(mode.label())
        } catch (e: Exception) {
            throw toCoreException(e, CoreException.INVALID_CONFIG)
        }
    }

    override fun testDelay(nodeName: String, testUrl: String, timeoutMs: Int): CoreDelayResult {
        val json = port.testDelay(nodeName, testUrl, timeoutMs.toLong())
        val obj = Json.obj(Json.parse(json)) ?: return CoreDelayResult(-1, CoreDelayMethod.CONNECT, "测速失败")
        val ms = Json.num(obj, "ms", -1).toInt()
        val reason = Json.str(obj, "reason", "")
        val retried = obj["retried"] == true
        val err = Json.str(obj, "error", "")
        if (err.isNotEmpty()) {
            // Go 侧失败时仍会带 reason；reason 为空时按错误串给一句可读原因。
            val fallback = when {
                err.contains("not running") -> "核心没启动"
                err.contains("not eligible") -> "节点不适用"
                err.contains("not found") -> "节点不存在"
                else -> "测速失败"
            }
            return CoreDelayResult(-1, CoreDelayMethod.CONNECT, reason.ifEmpty { fallback }, "", retried)
        }
        return CoreDelayResult(ms, CoreDelayMethod.CONNECT, reason, "", retried)
    }

    override fun nodeEndpoint(nodeName: String): Triple<String, Int, String>? {
        val obj = Json.obj(Json.parse(port.nodeEndpoint(nodeName))) ?: return null
        if (Json.str(obj, "error", "").isNotEmpty()) return null
        val server = Json.str(obj, "server", "")
        if (server.isEmpty()) return null
        return Triple(server, Json.num(obj, "port", 0).toInt(), Json.str(obj, "proto", "vless"))
    }

    override fun traffic(): CoreTrafficSnapshot {
        val obj = Json.obj(Json.parse(port.traffic()))
            ?: throw CoreException(CoreException.NOT_RUNNING, "核心没启动")
        val err = Json.str(obj, "error", "")
        if (err.isNotEmpty()) throw toCoreException(Exception(err), CoreException.NOT_RUNNING)
        return CoreTrafficSnapshot(
            upTotal = Json.num(obj, "upTotal", 0),
            downTotal = Json.num(obj, "downTotal", 0),
            upSpeed = Json.num(obj, "upSpeed", 0),
            downSpeed = Json.num(obj, "downSpeed", 0),
            atMs = Json.num(obj, "atMs", 0)
        )
    }

    override fun connections(): List<CoreConnection> {
        val parsed = Json.parse(port.connections())
        val obj = Json.obj(parsed)
        if (obj != null) {
            val err = Json.str(obj, "error", "")
            if (err.isNotEmpty()) throw toCoreException(Exception(err), CoreException.NOT_RUNNING)
            return emptyList()
        }
        val arr = Json.arr(parsed) ?: return emptyList()
        return arr.mapNotNull { item ->
            val m = Json.obj(item) ?: return@mapNotNull null
            val chains = Json.arr(m["chains"])?.mapNotNull { it?.toString() } ?: emptyList()
            CoreConnection(
                id = Json.str(m, "id", ""),
                host = Json.str(m, "host", ""),
                rule = Json.str(m, "rule", ""),
                chains = chains,
                node = chains.lastOrNull() ?: "",
                upload = Json.num(m, "upload", 0),
                download = Json.num(m, "download", 0),
                upSpeed = Json.num(m, "upSpeed", 0),
                downSpeed = Json.num(m, "downSpeed", 0),
                startedAtMs = Json.num(m, "startedAtMs", 0)
            )
        }
    }

    override fun logs(n: Int, level: String): List<CoreLogEvent> {
        val parsed = Json.parse(port.logs(n.toLong(), level))
        val obj = Json.obj(parsed)
        if (obj != null) {
            val err = Json.str(obj, "error", "")
            if (err.isNotEmpty()) throw toCoreException(Exception(err), CoreException.NOT_RUNNING)
            return emptyList()
        }
        val arr = Json.arr(parsed) ?: return emptyList()
        return arr.mapNotNull { item ->
            val m = Json.obj(item) ?: return@mapNotNull null
            CoreLogEvent(
                atMs = Json.num(m, "atMs", 0),
                level = Json.str(m, "level", ""),
                message = Json.str(m, "message", "")
            )
        }
    }

    override fun verify() {
        try {
            port.verify()
        } catch (e: Exception) {
            throw CoreException(CoreException.VERIFY_FAILED, e.message ?: "验真失败")
        }
    }

    /** SOCKS5 入口地址（例如 `127.0.0.1:12345`）；未启动返回 `""`。第 5 步用。 */
    fun socksAddr(): String = port.socksAddr()

    /**
     * 上行 Vision 填充实验开关（`all` / `first` / `disabled`）。
     * 下次 Start 生效；诊断用，不上设置界面。
     */
    fun setUplinkPadding(mode: String, max: Long) = port.setUplinkPadding(mode, max)

    companion object {
        /**
         * Go 错误串 → `CoreException` code（按 `coreapi: ...` 前缀映射，
         * 与 Go 侧哨兵错误一一对应；匹配不上时用调用方给的默认码）。
         */
        @JvmStatic
        fun errorCode(e: Exception): String? {
            val msg = e.message ?: return null
            return when {
                msg.contains("not supported") -> CoreException.NOT_SUPPORTED
                msg.contains("not running") -> CoreException.NOT_RUNNING
                msg.contains("already running") -> CoreException.ALREADY_RUNNING
                msg.contains("not eligible") -> CoreException.NODE_NOT_ELIGIBLE
                msg.contains("invalid config") -> CoreException.INVALID_CONFIG
                else -> null
            }
        }

        @JvmStatic
        fun toCoreException(e: Exception, defaultCode: String): CoreException {
            val code = errorCode(e) ?: defaultCode
            return CoreException(code, e.message ?: code)
        }

        /** `CoreConfig` → Go 侧 `coreapi.CoreConfig` 的 JSON（字段名与 Go tag 对齐）。 */
        @JvmStatic
        fun configJson(cfg: CoreConfig): String {
            val sb = StringBuilder()
            sb.append("{")
            sb.append("\"nodes\":[")
            cfg.nodes.forEachIndexed { i, n ->
                if (i > 0) sb.append(",")
                sb.append("{")
                sb.append("\"type\":").append(jsonStr(n.type)).append(",")
                sb.append("\"name\":").append(jsonStr(n.name)).append(",")
                sb.append("\"server\":").append(jsonStr(n.server)).append(",")
                sb.append("\"port\":").append(n.port).append(",")
                sb.append("\"uuid\":").append(jsonStr(n.uuid)).append(",")
                sb.append("\"password\":").append(jsonStr(n.password)).append(",")
                sb.append("\"tls\":").append(n.tls).append(",")
                sb.append("\"servername\":").append(jsonStr(n.serverName)).append(",")
                sb.append("\"fingerprint\":").append(jsonStr(n.fingerprint)).append(",")
                sb.append("\"alpn\":").append(jsonStrList(n.alpn)).append(",")
                sb.append("\"flow\":").append(jsonStr(n.flow)).append(",")
                sb.append("\"network\":").append(jsonStr(n.network)).append(",")
                sb.append("\"realityPublicKey\":").append(jsonStr(n.realityPublicKey)).append(",")
                sb.append("\"realityShortId\":").append(jsonStr(n.realityShortId)).append(",")
                sb.append("\"username\":").append(jsonStr(n.username)).append(",")
                sb.append("\"clientRandomAuthKey\":").append(jsonStr(n.clientRandomAuthKey)).append(",")
                sb.append("\"cipher\":").append(jsonStr(n.cipher)).append(",")
                sb.append("\"alterId\":").append(n.alterId).append(",")
                sb.append("\"congestionControl\":").append(jsonStr(n.congestionControl)).append(",")
                sb.append("\"udpRelayMode\":").append(jsonStr(n.udpRelayMode)).append(",")
                sb.append("\"zeroRtt\":").append(n.zeroRTT).append(",")
                sb.append("\"skipCertVerify\":").append(n.skipCertVerify).append(",")
                sb.append("\"obfsType\":").append(jsonStr(n.obfsType)).append(",")
                sb.append("\"obfsPassword\":").append(jsonStr(n.obfsPassword)).append(",")
                sb.append("\"hopPorts\":").append(jsonStr(n.hopPorts)).append(",")
                sb.append("\"hopIntervalSeconds\":").append(n.hopIntervalSeconds).append(",")
                sb.append("\"upBandwidthBps\":").append(n.upBandwidthBps).append(",")
                sb.append("\"downBandwidthBps\":").append(n.downBandwidthBps)
                sb.append("}")
            }
            sb.append("],")
            sb.append("\"selectedNode\":").append(jsonStr(cfg.selectedNode)).append(",")
            sb.append("\"mode\":").append(jsonStr(cfg.mode.label())).append(",")
            sb.append("\"homeDir\":").append(jsonStr(cfg.homeDir))
            sb.append("}")
            return sb.toString()
        }

        @JvmStatic
        fun jsonStr(s: String): String {
            val sb = StringBuilder("\"")
            for (ch in s) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code))
                        else sb.append(ch)
                    }
                }
            }
            sb.append("\"")
            return sb.toString()
        }

        @JvmStatic
        fun jsonStrList(items: List<String>): String {
            val sb = StringBuilder("[")
            items.forEachIndexed { i, s ->
                if (i > 0) sb.append(",")
                sb.append(jsonStr(s))
            }
            sb.append("]")
            return sb.toString()
        }
    }
}
