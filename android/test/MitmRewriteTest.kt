package com.jcclash

import java.io.File

/**
 * JVM 单测：MITM 重写引擎（v2.3.7 第 9 项）。
 * 与 Go 版 rewrite_test.go 覆盖同一批断言，保证两端语义一致。
 */
object MitmRewriteTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun readFixture(name: String): String {
        val candidates = listOf(
            "../mini-clash-windows/app/mitm/fixtures/$name",
            "/home/hatch/workspace/mini-clash-windows/app/mitm/fixtures/$name"
        )
        for (c in candidates) {
            val f = File(c)
            if (f.isFile) return f.readText(Charsets.UTF_8)
        }
        throw AssertionError("FAIL: 找不到样例 $name")
    }

    private fun testEngine(): MitmEngine {
        val mgr = MitmManager()
        mgr.add("surge-demo", readFixture("surge.sgmodule"))
        return MitmEngine(mgr)
    }

    private fun req(url: String, headers: Map<String, String> = emptyMap(), body: String = ""): MitmHttpRequest {
        val h = mutableMapOf<String, MutableList<String>>()
        for ((k, v) in headers) h[MitmEngine.canonHeader(k)] = mutableListOf(v)
        return MitmHttpRequest("GET", url, h, body.toByteArray(Charsets.UTF_8))
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testReject()
        testRedirectAndTransparent()
        testHeaderRewrite()
        testBodyRewrite()
        testMapLocal()
        testNoMatch()
        testFramingHeaders()
        testQuanX()
        testDisabled()
        println("MitmRewriteTest: $passed passed")
    }

    private fun testReject() {
        val e = testEngine()
        val out = e.processRequest(req("https://api.example.com/v1/ads?x=1"))
        check(out.action == "reject" && out.response?.status == 200, "广告接口 reject-dict（200）")
        check(String(out.response!!.body, Charsets.UTF_8) == "{}", "reject-dict 体为 {}")
        val out2 = e.processRequest(req("https://api.example.com/v1/splash"))
        check(out2.action == "reject" && out2.response?.status == 200 && out2.response!!.body.isEmpty(), "splash reject-200 空体")
    }

    private fun testRedirectAndTransparent() {
        val e = testEngine()
        val out = e.processRequest(req("https://api.example.com/old/page?x=1"))
        check(out.action == "redirect" && out.response?.status == 302, "old 应 302")
        check(
            out.response!!.headers["Location"]?.firstOrNull() == "https://api.example.com/new/page?x=1",
            "302 目标保留捕获组与查询串"
        )
        val out2 = e.processRequest(req("https://api.example.com/v1/feed?page=2"))
        check(out2.action == "forward", "feed 应放行")
        check(out2.newUrl == "https://api.example.com/v2/feed?page=2", "透明重写只换匹配段")
        check(out2.headers["Host"]?.firstOrNull() == "api.example.com", "透明重写后 Host 头跟上")
    }

    private fun testHeaderRewrite() {
        val e = testEngine()
        val r = req(
            "https://api.example.com/v1/feed",
            mapOf("User-Agent" to "Mozilla/5.0", "Cookie" to "a=b")
        )
        val out = e.processRequest(r)
        check(out.action == "forward", "应放行")
        check(out.headers["X-Debug-Test"]?.firstOrNull() == "1", "header-add 加上 X-Debug-Test")
        check(!out.headers.containsKey("Cookie"), "header-del 删掉 Cookie")
        check(out.headers["User-Agent"]?.firstOrNull() == "JCGoTest/1.0", "header-replace 改 User-Agent")
        val r2 = req("https://api.example.com/v1/feed")
        val out2 = e.processRequest(r2)
        check(!out2.headers.containsKey("User-Agent"), "原先没有时 header-replace 不凭空加")
        val resp = MitmHttpResponse(200, mutableMapOf("Server" to mutableListOf("nginx/1.25")), "x".toByteArray(Charsets.UTF_8))
        val got = e.processResponse(r, resp)
        check(got.headers["Server"]?.firstOrNull() == "Apache/1.25", "header-replace-regex 只换匹配部分")
    }

    private fun testBodyRewrite() {
        val e = testEngine()
        val r = req("https://api.example.com/v1/feed")
        val resp = MitmHttpResponse(
            200, mutableMapOf(),
            "{\"ad\":true,\"x\":1}".toByteArray(Charsets.UTF_8), "application/json"
        )
        val got = e.processResponse(r, resp)
        check(String(got.body, Charsets.UTF_8) == "{\"ad\":false,\"x\":1}", "Body 正则替换")
        val resp2 = MitmHttpResponse(
            200, mutableMapOf(),
            byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47), "image/png"
        )
        val got2 = e.processResponse(r, resp2)
        check(got2.body.size == 4 && got2.body[0] == 0x89.toByte(), "图片体不做 Body 重写")
        val big = ByteArray(MitmEngine.DEFAULT_MAX_BODY_SIZE + 10) { 'a'.code.toByte() }
        val resp3 = MitmHttpResponse(200, mutableMapOf(), big, "text/plain")
        val got3 = e.processResponse(r, resp3)
        check(got3.body.size == big.size, "超大体跳过 Body 重写")
    }

    private fun testMapLocal() {
        val e = testEngine()
        val out = e.processRequest(req("https://api.example.com/v1/mock"))
        check(out.action == "maplocal" && out.response?.status == 200, "mock 走 map-local")
        check(String(out.response!!.body, Charsets.UTF_8) == "{\"mock\":true}", "map-local 体")
        check(out.response!!.headers["Content-Type"]?.firstOrNull() == "application/json", "map-local JSON 类型")
    }

    private fun testNoMatch() {
        val e = testEngine()
        val out = e.processRequest(req("https://other.org/hello", mapOf("X-A" to "1"), "body"))
        check(out.action == "forward" && out.newUrl == "https://other.org/hello", "不匹配原样放行")
        check(out.headers["X-A"]?.firstOrNull() == "1", "不匹配不改头")
    }

    private fun testFramingHeaders() {
        val mgr = MitmManager()
        mgr.add(
            "x",
            "[MITM]\nhostname = example.com\n[Header Rewrite]\n" +
                "http-request ^https?://example\\.com/ header-replace Content-Length 5\n" +
                "http-request ^https?://example\\.com/ header-del Transfer-Encoding\n"
        )
        val e = MitmEngine(mgr)
        val r = req("https://example.com/", mapOf("Content-Length" to "10", "Transfer-Encoding" to "chunked"))
        val out = e.processRequest(r)
        check(out.headers["Content-Length"]?.firstOrNull() == "10", "Content-Length 不许改")
        check(out.headers["Transfer-Encoding"]?.firstOrNull() == "chunked", "Transfer-Encoding 不许删")
    }

    private fun testQuanX() {
        val mgr = MitmManager()
        mgr.add("quanx", readFixture("quanx.conf"))
        val e = MitmEngine(mgr)
        val r = req("https://api.example.com/v1/x", mapOf("User-Agent" to "Old/1.0"))
        val out = e.processRequest(r)
        check(out.headers["User-Agent"]?.firstOrNull() == "QuanXTest/1.0", "QuanX 头重写")
        val resp = MitmHttpResponse(
            200, mutableMapOf("Server" to mutableListOf("nginx")),
            "ok".toByteArray(Charsets.UTF_8)
        )
        val got = e.processResponse(r, resp)
        check(got.headers["Server"]?.firstOrNull() == "JCGo", "QuanX 响应头重写")
        val out2 = e.processRequest(req("https://api.example.com/v1/echo"))
        check(
            out2.action == "maplocal" && String(out2.response!!.body, Charsets.UTF_8) == "{\"echo\":true}",
            "script-echo-response 走 map-local"
        )
    }

    private fun testDisabled() {
        val e = testEngine()
        check(e.manager.setEnabled("surge-demo", false) == null, "停用成功")
        val out = e.processRequest(req("https://api.example.com/v1/ads"))
        check(out.action == "forward", "模块停用后规则不生效")
    }
}
