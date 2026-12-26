package com.jcclash

import com.jcclash.core.CoreConfig
import com.jcclash.core.CoreException
import com.jcclash.core.CoreMode
import com.jcclash.core.MihomoCore
import io.github.oviron.libmihomo.TunInterface
import java.io.File
import java.io.FileOutputStream
import java.net.ServerSocket
import java.nio.charset.StandardCharsets

/**
 * mihomo 适配器单测（2b 步骤②）。
 * 用 FakeClashPort 注入，不加载 native 库；回环 HTTP 用假服务器验证
 * controllerPort 生效（不用 9090）。
 */
object MihomoCoreTest {

    private var checks = 0

    private fun check(cond: Boolean, label: String) {
        checks++
        if (!cond) throw AssertionError("MihomoCoreTest 失败：" + label)
    }

    private class FakePort : MihomoCore.ClashPort {
        var loaded = false
        var abi = 4
        var assertThrows = false
        var quickResult: String? = ""
        var quickNeverCallsBack = false
        var trafficJson = "{\"up\":100,\"down\":200}"
        var totalJson = "{\"up\":1000,\"down\":2000}"
        var stopTunCalls = 0
        var lastActionJson: String? = null
        var loadDirs = ArrayList<String>()

        override fun load(dir: String) {
            loadDirs.add(dir)
            loaded = true
        }

        override fun bridgeAbi(): Int = abi

        override fun assertReady() {
            if (assertThrows || !loaded) throw IllegalStateException("not loaded")
        }

        override fun isLoaded(): Boolean = loaded

        override fun quickSetup(initJson: String, setupJson: String, onResult: (String?) -> Unit) {
            if (!quickNeverCallsBack) onResult(quickResult)
        }

        override fun startTun(
            fd: Int, tunBridge: TunInterface, device: String, stack: String,
            address: String, dns: String, mtu: Int
        ): String? = null

        override fun stopTun() {
            stopTunCalls++
        }

        override fun getTraffic(): String = trafficJson

        override fun getTotalTraffic(): String = totalJson

        override fun invokeAction(actionJson: String, onResult: (String?) -> Unit) {
            lastActionJson = actionJson
            onResult(null)
        }

        override fun setEventListener(onEvent: ((String?) -> Unit)?) {
            capturedListener = onEvent
        }

        /** G-7 测试用：最近一次被接上的事件监听（logs() 调用后非空）。 */
        var capturedListener: ((String?) -> Unit)? = null

        override fun suspended(suspended: Boolean) {}

        override fun forceGC() {}

        override fun updateDNS(servers: String) {}
    }

    private fun tempDir(prefix: String): File {
        val f = File.createTempFile(prefix, "")
        f.delete()
        f.mkdirs()
        return f
    }

    private fun writeSo(dir: File): File {
        val so = File(dir, "libclash.so")
        FileOutputStream(so).use { it.write("fake-so-bytes".toByteArray(StandardCharsets.UTF_8)) }
        return so
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val savedPort = MihomoCore.port
        val savedControllerPort = MihomoCore.controllerPort
        try {
            runAll()
        } finally {
            MihomoCore.port = savedPort
            MihomoCore.controllerPort = savedControllerPort
        }
        println("MihomoCoreTest OK（$checks 项）")
    }

    private fun runAll() {
        // ---- traffic()：累计取 Total，速率取 Now 的 1 秒窗口 ----
        val fake = FakePort()
        fake.loaded = true
        MihomoCore.port = fake
        val snap = MihomoCore.traffic()
        check(snap.upTotal == 1000L, "traffic upTotal 应取 Total 的 1000")
        check(snap.downTotal == 2000L, "traffic downTotal 应取 Total 的 2000")
        check(snap.upSpeed == 100L, "traffic upSpeed 应取 Now 的 100")
        check(snap.downSpeed == 200L, "traffic downSpeed 应取 Now 的 200")

        // ---- traffic()：没加载抛 NOT_RUNNING ----
        fake.loaded = false
        try {
            MihomoCore.traffic()
            check(false, "没加载时 traffic() 应抛异常")
        } catch (e: CoreException) {
            check(e.code == CoreException.NOT_RUNNING, "没加载应是 NOT_RUNNING")
        }

        // ---- load()：ABI 不匹配抛“核心版本不匹配” ----
        fake.loaded = false
        fake.abi = 3
        fake.assertThrows = false
        try {
            MihomoCore.load("/tmp/fake-dir")
            check(false, "ABI 不匹配时 load() 应抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("核心版本不匹配") == true, "ABI 不匹配文案应含“核心版本不匹配”")
        }
        fake.abi = 4

        // ---- load()：assertReady 抛错时 load() 也抛 ----
        fake.loaded = false
        fake.assertThrows = true
        try {
            MihomoCore.load("/tmp/fake-dir")
            check(false, "assertReady 抛错时 load() 应抛异常")
        } catch (e: Exception) {
            check(e is IllegalStateException, "assertReady 的异常应原样透出")
        }
        fake.assertThrows = false

        // ---- quickSetup：成功 / 配置失败 / 超时 ----
        MihomoCore.quickSetup("{}", "{}")
        fake.quickResult = "bad config"
        try {
            MihomoCore.quickSetup("{}", "{}")
            check(false, "quickSetup 回调非空应抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("核心配置失败") == true, "配置失败文案应含“核心配置失败”")
        }
        fake.quickResult = ""
        fake.quickNeverCallsBack = true
        try {
            MihomoCore.quickSetup("{}", "{}", 50)
            check(false, "quickSetup 超时应抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("核心初始化超时") == true, "超时文案应含“核心初始化超时”")
        }
        fake.quickNeverCallsBack = false

        // ---- resolveLoadDir：内置版（.so 哈希对上就用 native 目录） ----
        val home = tempDir("jc-test-home-")
        val nativeDir = tempDir("jc-test-native-")
        val so = writeSo(nativeDir)
        val sha = CoreVerify.sha256Hex(so)
        check(sha != null, "测试用的 .so 应能算出 sha256")
        val dir = MihomoCore.resolveLoadDir(home, nativeDir) { sha }
        check(dir == nativeDir.absolutePath, "内置版哈希对上应用 native 目录")
        try {
            MihomoCore.resolveLoadDir(home, nativeDir) { "0000000000000000000000000000000000000000000000000000000000000000" }
            check(false, "内置版哈希对不上应抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("核心文件校验失败") == true, "校验失败文案应含“核心文件校验失败”")
        }
        try {
            MihomoCore.resolveLoadDir(home, nativeDir) { throw RuntimeException("no file") }
            check(false, "校验文件缺失应抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("核心校验文件缺失") == true, "缺失文案应含“核心校验文件缺失”")
        }

        // ---- start()：缺 config.yaml / 没选节点 ----
        val homeNoCfg = tempDir("jc-test-nocfg-")
        MihomoCore.bindEnvironment(nativeDir) { sha }
        try {
            MihomoCore.start(CoreConfig(selectedNode = "测试节点-A", homeDir = homeNoCfg.absolutePath))
            check(false, "缺 config.yaml 时 start() 应抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("配置文件不存在") == true, "缺配置文案应含“配置文件不存在”")
        }
        File(homeNoCfg, "config.yaml").writeText("proxies: []\n", Charsets.UTF_8)
        try {
            MihomoCore.start(CoreConfig(selectedNode = "", homeDir = homeNoCfg.absolutePath))
            check(false, "没选节点时 start() 应抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("请先选一个节点") == true, "没选节点文案应含“请先选一个节点”")
        }

        // ---- start() 成功路径（假 port，不加载 native 库） ----
        fake.loaded = false
        fake.quickResult = ""
        fake.loadDirs.clear()
        val homeOk = tempDir("jc-test-ok-")
        File(homeOk, "config.yaml").writeText("proxies: []\n", Charsets.UTF_8)
        MihomoCore.start(
            CoreConfig(
                selectedNode = "测试节点-A",
                mode = CoreMode.RULE,
                homeDir = homeOk.absolutePath,
                sdkInt = 36
            )
        )
        check(fake.loaded, "start() 应调 port.load")
        check(fake.loadDirs.size == 1, "start() 应只 load 一次")
        check(MihomoCore.traffic().upTotal == 1000L, "start() 后 traffic() 应能取累计")

        // ---- selectNode：控制器不通返回 false，不抛 ----
        MihomoCore.controllerPort = 59998
        check(!MihomoCore.selectNode("测试节点-A"), "控制器不通时 selectNode 应返回 false")
        check(!MihomoCore.selectNode(""), "空节点名 selectNode 应返回 false")

        // ---- logs()：G-7 已接线（不再报 NOT_SUPPORTED）----
        // 已加载时返回列表（此刻无事件，应为空）；未加载时报 VERIFY_FAILED。
        val noEvents = MihomoCore.logs(10, "info")
        check(noEvents.isEmpty(), "已加载且无事件时 logs() 应返回空列表")
        fake.loaded = false
        try {
            MihomoCore.logs(10, "info")
            check(false, "没加载时 logs() 应抛异常")
        } catch (e: CoreException) {
            check(e.code == CoreException.VERIFY_FAILED, "没加载时 logs() 应是 VERIFY_FAILED")
        }
        fake.loaded = true

        // ---- verify()：assertReady 抛错时包成 VERIFY_FAILED ----
        fake.assertThrows = true
        try {
            MihomoCore.verify()
            check(false, "verify() 在未加载时应抛异常")
        } catch (e: CoreException) {
            check(e.code == CoreException.VERIFY_FAILED, "verify() 应是 VERIFY_FAILED")
        }
        fake.assertThrows = false

        // ---- connections()：假 HTTP 服务器 + 非 9090 端口 ----
        val body = "{\"connections\":[{" +
            "\"id\":\"c1\"," +
            "\"metadata\":{\"host\":\"example.com\",\"destinationIP\":\"93.184.216.34\",\"destinationPort\":\"443\"}," +
            "\"rule\":\"PROXY\"," +
            "\"chains\":[\"DIRECT\",\"测试节点-A\"]," +
            "\"upload\":111,\"download\":222," +
            "\"start\":\"2026-12-22T03:00:00Z\"" +
            "}]}"
        val server = ServerSocket(0)
        val port = server.localPort
        check(port != 9090, "假服务器端口不应是 9090（实际 $port）")
        val t = Thread {
            try {
                while (!server.isClosed) {
                    val s = server.accept()
                    val out = s.getOutputStream()
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                        "Content-Length: " + body.toByteArray(StandardCharsets.UTF_8).size + "\r\n" +
                        "Connection: close\r\n\r\n" + body
                    out.write(resp.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    s.close()
                }
            } catch (ignored: Exception) {
            }
        }
        t.isDaemon = true
        t.start()
        try {
            MihomoCore.controllerPort = port
            fake.loaded = true
            val conns = MihomoCore.connections()
            check(conns.size == 1, "connections() 应返回 1 条连接")
            check(conns[0].node == "测试节点-A", "出口节点应是 chains 最后一跳")
            check(conns[0].upload == 111L, "upload 应为 111")
            check(conns[0].download == 222L, "download 应为 222")
            check(conns[0].chains.size == 2, "全 chains 应保留 2 跳")
            check(conns[0].host == "example.com", "host 应为 example.com")
        } finally {
            server.close()
        }

        // ---- resetTraffic()：只调 invokeAction，不抛 ----
        fake.lastActionJson = null
        MihomoCore.resetTraffic()
        check(
            fake.lastActionJson?.contains("resetTraffic") == true,
            "resetTraffic 应经 invokeAction 发 resetTraffic"
        )

        // ---- G-7 logs()：事件格式按上游 v0.3.23 源码核实 ----
        // 未加载时报 VERIFY_FAILED
        fake.loaded = false
        try {
            MihomoCore.logs(10, "info")
            check(false, "没加载时 logs() 应抛异常")
        } catch (e: CoreException) {
            check(e.code == CoreException.VERIFY_FAILED, "没加载时 logs() 应是 VERIFY_FAILED")
        }
        fake.loaded = true
        // 首次调用：接监听 + 发 startLog（先停掉前面已起的流，保证这次是首次）
        MihomoCore.stop()
        fake.lastActionJson = null
        fake.capturedListener = null
        val empty = MihomoCore.logs(10, "info")
        check(empty.isEmpty(), "首次 logs() 在无事件时应返回空列表")
        check(
            fake.lastActionJson?.contains("startLog") == true,
            "logs() 应经 invokeAction 发 startLog"
        )
        check(fake.capturedListener != null, "logs() 应接上 setEventListener")
        val listener = fake.capturedListener!!
        // 喂一条 warning 事件 + 一条 info 事件 + 一条非日志消息 + 一条坏 JSON
        listener("""{"type":"log","data":{"LogLevel":"warning","Payload":"G7-test-warning"}}""")
        listener("""{"type":"log","data":{"LogLevel":"info","Payload":"G7-test-info"}}""")
        listener("""{"type":"traffic","data":{}}""")
        listener("""{not json""")
        val warns = MihomoCore.logs(10, "warning")
        check(
            warns.any { it.message == "G7-test-warning" && it.level == "warning" },
            "logs(warning) 应返回 warning 事件"
        )
        check(
            warns.none { it.message == "G7-test-info" },
            "logs(warning) 应过滤掉 info 事件"
        )
        val infos = MihomoCore.logs(10, "info")
        check(
            infos.any { it.message == "G7-test-info" && it.level == "info" },
            "logs(info) 应返回 info 事件"
        )
        check(infos.size >= 2, "logs(info) 应至少有 warning + info 两条")
        // n 截断：取最后 1 条
        val last1 = MihomoCore.logs(1, "info")
        check(last1.size == 1, "logs(1) 应只返回最后 1 条")
        check(last1[0].message == "G7-test-info", "logs(1) 的最后一条应是 info 事件")
        // 带 URL 的 Payload 应被脱敏（只留域名）
        listener("""{"type":"log","data":{"LogLevel":"error","Payload":"see https://example.com/secret?x=1 end"}}""")
        val errs = MihomoCore.logs(10, "error")
        check(
            errs.any { it.message.contains("https://example.com/…") && !it.message.contains("secret") },
            "日志 Payload 里的 URL 路径应被脱敏"
        )
        // stop()：发 stopLog + 清监听
        fake.lastActionJson = null
        MihomoCore.stop()
        check(
            fake.lastActionJson?.contains("stopLog") == true,
            "stop() 应经 invokeAction 发 stopLog"
        )
        check(fake.capturedListener == null, "stop() 应清掉事件监听")
    }
}
