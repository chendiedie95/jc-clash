package com.jcclash

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket

/**
 * JVM 单测：测速多方法（v2.3.1 起，v2.3.3 加 TCP 优先与 ICMP 三档）。
 * 覆盖：测速地址预设/自定义/回落、方式解析、TCP 适用协议、
 * 服务器地址提取、失败原因文案、结果显示、自动回落逻辑（HTTP 优先
 * 旧版与 TCP 优先新版）、ICMP（ping 输出解析、假 ping 脚本、
 * 不可用时明确报错）、TCP 真握手（本地回环）、控制器探测、
 * 直连测速地址验证。
 *
 * 测的是 DelayTester 的纯逻辑与本地回环 socket。真机上的核心
 * /delay（控制器在手机上）、真实节点握手、真实测速地址、真 ping，
 * 沙箱里没有 Android 运行时与真实节点，测不了，需真机验证。
 */
object DelayMethodsTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testResolveTestUrl()
        testParseMode()
        testTcpApplies()
        testServerPortFor()
        testReasonText()
        testDisplayText()
        testCombineAuto()
        testMergeAutoMeasure()
        testMergeAutoTcpFirst()
        testIcmpAndConnect()
        testDelayDetailed408()
        testLivenessControllerUnreachable()
        testTcpRealSocket()
        testControllerProbe()
        testDirectCheck()
        println("TOTAL PASSED: $passed")
    }

    /** 测速地址：预设三档、自定义、乱填回落默认。 */
    private fun testResolveTestUrl() {
        check(
            DelayTester.resolveTestUrl(null, null) ==
                "https://www.gstatic.com/generate_204",
            "地址：默认 gstatic"
        )
        check(
            DelayTester.resolveTestUrl("gstatic", null) ==
                "https://www.gstatic.com/generate_204",
            "地址：gstatic 预设"
        )
        check(
            DelayTester.resolveTestUrl("cloudflare", null) ==
                "https://cp.cloudflare.com/generate_204",
            "地址：Cloudflare 预设"
        )
        check(
            DelayTester.resolveTestUrl("apple", null) ==
                "https://captive.apple.com/hotspot-detect.html",
            "地址：Apple 预设"
        )
        check(
            DelayTester.resolveTestUrl("custom", "https://example.com/ping") ==
                "https://example.com/ping",
            "地址：自定义用填的地址"
        )
        check(
            DelayTester.resolveTestUrl("custom", "  https://example.com/ping  ") ==
                "https://example.com/ping",
            "地址：自定义去前后空格"
        )
        check(
            DelayTester.resolveTestUrl("custom", "example.com/ping") ==
                "https://www.gstatic.com/generate_204",
            "地址：自定义没写 http(s) 就回落默认"
        )
        check(
            DelayTester.resolveTestUrl("custom", "") ==
                "https://www.gstatic.com/generate_204",
            "地址：自定义空着回落默认"
        )
        check(
            DelayTester.resolveTestUrl("unknown-preset", null) ==
                "https://www.gstatic.com/generate_204",
            "地址：不认识的预设回落默认"
        )
        check(
            DelayTester.presetLabel("cloudflare") == "Cloudflare",
            "地址：Cloudflare 显示名"
        )
        check(DelayTester.presetLabel(null) == "gstatic", "地址：默认显示名 gstatic")
    }

    /** 方式解析：http/tcp/auto，认不出的按自动。 */
    private fun testParseMode() {
        check(
            DelayTester.parseMode("http") == DelayTester.Mode.HTTP,
            "方式：http 解析成 HTTP"
        )
        check(
            DelayTester.parseMode("TCP") == DelayTester.Mode.TCP,
            "方式：大写 TCP 也认"
        )
        check(
            DelayTester.parseMode("auto") == DelayTester.Mode.AUTO,
            "方式：auto 解析成自动"
        )
        check(
            DelayTester.parseMode(null) == DelayTester.Mode.AUTO,
            "方式：没存过按自动"
        )
        check(
            DelayTester.parseMode("xxx") == DelayTester.Mode.AUTO,
            "方式：乱填按自动"
        )
        check(
            DelayTester.parseMode("icmp") == DelayTester.Mode.ICMP,
            "方式：icmp 解析成 ICMP"
        )
        check(
            DelayTester.parseMode("ICMP") == DelayTester.Mode.ICMP,
            "方式：大写 ICMP 也认"
        )
        check(DelayTester.modeLabel(DelayTester.Mode.AUTO) == "自动", "方式：自动显示名")
        check(
            DelayTester.modeLabel(DelayTester.Mode.HTTP) == "CONNECT",
            "方式：HTTP 在界面上叫 CONNECT"
        )
        check(DelayTester.modeLabel(DelayTester.Mode.TCP) == "TCP", "方式：TCP 显示名")
        check(DelayTester.modeLabel(DelayTester.Mode.ICMP) == "ICMP", "方式：ICMP 显示名")
    }

    /** TCP 适用：Hy2、TUIC 走 UDP 不适用，其他协议都适用。 */
    private fun testTcpApplies() {
        for (p in arrayOf("vless", "vmess", "trojan", "ss", "socks5", "http", "trusttunnel", "anytls", "", null)) {
            check(DelayTester.tcpApplies(p), "TCP 适用：$p 能用 TCP 测")
        }
        check(!DelayTester.tcpApplies("hysteria2"), "TCP 适用：Hy2 不适用 TCP")
        check(!DelayTester.tcpApplies("tuic"), "TCP 适用：TUIC 不适用 TCP")
        check(!DelayTester.tcpApplies("HYSTERIA2"), "TCP 适用：大写 Hy2 也不适用")
    }

    /** 服务器地址提取：正常取、缺字段、端口越界都返回 null。 */
    private fun testServerPortFor() {
        val ok = DelayTester.serverPortFor(
            mapOf("name" to "n", "server" to "1.2.3.4", "port" to 443)
        )
        check(ok != null && ok!!.first == "1.2.3.4" && ok.second == 443, "取地址：正常取到 IP 和端口")
        val strPort = DelayTester.serverPortFor(
            mapOf("server" to "example.com", "port" to "8443")
        )
        check(
            strPort != null && strPort!!.first == "example.com" && strPort.second == 8443,
            "取地址：字符串端口也认"
        )
        check(DelayTester.serverPortFor(null) == null, "取地址：null 返回 null")
        check(
            DelayTester.serverPortFor(mapOf("port" to 443)) == null,
            "取地址：缺 server 返回 null"
        )
        check(
            DelayTester.serverPortFor(mapOf("server" to "1.2.3.4")) == null,
            "取地址：缺 port 返回 null"
        )
        check(
            DelayTester.serverPortFor(mapOf("server" to "1.2.3.4", "port" to 0)) == null,
            "取地址：端口 0 返回 null"
        )
        check(
            DelayTester.serverPortFor(mapOf("server" to "1.2.3.4", "port" to 70000)) == null,
            "取地址：端口越界返回 null"
        )
        check(
            DelayTester.serverPortFor(mapOf("server" to "  ", "port" to 443)) == null,
            "取地址：server 全空白返回 null"
        )
    }

    /** 失败原因文案：每个原因都有短句，且互不相同。 */
    private fun testReasonText() {
        val texts = HashSet<String>()
        for (r in DelayTester.FailReason.values()) {
            if (r == DelayTester.FailReason.NONE) continue
            val t = DelayTester.reasonText(r)
            check(t.isNotEmpty(), "原因文案：$r 有文案")
            check(texts.add(t), "原因文案：$r 的文案不重复")
        }
        check(
            DelayTester.reasonText(DelayTester.FailReason.CONTROLLER_UNREACHABLE) ==
                "控制器连不上",
            "原因文案：控制器连不上"
        )
        check(
            DelayTester.reasonText(DelayTester.FailReason.NODE_TIMEOUT) ==
                "节点拉测速地址超时",
            "原因文案：节点拉测速地址超时"
        )
        check(
            DelayTester.reasonText(DelayTester.FailReason.TEST_URL_UNREACHABLE) ==
                "测速地址不通",
            "原因文案：测速地址不通"
        )
    }

    /** 结果显示：成功带方法，失败带原因。 */
    private fun testDisplayText() {
        val httpOk = DelayTester.DelayResult(123, DelayTester.Method.HTTP, DelayTester.FailReason.NONE)
        check(httpOk.displayText() == "123ms · CONNECT", "显示：CONNECT 成功带方法")
        val tcpOk = DelayTester.DelayResult(45, DelayTester.Method.TCP, DelayTester.FailReason.NONE)
        check(tcpOk.displayText() == "45ms · TCP", "显示：TCP 成功带方法")
        val icmpOk = DelayTester.DelayResult(12, DelayTester.Method.ICMP, DelayTester.FailReason.NONE)
        check(icmpOk.displayText() == "12ms · ICMP", "显示：ICMP 成功带方法")
        val fail = DelayTester.DelayResult(
            -1, DelayTester.Method.HTTP, DelayTester.FailReason.CONTROLLER_UNREACHABLE
        )
        check(fail.displayText() == "不通 · 控制器连不上", "显示：失败写清控制器连不上")
        val failExtra = DelayTester.DelayResult(
            -1, DelayTester.Method.HTTP, DelayTester.FailReason.NODE_TIMEOUT,
            "；TCP 也连不上"
        )
        check(
            failExtra.displayText() == "不通 · 节点拉测速地址超时；TCP 也连不上",
            "显示：两种都失败补一句 TCP 也连不上"
        )
        val icmpFail = DelayTester.DelayResult(
            -1, DelayTester.Method.ICMP, DelayTester.FailReason.ICMP_UNAVAILABLE,
            "（手机没 root 发不了 ping）"
        )
        check(
            icmpFail.displayText() == "不通 · ICMP 不可用（手机没 root 发不了 ping）",
            "显示：ICMP 不可用写清原因"
        )
        check(httpOk.ok() && !fail.ok(), "显示：ok() 按毫秒数判断")
    }

    /** 自动回落：HTTP 通用 HTTP、HTTP 不通用 TCP、都失败写清两边。 */
    private fun testCombineAuto() {
        val httpOk = DelayTester.DelayResult(100, DelayTester.Method.HTTP, DelayTester.FailReason.NONE)
        val tcpOk = DelayTester.DelayResult(80, DelayTester.Method.TCP, DelayTester.FailReason.NONE)
        val httpFail = DelayTester.DelayResult(
            -1, DelayTester.Method.HTTP, DelayTester.FailReason.NODE_TIMEOUT
        )
        val tcpFail = DelayTester.DelayResult(
            -1, DelayTester.Method.TCP, DelayTester.FailReason.TCP_UNREACHABLE
        )
        check(
            DelayTester.combineAuto(httpOk, tcpOk) === httpOk,
            "回落：HTTP 通了就用 HTTP，不补 TCP"
        )
        val fellBack = DelayTester.combineAuto(httpFail, tcpOk)
        check(fellBack === tcpOk, "回落：HTTP 不通、TCP 通了就用 TCP")
        val bothFail = DelayTester.combineAuto(httpFail, tcpFail)
        check(!bothFail.ok(), "回落：两种都失败算不通")
        check(
            bothFail.reason == DelayTester.FailReason.NODE_TIMEOUT,
            "回落：都失败原因写 HTTP 那边的"
        )
        check(
            bothFail.displayText().contains("TCP 也连不上"),
            "回落：都失败补一句 TCP 也连不上"
        )
        val noTcp = DelayTester.combineAuto(httpFail, null)
        check(noTcp === httpFail, "回落：协议不适用 TCP 时直接用 HTTP 的结果")
        check(!noTcp.displayText().contains("TCP"), "回落：没补 TCP 就不提 TCP")
    }

    /** 自动模式合并（带抖动/丢包）：TCP 通了丢包清零，HTTP 通了保留原值。 */
    private fun testMergeAutoMeasure() {
        val httpOk = DelayTester.DelayResult(100, DelayTester.Method.HTTP, DelayTester.FailReason.NONE)
        val tcpOk = DelayTester.DelayResult(80, DelayTester.Method.TCP, DelayTester.FailReason.NONE)
        val httpFail = DelayTester.DelayResult(
            -1, DelayTester.Method.HTTP, DelayTester.FailReason.NODE_TIMEOUT
        )
        val tcpFail = DelayTester.DelayResult(
            -1, DelayTester.Method.TCP, DelayTester.FailReason.TCP_UNREACHABLE
        )
        // HTTP 通了（两次采样一次失败）：保留 HTTP 的抖动与丢包
        val liveHttpOk = DelayTester.LivenessDetail(100, 40, 1, httpOk)
        val m1 = DelayTester.mergeAutoMeasure(liveHttpOk, null)
        check(m1.first === httpOk, "合并：HTTP 通了用 HTTP 的结果")
        check(m1.second == 40 && m1.third == 1, "合并：HTTP 通了保留抖动与丢包")
        // HTTP 不通、TCP 通了：用 TCP，抖动/丢包清零（v2.3.1 的 bug 是这里还留着 2）
        val liveHttpFail = DelayTester.LivenessDetail(-1, 0, 2, httpFail)
        val m2 = DelayTester.mergeAutoMeasure(liveHttpFail, tcpOk)
        check(m2.first === tcpOk, "合并：HTTP 不通、TCP 通了用 TCP")
        check(m2.second == 0 && m2.third == 0, "合并：TCP 通了抖动与丢包清零")
        // 两种都失败：保留 HTTP 的抖动与丢包
        val m3 = DelayTester.mergeAutoMeasure(liveHttpFail, tcpFail)
        check(!m3.first.ok(), "合并：两种都失败算不通")
        check(m3.second == 0 && m3.third == 2, "合并：都失败保留 HTTP 的抖动与丢包")
        check(
            m3.first.displayText().contains("TCP 也连不上"),
            "合并：都失败补一句 TCP 也连不上"
        )
        // 协议不适用 TCP（tcp 为 null）：直接用 HTTP 的结果
        val m4 = DelayTester.mergeAutoMeasure(liveHttpFail, null)
        check(m4.first === httpFail, "合并：没补 TCP 时用 HTTP 的结果")
        check(m4.third == 2, "合并：没补 TCP 时保留 HTTP 的丢包数")
    }

    /**
     * 自动模式合并（TCP 优先，v2.3.3）：TCP 通了直接用 TCP、不走 HTTP；
     * TCP 不通才走 HTTP；Hy2、TUIC 跳过 TCP；TCP 通了丢包清零。
     */
    private fun testMergeAutoTcpFirst() {
        val httpOk = DelayTester.DelayResult(100, DelayTester.Method.HTTP, DelayTester.FailReason.NONE)
        val tcpOk = DelayTester.DelayResult(80, DelayTester.Method.TCP, DelayTester.FailReason.NONE)
        val httpFail = DelayTester.DelayResult(
            -1, DelayTester.Method.HTTP, DelayTester.FailReason.NODE_TIMEOUT
        )
        val tcpFail = DelayTester.DelayResult(
            -1, DelayTester.Method.TCP, DelayTester.FailReason.TCP_UNREACHABLE
        )
        val liveHttpOk = DelayTester.LivenessDetail(100, 40, 1, httpOk)
        val liveHttpFail = DelayTester.LivenessDetail(-1, 0, 2, httpFail)
        // TCP 通了直接用 TCP：哪怕 HTTP 也会通，也不走 HTTP（快、不依赖核心）
        val t1 = DelayTester.mergeAutoTcpFirst(tcpOk, liveHttpOk)
        check(t1.first === tcpOk, "TCP 优先：TCP 通了直接用 TCP")
        check(t1.first.displayText() == "80ms · TCP", "TCP 优先：结果标 TCP")
        check(t1.second == 0 && t1.third == 0, "TCP 优先：TCP 通了抖动与丢包清零")
        // TCP 通了、HTTP 还没测（live 为 null）：同样直接用 TCP
        val t1b = DelayTester.mergeAutoTcpFirst(tcpOk, null)
        check(t1b.first === tcpOk, "TCP 优先：TCP 通了不用等 HTTP")
        check(t1b.second == 0 && t1b.third == 0, "TCP 优先：TCP 通了丢包清零")
        // TCP 不通才走 HTTP：HTTP 通了用 HTTP，保留它的抖动与丢包
        val t2 = DelayTester.mergeAutoTcpFirst(tcpFail, liveHttpOk)
        check(t2.first === httpOk, "TCP 优先：TCP 不通、HTTP 通了用 HTTP")
        check(t2.second == 40 && t2.third == 1, "TCP 优先：走 HTTP 时保留抖动与丢包")
        // 两种都失败：算不通，原因写 HTTP 那边，补一句 TCP 也连不上
        val t3 = DelayTester.mergeAutoTcpFirst(tcpFail, liveHttpFail)
        check(!t3.first.ok(), "TCP 优先：两种都失败算不通")
        check(
            t3.first.reason == DelayTester.FailReason.NODE_TIMEOUT,
            "TCP 优先：都失败原因写 HTTP 那边的"
        )
        check(
            t3.first.displayText().contains("TCP 也连不上"),
            "TCP 优先：都失败补一句 TCP 也连不上"
        )
        check(t3.second == 0 && t3.third == 2, "TCP 优先：都失败保留 HTTP 的抖动与丢包")
        // Hy2、TUIC 跳过 TCP（tcp 为 null）：直接用 HTTP 的结果，不提 TCP
        val t4 = DelayTester.mergeAutoTcpFirst(null, liveHttpOk)
        check(t4.first === httpOk, "TCP 优先：Hy2/TUIC 没 TCP 时用 HTTP 的结果")
        check(t4.second == 40 && t4.third == 1, "TCP 优先：Hy2/TUIC 保留 HTTP 的抖动与丢包")
        val t5 = DelayTester.mergeAutoTcpFirst(null, liveHttpFail)
        check(t5.first === httpFail, "TCP 优先：Hy2/TUIC 都失败用 HTTP 的结果")
        check(!t5.first.displayText().contains("TCP"), "TCP 优先：没跑 TCP 就不提 TCP")
    }

    /**
     * ICMP 与 CONNECT（v2.3.3）：ping 输出解析（Linux / BSD 两种格式）、
     * 假 ping 脚本真跑一遍（通了取平均往返）、ping 失败与没 ping 命令
     * 时明确报 ICMP 不可用、绝不编数字；ICMP 不进自动（自动的合并
     * 函数里没有 ICMP 的位置，TCP 优先 → CONNECT 补，见上面）。
     */
    private fun testIcmpAndConnect() {
        check(
            DelayTester.reasonText(DelayTester.FailReason.ICMP_UNAVAILABLE) == "ICMP 不可用",
            "ICMP：失败原因文案是 ICMP 不可用"
        )
        // ping 输出解析：Linux 与 BSD 两种格式都认
        val linuxOut = "64 bytes from 203.0.113.10: icmp_seq=1 ttl=50 time=11.1 ms\n" +
            "rtt min/avg/max/mdev = 11.100/12.300/13.500/0.980 ms\n"
        check(DelayTester.parsePingAvg(linuxOut) == 12, "ICMP：Linux 格式取平均往返")
        val bsdOut = "round-trip min/avg/max/stddev = 10.000/20.500/30.000/5.000 ms\n"
        check(DelayTester.parsePingAvg(bsdOut) == 21, "ICMP：BSD 格式取平均往返（四舍五入）")
        check(DelayTester.parsePingAvg("64 bytes from x: time=1 ms\n") == -1, "ICMP：没有 rtt 行取不到")
        check(DelayTester.parsePingAvg("") == -1, "ICMP：空输出取不到")
        check(DelayTester.parsePingAvg(null) == -1, "ICMP：null 取不到")
        // 假 ping 真跑：通了取平均往返，方法标 ICMP
        val fakePing = java.io.File("test/fake-ping.sh")
        check(fakePing.exists(), "ICMP：假 ping 脚本在 test/fake-ping.sh")
        fakePing.setExecutable(true)
        val ok = DelayTester.testIcmpDelay("203.0.113.10", 10000, fakePing.absolutePath)
        check(ok.ok(), "ICMP：假 ping 通了算成功")
        check(ok.ms == 12, "ICMP：假 ping 平均往返 12ms")
        check(ok.method == DelayTester.Method.ICMP, "ICMP：方法标 ICMP")
        check(ok.displayText() == "12ms · ICMP", "ICMP：显示带 ICMP")
        // 假 ping 失败版（没权限）：明确报 ICMP 不可用，不编数字
        val fakeFail = java.io.File("test/fake-ping-fail.sh")
        check(fakeFail.exists(), "ICMP：假 ping 失败脚本在 test/fake-ping-fail.sh")
        fakeFail.setExecutable(true)
        val denied = DelayTester.testIcmpDelay("203.0.113.10", 10000, fakeFail.absolutePath)
        check(!denied.ok(), "ICMP：ping 没权限算不通")
        check(
            denied.reason == DelayTester.FailReason.ICMP_UNAVAILABLE,
            "ICMP：没权限原因是 ICMP 不可用"
        )
        check(
            denied.displayText().contains("ICMP 不可用"),
            "ICMP：没权限显示 ICMP 不可用"
        )
        // 没 ping 命令：同样明确报不可用
        val missing = DelayTester.testIcmpDelay(
            "203.0.113.10", 5000, "/nonexistent/ping"
        )
        check(!missing.ok(), "ICMP：没 ping 命令算不通")
        check(
            missing.reason == DelayTester.FailReason.ICMP_UNAVAILABLE,
            "ICMP：没 ping 命令原因是 ICMP 不可用"
        )
        // 空地址：直接失败，不调 ping
        val empty = DelayTester.testIcmpDelay("   ", 5000, fakePing.absolutePath)
        check(!empty.ok(), "ICMP：空地址算不通")
        check(
            empty.reason == DelayTester.FailReason.ICMP_UNAVAILABLE,
            "ICMP：空地址原因是 ICMP 不可用"
        )
    }

    /**
     * 408 分支：本地假控制器回 408，直连测速地址通就是节点超时；
     * 直连也不通仍按节点超时算，只补一句（v2.3.2 的修法：以前
     * 误报成“测速地址不通”，国内直连 gstatic 本来就常被屏蔽）。
     * 9090 被占（沙箱里有核心在跑）就跳过，不报错。
     */
    private fun testDelayDetailed408() {
        val fake: ServerSocket
        try {
            fake = ServerSocket(9090)
        } catch (e: Exception) {
            println("SKIP: 408 分支（9090 被占）")
            return
        }
        try {
            // 假控制器：探活连接（只连不发数据）直接关；GET 一律回 408。
            val serveThread = Thread {
                try {
                    while (!fake.isClosed) {
                        val s = fake.accept()
                        try {
                            val br = BufferedReader(InputStreamReader(s.getInputStream()))
                            val first = br.readLine()
                            if (first != null && first.startsWith("GET")) {
                                val w = OutputStreamWriter(s.getOutputStream(), "UTF-8")
                                w.write(
                                    "HTTP/1.1 408 Request Timeout\r\n" +
                                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                                )
                                w.flush()
                            }
                        } catch (ignored: Exception) {
                        } finally {
                            try {
                                s.close()
                            } catch (ignored: Exception) {
                            }
                        }
                    }
                } catch (ignored: Exception) {
                }
            }
            serveThread.isDaemon = true
            serveThread.start()
            // A：直连地址通（本地回 204）→ 节点超时，不补那句
            val direct = ServerSocket(0)
            try {
                val directPort = direct.localPort
                val directThread = Thread {
                    try {
                        val s: Socket = direct.accept()
                        val br = BufferedReader(InputStreamReader(s.getInputStream()))
                        while (true) {
                            val line = br.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val w = OutputStreamWriter(s.getOutputStream(), "UTF-8")
                        w.write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        w.flush()
                        s.close()
                    } catch (ignored: Exception) {
                    }
                }
                directThread.isDaemon = true
                directThread.start()
                val rA = DelayTester.testDelayDetailed(
                    "node-x", "http://127.0.0.1:$directPort/generate_204", 8000
                )
                check(!rA.ok(), "408 分支：直连通也算不通")
                check(
                    rA.reason == DelayTester.FailReason.NODE_TIMEOUT,
                    "408 分支：直连通时原因是节点拉测速地址超时"
                )
                check(
                    !rA.extra.contains("直连测速地址也不通"),
                    "408 分支：直连通时不补那句"
                )
            } finally {
                try {
                    direct.close()
                } catch (ignored: Exception) {
                }
            }
            // B：直连地址也不通 → 仍按节点超时，只补一句
            val rB = DelayTester.testDelayDetailed(
                "node-x", "http://127.0.0.1:${freePort()}/generate_204", 8000
            )
            check(!rB.ok(), "408 分支：直连不通也算不通")
            check(
                rB.reason == DelayTester.FailReason.NODE_TIMEOUT,
                "408 分支：直连不通时不再误报测速地址不通"
            )
            check(
                rB.extra.contains("直连测速地址也不通"),
                "408 分支：直连不通时补一句"
            )
        } finally {
            try {
                fake.close()
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * 控制器不通的快速路径：testLivenessDetailed 先探一次就返回，
     * 不再两次采样各探一次。9090 有监听（沙箱里有核心在跑）就跳过。
     */
    private fun testLivenessControllerUnreachable() {
        if (DelayTester.isControllerReachable(9090, 1000)) {
            println("SKIP: 控制器不通快速路径（9090 有监听）")
            return
        }
        val start = System.currentTimeMillis()
        val d = DelayTester.testLivenessDetailed(
            "node-x", DelayTester.DEFAULT_TEST_URL, 8000
        )
        val elapsed = System.currentTimeMillis() - start
        check(d.avgMs == -1, "快速路径：控制器不通时平均延迟 -1")
        check(d.fails == 2, "快速路径：控制器不通时失败次数记 2")
        check(
            d.result.reason == DelayTester.FailReason.CONTROLLER_UNREACHABLE,
            "快速路径：原因是控制器连不上"
        )
        check(elapsed < 5000, "快速路径：控制器不通时不拖时间（${elapsed}ms）")
    }

    /** TCP 真握手：本地回环监听着就通，没监听就报 TCP 连不上。 */
    private fun testTcpRealSocket() {
        val server = ServerSocket(0)
        try {
            val port = server.localPort
            val acceptThread = Thread {
                try {
                    val s = server.accept()
                    s.close()
                } catch (ignored: Exception) {
                }
            }
            acceptThread.isDaemon = true
            acceptThread.start()
            val ok = DelayTester.testTcpDelay("127.0.0.1", port, 3000)
            check(ok.ok(), "TCP 真握手：本地监听着就通")
            check(ok.method == DelayTester.Method.TCP, "TCP 真握手：方法标 TCP")
            check(ok.ms in 0..3000, "TCP 真握手：耗时在超时内")
            val closedPort = freePort()
            val fail = DelayTester.testTcpDelay("127.0.0.1", closedPort, 1000)
            check(!fail.ok(), "TCP 真握手：没监听就失败")
            check(
                fail.reason == DelayTester.FailReason.TCP_UNREACHABLE,
                "TCP 真握手：失败原因是 TCP 连不上"
            )
            check(
                DelayTester.testTcpDelay("", 443, 1000).reason ==
                    DelayTester.FailReason.TCP_UNREACHABLE,
                "TCP 真握手：空地址直接失败"
            )
        } finally {
            try {
                server.close()
            } catch (ignored: Exception) {
            }
        }
    }

    /** 控制器探测：监听着就通，没监听就不通。 */
    private fun testControllerProbe() {
        val server = ServerSocket(0)
        try {
            val port = server.localPort
            val acceptThread = Thread {
                try {
                    val s = server.accept()
                    s.close()
                } catch (ignored: Exception) {
                }
            }
            acceptThread.isDaemon = true
            acceptThread.start()
            check(
                DelayTester.isControllerReachable(port, 2000),
                "控制器探测：监听着就通"
            )
        } finally {
            try {
                server.close()
            } catch (ignored: Exception) {
            }
        }
        check(
            !DelayTester.isControllerReachable(freePort(), 1000),
            "控制器探测：没监听就不通"
        )
    }

    /** 直连测速地址验证：本地回 204 就通，没监听就不通。 */
    private fun testDirectCheck() {
        val server = ServerSocket(0)
        try {
            val port = server.localPort
            val serveThread = Thread {
                try {
                    val s: Socket = server.accept()
                    val br = BufferedReader(InputStreamReader(s.getInputStream()))
                    // 读掉请求头（读到空行）
                    while (true) {
                        val line = br.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val w = OutputStreamWriter(s.getOutputStream(), "UTF-8")
                    w.write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    w.flush()
                    s.close()
                } catch (ignored: Exception) {
                }
            }
            serveThread.isDaemon = true
            serveThread.start()
            check(
                DelayTester.checkTestUrlDirect("http://127.0.0.1:$port/generate_204", 3000),
                "直连验证：本地回 204 就通"
            )
        } finally {
            try {
                server.close()
            } catch (ignored: Exception) {
            }
        }
        check(
            !DelayTester.checkTestUrlDirect("http://127.0.0.1:${freePort()}/generate_204", 1000),
            "直连验证：没监听就不通"
        )
    }

    /** 找一个当前没监听的端口（先占后放，小概率竞态只影响单测本身）。 */
    private fun freePort(): Int {
        val s = ServerSocket(0)
        val p = s.localPort
        s.close()
        return p
    }
}
