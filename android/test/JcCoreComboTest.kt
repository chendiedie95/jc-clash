package com.jcclash

import com.jcclash.core.Core
import com.jcclash.core.CoreCapabilities
import com.jcclash.core.CoreConfig
import com.jcclash.core.CoreConnection
import com.jcclash.core.CoreDelayMethod
import com.jcclash.core.CoreDelayResult
import com.jcclash.core.CoreException
import com.jcclash.core.CoreFactory
import com.jcclash.core.CoreLogEvent
import com.jcclash.core.CoreMode
import com.jcclash.core.CoreNode
import com.jcclash.core.CoreState
import com.jcclash.core.CoreTrafficSnapshot
import com.jcclash.core.JcCore
import com.jcclash.core.JcCoreCombo
import com.jcclash.core.JcCorePort
import com.jcclash.core.MihomoCore
import java.io.File
import org.yaml.snakeyaml.Yaml

/**
 * 自研核组合适配器单测（2b 第 5 步）。
 * 假引擎端口 + 假前端，不加载 native 库；只验 socks5 替换、
 * 工厂选择、组合生命周期与 Core 接口收敛。
 */
object JcCoreComboTest {

    private var checks = 0

    private fun check(cond: Boolean, label: String) {
        checks++
        if (!cond) throw AssertionError("JcCoreComboTest 失败：" + label)
    }

    /** 假引擎端口：start 起监听（socksAddr 有值），stop 清掉。 */
    private class FakePort : JcCorePort {
        var stateValue = "idle"
        var socksValue = ""
        var startJson: String? = null
        var startError: Exception? = null
        var stopCalls = 0
        var selectCalls = mutableListOf<String>()
        var selectError: Exception? = null
        var modeValue: String? = null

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
            selectCalls.add(name)
        }

        override fun setMode(mode: String) {
            modeValue = mode
        }

        override fun testDelay(nodeName: String, testUrl: String, timeoutMs: Long): String =
            "{\"ms\":-1,\"method\":\"connect\",\"reason\":\"\",\"error\":\"coreapi: core is not running\"}"

        override fun nodeEndpoint(nodeName: String): String =
            "{\"server\":\"127.0.0.1\",\"port\":443,\"proto\":\"vless\"}"

        override fun traffic(): String =
            "{\"upTotal\":0,\"downTotal\":0,\"upSpeed\":0,\"downSpeed\":0,\"atMs\":0}"

        override fun connections(): String = "[]"
        override fun logs(n: Long, level: String): String =
            "[{\"atMs\":1700000002000,\"level\":\"info\",\"message\":\"engine log\"}]"

        override fun verify() {}
        override fun setUplinkPadding(mode: String, max: Long) {}
    }

    /** 假前端：只记录调用，不碰 native 库与网络。 */
    private class FakeFrontend : Core {
        var startCalled = false
        var startError: Exception? = null
        var stopCalls = 0
        var selectCalls = mutableListOf<String>()
        var stateValue = CoreState.IDLE
        var logsError: Exception? = Exception("unsupported")

        override fun name(): String = "mihomo"
        override fun version(): String = "v1.19.35"
        override fun capabilities(): CoreCapabilities = CoreCapabilities(
            outboundOnly = false, protocols = listOf("vless", "vmess"),
            seamlessSwitch = true, delayViaCore = true, traffic = true,
            connections = true, logs = false, hotSetMode = false
        )

        override fun start(cfg: CoreConfig) {
            startError?.let { throw it }
            startCalled = true
            stateValue = CoreState.RUNNING
        }

        override fun stop() {
            stopCalls++
            stateValue = CoreState.IDLE
        }

        override fun state(): CoreState = stateValue
        override fun applyConfig(cfg: CoreConfig) {}
        override fun validate(cfg: CoreConfig) {}
        override fun selectNode(name: String): Boolean {
            selectCalls.add(name)
            return true
        }

        override fun setMode(mode: CoreMode) {}
        override fun testDelay(nodeName: String, testUrl: String, timeoutMs: Int): CoreDelayResult =
            CoreDelayResult(77, CoreDelayMethod.CONNECT, "")

        override fun nodeEndpoint(nodeName: String): Triple<String, Int, String>? =
            Triple("127.0.0.1", 443, "vless")

        override fun traffic(): CoreTrafficSnapshot =
            CoreTrafficSnapshot(10, 20, 1, 2, 1700000000000L)

        override fun connections(): List<CoreConnection> = emptyList()
        override fun logs(n: Int, level: String): List<CoreLogEvent> {
            logsError?.let { throw CoreException(CoreException.NOT_SUPPORTED, "no logs") }
            return emptyList()
        }

        override fun verify() {}
    }

    private fun nodeA() = CoreNode(
        type = "vless", name = "节点A", server = "127.0.0.1", port = 443,
        uuid = "00000000-0000-0000-0000-000000000000", tls = true,
        serverName = "example.com", fingerprint = "chrome",
        flow = "xtls-r-vision", network = "tcp",
        realityPublicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
        realityShortId = "00"
    )

    private fun nodeB() = nodeA().let {
        CoreNode(
            type = "vless", name = "节点B", server = "127.0.0.1", port = 443,
            uuid = "00000000-0000-0000-0000-000000000000", tls = true,
            serverName = "example.com", fingerprint = "chrome",
            flow = "xtls-r-vision", network = "tcp",
            realityPublicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            realityShortId = "00"
        )
    }

    private fun nodeVmess() = CoreNode(
        type = "vmess", name = "节点C", server = "127.0.0.1", port = 443,
        uuid = "00000000-0000-0000-0000-000000000000", tls = false
    )

    // 自研核不会的协议：socks5 不进准入表，选中它应回落默认核心
    private fun nodeSocks() = CoreNode(
        type = "socks5", name = "节点D", server = "127.0.0.1", port = 1080
    )

    private fun testConfig(homeDir: String) = CoreConfig(
        nodes = listOf(nodeA(), nodeB()), selectedNode = "节点A",
        mode = CoreMode.RULE, homeDir = homeDir
    )

    private fun nativeYaml(): String {
        return "mixed-port: 7890\n" +
            "mode: rule\n" +
            "external-controller: 127.0.0.1:9090\n" +
            "proxies:\n" +
            "  - {type: vless, name: 节点A, server: 127.0.0.1, port: 443, " +
            "uuid: 00000000-0000-0000-0000-000000000000, tls: true}\n" +
            "  - {type: vmess, name: 节点C, server: 127.0.0.1, port: 443}\n" +
            "proxy-groups:\n" +
            "  - {name: PROXY, type: select, proxies: [节点A, 节点C]}\n" +
            "rules:\n" +
            "  - MATCH,PROXY\n"
    }

    @Suppress("UNCHECKED_CAST")
    private fun proxiesOf(yamlText: String): List<Map<String, Any?>> {
        val loaded = Yaml().load<Any>(yamlText) as? Map<String, Any?> ?: return emptyList()
        return (loaded["proxies"] as? List<*>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // ---- ConfigGen socks5 替换（map 层） ----
        val maps = listOf(
            mapOf<String, Any?>(
                "type" to "vless", "name" to "节点A", "server" to "127.0.0.1",
                "port" to 443, "uuid" to "00000000-0000-0000-0000-000000000000", "tls" to true
            ),
            mapOf<String, Any?>("type" to "vmess", "name" to "节点C", "server" to "127.0.0.1", "port" to 443)
        )
        val replaced = ConfigGen.replaceSelectedWithSocks5(maps, "节点A", 12345)
        check(replaced.size == 2, "替换后节点数不变")
        val socks = replaced[0]
        check(socks["type"] == "socks5", "选中节点应换成 socks5")
        check(socks["server"] == "127.0.0.1" && socks["port"] == 12345, "应指向回环入口端口")
        check(!socks.containsKey("uuid") && !socks.containsKey("reality-opts"), "socks5 条目里不应有敏感字段")
        check(replaced[1]["type"] == "vmess", "其他节点不动")
        check(maps[0]["type"] == "vless", "输入不应被改动")
        check(ConfigGen.replaceSelectedWithSocks5(maps, "不存在", 12345)[0]["type"] == "vless", "没命中时不换")
        check(ConfigGen.replaceSelectedWithSocks5(maps, "节点A", 0)[0]["type"] == "vless", "端口非法时不换")

        // ---- ConfigGen socks5 替换（YAML 文本层） ----
        val yamlReplaced = ConfigGen.replaceSelectedWithSocks5Yaml(nativeYaml(), "节点A", 12345)
        val proxies = proxiesOf(yamlReplaced)
        check(proxies.size == 2, "YAML 替换后节点数不变")
        check(proxies[0]["type"] == "socks5" && proxies[0]["port"] == 12345, "YAML 里选中节点应换成 socks5")
        check(!proxies[0].containsKey("uuid"), "YAML 替换后选中条目不应有 uuid")
        check(proxies[1]["type"] == "vmess", "YAML 里其他节点不动")
        check(yamlReplaced.contains("mixed-port: 7890") && yamlReplaced.contains("MATCH,PROXY"), "其他顶层键不动")
        check(JcCoreCombo.parseSocksPort("127.0.0.1:12345") == 12345, "入口地址应解析出端口")
        check(JcCoreCombo.parseSocksPort("") == 0, "空地址端口为 0")
        check(JcCoreCombo.parseSocksPort("127.0.0.1:99999") == 0, "越界端口为 0")
        try {
            ConfigGen.replaceSelectedWithSocks5Yaml("proxies: [\n", "节点A", 12345)
            check(false, "坏 YAML 应抛异常")
        } catch (e: Exception) {
            check(true, "坏 YAML 抛异常")
        }

        // ---- 工厂选择 ----
        val nodes = listOf(nodeA(), nodeB(), nodeVmess(), nodeSocks())
        val fakePortForFactory = FakePort()
        CoreFactory.engineSupplier = { JcCore(fakePortForFactory) }
        try {
            val combo = CoreFactory.create("jc-core", "节点A", nodes)
            check(combo is JcCoreCombo, "自研核 + 适用节点应返回组合适配器")
            // 2.5d 起 VMess 也适用自研核，节点C 不再回落；回落的例子改用 socks5 节点D
            check(CoreFactory.create("jc-core", "节点C", nodes) is JcCoreCombo, "vmess 适用节点应返回组合适配器")
            check(CoreFactory.create("jc-core", "节点D", nodes) === MihomoCore, "不适用节点应回落默认核心")
            check(CoreFactory.create("jc-core", "自动选择", nodes) === MihomoCore, "自动选择应回落默认核心")
            check(CoreFactory.create("jc-core", "不存在", nodes) === MihomoCore, "节点不在表里应回落默认核心")
            check(CoreFactory.create("mihomo", "节点A", nodes) === MihomoCore, "默认核心选择应返回默认核心")
            check(CoreFactory.create(null, "节点A", nodes) === MihomoCore, "没写选择默认走默认核心 mihomo（2027-01-01 起 null/空/未知值解析为 mihomo）")
        } finally {
            CoreFactory.resetForTest()
        }

        // ---- 工厂回落：自研核 native 加载失败时不抛、回落 mihomo ----
        // 真机首测闪退（2026-12-31，荣耀 V20）：`mobile.Mobile.new_()`
        // 触发 gomobile 静态初始化，`System.loadLibrary("gojni")` 失败抛
        // UnsatisfiedLinkError（Error 不是 Exception），doStart 接不住，
        // 进程直接死、App 日志里什么都不剩。这里验工厂接住 Throwable 回落。
        CoreFactory.engineSupplier = { throw UnsatisfiedLinkError("dlopen failed: library \"libgojni.so\" not found") }
        try {
            val fallen = CoreFactory.create("jc-core", "节点A", nodes)
            check(fallen === MihomoCore, "native 加载失败时工厂应回落默认核心、不抛")
            check(CoreFactory.fallbackReason != null, "回落原因应记下来给界面显示")
            check(CoreFactory.fallbackReason!!.contains("native"), "回落原因应说明是 native 库加载失败")
            check(CoreFactory.comboFailed, "构造失败后应记下不再重试")
            val fallen2 = CoreFactory.create("jc-core", "节点A", nodes)
            check(fallen2 === MihomoCore, "失败过一次后再次创建应直接回落、不再试 native 加载")
            check(CoreFactory.shortReason(UnsatisfiedLinkError("x")).contains("native"), "shortReason 应识别 UnsatisfiedLinkError")
            check(CoreFactory.shortReason(ExceptionInInitializerError()).contains("初始化"), "shortReason 应识别 ExceptionInInitializerError")
        } finally {
            CoreFactory.resetForTest()
        }
        check(CoreFactory.fallbackReason == null && !CoreFactory.comboFailed, "resetForTest 应清掉回落状态")

        // ---- 组合生命周期（假引擎 + 假前端） ----
        val homeDir = File.createTempFile("jccombo", "").let {
            it.delete()
            it.mkdir()
            it
        }
        val cfgFile = File(homeDir, "config.yaml")
        cfgFile.writeText(nativeYaml(), Charsets.UTF_8)
        val port = FakePort()
        val engine = JcCore(port)
        val front = FakeFrontend()
        val combo = JcCoreCombo(engine, front)
        check(combo.name() == "jc-core", "组合名应为 jc-core")
        check(combo.capabilities().outboundOnly, "组合应是纯出站引擎")
        check(combo.capabilities().connections, "组合连接快照应来自前端")
        combo.start(testConfig(homeDir.absolutePath))
        check(port.stateValue == "running", "引擎应已启动")
        check(engine.socksAddr() == "127.0.0.1:12345", "引擎入口地址应透传")
        check(front.startCalled, "前端应已启动")
        check(combo.state() == CoreState.RUNNING, "两段都在跑时组合状态应为 RUNNING")
        val written = proxiesOf(cfgFile.readText(Charsets.UTF_8))
        check(written[0]["type"] == "socks5" && written[0]["port"] == 12345, "磁盘配置选中节点应换成 socks5")
        check(!written[0].containsKey("uuid"), "磁盘配置选中条目不应有 uuid")
        check(written[1]["type"] == "vmess", "磁盘配置其他节点不动")

        // SelectNode：只切引擎目标，不调前端。
        check(combo.selectNode("节点B"), "组合切适用节点应成功")
        check(port.selectCalls == listOf("节点B"), "引擎应收到切节点")
        check(front.selectCalls.isEmpty(), "组合切节点不该调前端 SelectNode")
        check(!combo.selectNode(ConfigGen.AUTO_GROUP_NAME), "自动选择应返回 false（调用方重启）")
        check(front.selectCalls.isEmpty(), "自动选择也不该调前端")

        // 测速 / 流量 / 日志：测速与流量走前端，日志合并引擎的。
        val delay = combo.testDelay("节点B", "https://www.microsoft.com/", 8000)
        check(delay.ms == 77, "测速应走前端控制器")
        val snap = combo.traffic()
        check(snap.upTotal == 10L && snap.downTotal == 20L, "流量应走前端累计值")
        val logs = combo.logs(10, "")
        check(logs.size == 1 && logs[0].message == "engine log", "日志应合并引擎的（前端不支持时只剩引擎）")

        // Stop：先停前端、再停引擎。
        combo.stop()
        check(front.stopCalls == 1, "前端应停一次")
        check(port.stopCalls == 1, "引擎应停一次")
        check(combo.state() == CoreState.IDLE, "停了以后组合状态应为 IDLE")

        // ---- 引擎启动失败：前端不启动 ----
        val badPort = FakePort()
        badPort.startError = Exception("coreapi: node \"节点A\" is not eligible for this core")
        val badFront = FakeFrontend()
        val badCombo = JcCoreCombo(JcCore(badPort), badFront)
        cfgFile.writeText(nativeYaml(), Charsets.UTF_8)
        try {
            badCombo.start(testConfig(homeDir.absolutePath))
            check(false, "引擎拒绝时 start 应抛")
        } catch (e: CoreException) {
            check(e.code == CoreException.NODE_NOT_ELIGIBLE, "不适用节点应报 NODE_NOT_ELIGIBLE")
        }
        check(!badFront.startCalled, "引擎拒绝后前端不该启动")
        check(cfgFile.readText(Charsets.UTF_8).contains("uuid: 00000000"), "失败后磁盘配置应保持原生")

        // ---- 前端启动失败：引擎要收尾停掉 ----
        val port2 = FakePort()
        val failFront = FakeFrontend()
        failFront.startError = Exception("核心配置失败：boom")
        val failCombo = JcCoreCombo(JcCore(port2), failFront)
        cfgFile.writeText(nativeYaml(), Charsets.UTF_8)
        try {
            failCombo.start(testConfig(homeDir.absolutePath))
            check(false, "前端失败时 start 应抛")
        } catch (e: Exception) {
            check(e.message?.contains("boom") == true, "前端失败原因应透传")
        }
        check(port2.stopCalls == 1, "前端失败后引擎应收尾停掉")

        homeDir.deleteRecursively()
        println("JcCoreComboTest OK ($checks checks)")
    }
}
