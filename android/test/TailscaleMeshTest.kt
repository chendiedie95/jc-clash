package com.jcclash

/**
 * JVM 单测：Tailscale Mesh 状态机（v2.3.7 第 8 项）。
 * 只测与平台无关的部分：启动校验、后端状态映射、出口节点查找、日志脱敏。
 * 真连通（登录、ping、DNS）在沙箱里做不了，见 INTEGRATION.md。
 */
object TailscaleMeshTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testValidateStart()
        testMapBackendState()
        testFindExitNode()
        testScrubLog()
        println("TailscaleMeshTest: $passed passed")
    }

    private fun testValidateStart() {
        // 没 key、没旧状态：必须报 AuthKeyRequired。
        val err = TailscaleMesh.validateStart(MeshConfig(hostname = "jcgo-android"), false)
        check(err is MeshStartError.AuthKeyRequired, "没 key 没旧状态应报 AuthKeyRequired")
        // 有 key 就能过校验。
        check(
            TailscaleMesh.validateStart(MeshConfig(authKey = "tskey-auth-abc"), false) == null,
            "有 key 时校验通过"
        )
        // 有旧状态、无 key 也能过。
        check(
            TailscaleMesh.validateStart(MeshConfig(), true) == null,
            "有旧登录状态时无 key 也能过"
        )
        // 非法主机名。
        val badHost = TailscaleMesh.validateStart(MeshConfig(hostname = "jcgo_and"), false)
        check(badHost is MeshStartError.InvalidConfig, "主机名含下划线应报 InvalidConfig")
        // control 地址没 scheme。
        val badCtl = TailscaleMesh.validateStart(MeshConfig(controlUrl = "login.example.com"), true)
        check(badCtl is MeshStartError.InvalidConfig, "control 地址没 scheme 应报 InvalidConfig")
        // key 含空格。
        val badKey = TailscaleMesh.validateStart(MeshConfig(authKey = "tskey-auth-abc def"), false)
        check(badKey is MeshStartError.InvalidConfig, "key 含空格应报 InvalidConfig")
    }

    private fun testMapBackendState() {
        // Running 但没 IP：不算连上。
        val starting = TailscaleMesh.mapBackendState("Running", emptyList())
        check(!starting.connected && starting.state == MeshState.STARTING, "Running 没 IP 时为启动中、未连接")
        // Running + 有 IP：已连接。
        val connected = TailscaleMesh.mapBackendState(
            "Running", listOf("100.64.0.1"),
            selfHostname = "jcgo-android",
            tailnet = "test.tail123.ts.net",
            dnsSuffix = "tail123.ts.net",
            exitNode = "100.64.0.2",
            exitNodeOnline = true,
            peers = listOf(MeshPeer("n2", "phone", "phone.tail123.ts.net", "100.64.0.3", true, false))
        )
        check(connected.connected && connected.state == MeshState.CONNECTED, "Running + 有 IP 时已连接")
        check(connected.selfIp == "100.64.0.1" && connected.hostname == "jcgo-android", "自身信息映射")
        check(connected.tailnet == "test.tail123.ts.net" && connected.dnsSuffix == "tail123.ts.net", "tailnet 信息映射")
        check(connected.exitNode == "100.64.0.2" && connected.exitNodeOnline, "出口节点映射")
        check(connected.peers.size == 1 && connected.peers[0].name == "phone", "peers 映射")
        // 需要登录。
        for (b in listOf("NeedsLogin", "NeedsMachineAuth")) {
            val s = TailscaleMesh.mapBackendState(b, emptyList())
            check(!s.connected && s.state == MeshState.NEEDS_LOGIN, "$b 映射为需要登录")
        }
        val cases = mapOf(
            "Starting" to MeshState.STARTING,
            "Stopped" to MeshState.STOPPED,
            "NoState" to MeshState.NOT_STARTED
        )
        for ((backend, want) in cases) {
            val s = TailscaleMesh.mapBackendState(backend, emptyList())
            check(!s.connected && s.state == want, "$backend 映射为 ${want.label}")
        }
        // 未知状态：出错、未连接。
        val unknown = TailscaleMesh.mapBackendState("Weird", emptyList())
        check(!unknown.connected && unknown.state == MeshState.ERROR, "未知状态映射为出错")
    }

    private fun testFindExitNode() {
        val peers = listOf(
            MeshPeer("n1", "laptop", "laptop.tail123.ts.net", "100.64.0.2", true, false),
            MeshPeer("n2", "phone", "phone.tail123.ts.net", "100.64.0.3", false, false)
        )
        check(TailscaleMesh.findExitNode(peers, "laptop")?.id == "n1", "按主机名找出口节点")
        check(TailscaleMesh.findExitNode(peers, "phone.tail123.ts.net.")?.id == "n2", "按 MagicDNS 全名找（带尾点）")
        check(TailscaleMesh.findExitNode(peers, "100.64.0.2")?.id == "n1", "按 IP 找出口节点")
        check(TailscaleMesh.findExitNode(peers, "no-such") == null, "找不到返回 null")
    }

    private fun testScrubLog() {
        val key = "tskey-auth-SECRET-123"
        val log = "login with $key and again $key end"
        val scrubbed = TailscaleMesh.scrubLog(log, key)
        check(!scrubbed.contains(key), "脱敏后日志里不能有 key")
        check(scrubbed.contains("[auth-key 已隐藏]"), "脱敏后有占位符")
        check(TailscaleMesh.scrubLog(log, "") == log, "空 key 时原样返回")
    }
}
