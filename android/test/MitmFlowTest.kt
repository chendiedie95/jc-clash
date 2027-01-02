package com.jcclash

/**
 * JVM 单测：MitM Flows 记录（v3.0）。
 * 环形缓冲、路径去查询串、类型判定——纯 Kotlin，不联网。
 * 用法：java -cp ... com.jcclash.MitmFlowTest
 */
object MitmFlowTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testRingBuffer()
        testSnapshotIsCopy()
        testClear()
        testStripQueryAndPath()
        testDetectKind()
        println("MitmFlowTest: $passed passed")
    }

    private fun testRingBuffer() {
        val store = MitmFlowStore(3)
        store.add(MitmFlowRecord(host = "a.test"))
        store.add(MitmFlowRecord(host = "b.test"))
        store.add(MitmFlowRecord(host = "c.test"))
        store.add(MitmFlowRecord(host = "d.test"))
        check(store.size() == 3, "环形缓冲满了丢最旧的（3 条）")
        val hosts = store.snapshot().map { it.host }
        check(hosts == listOf("b.test", "c.test", "d.test"), "留下的是最新的 3 条：$hosts")
        check(store.snapshot().first().id < store.snapshot().last().id, "id 递增")
    }

    private fun testSnapshotIsCopy() {
        val store = MitmFlowStore()
        val f = store.add(MitmFlowRecord(host = "a.test", status = 200))
        val snap = store.snapshot()
        check(snap.size == 1 && snap[0].host == "a.test", "snapshot 能取到记录")
        // 改 snapshot 不影响 store 里的记录。
        snap[0].host = "tampered.test"
        check(store.snapshot()[0].host == "a.test", "snapshot 是拷贝，改了不影响 store")
        // touch 补字段。
        store.touch(f) { it.respBytes = 1234 }
        check(store.snapshot()[0].respBytes == 1234L, "touch 能补字段")
    }

    private fun testClear() {
        val store = MitmFlowStore()
        store.add(MitmFlowRecord(host = "a.test"))
        store.clear()
        check(store.size() == 0 && store.snapshot().isEmpty(), "clear 后为空")
    }

    private fun testStripQueryAndPath() {
        check(
            mitmStripQuery("http://api.test/hello?token=secret123&x=1") == "http://api.test/hello",
            "去查询串后不含 token"
        )
        check(
            mitmStripQuery("https://api.test/a/b#frag") == "https://api.test/a/b",
            "去 fragment"
        )
        check(mitmPathOf("http://api.test/hello?token=secret123") == "/hello", "path 不含查询串")
        check(mitmPathOf("http://api.test/") == "/", "根路径")
        check(mitmPathOf("https://api.test") == "/", "无路径时返回 /")
        check(!mitmStripQuery("http://api.test/hello?token=secret123").contains("secret123"), "token 绝不进 Flow")
    }

    private fun testDetectKind() {
        check(
            mitmDetectKind("http", "websocket", 101, null) == MitmFlowKind.WEBSOCKET,
            "Upgrade: websocket + 101 → websocket"
        )
        check(
            mitmDetectKind("http", "websocket", 200, null) == MitmFlowKind.HTTP,
            "Upgrade 但不是 101 → 不是 websocket"
        )
        check(
            mitmDetectKind("http", null, 200, "text/event-stream") == MitmFlowKind.SSE,
            "text/event-stream → sse"
        )
        check(
            mitmDetectKind("http", null, 200, "text/event-stream; charset=utf-8") == MitmFlowKind.SSE,
            "带 charset 的 event-stream 也是 sse"
        )
        check(
            mitmDetectKind("https", null, 200, "application/json") == MitmFlowKind.HTTPS,
            "https → https"
        )
        check(
            mitmDetectKind("http", null, 200, "application/json") == MitmFlowKind.HTTP,
            "http → http"
        )
    }
}
