package com.jcclash

import java.io.File

/**
 * JVM 单测：MitmEngine.matchRules（v3.0 “只看不改”）。
 * 只返回命中标签，不改流量；与 processRequest/processResponse
 * 的匹配语义一致（URL/map-local 首条命中，Header 全部列出，
 * Body 只在文本响应上匹配）。
 * 用法：java -cp ... com.jcclash.MitmMatchRulesTest
 */
object MitmMatchRulesTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun readFixture(name: String): String {
        val candidates = listOf(
            "../windows/app/mitm/fixtures/$name",
            "/home/hatch/workspace/jc-clash-rebase/windows/app/mitm/fixtures/$name",
            "windows/app/mitm/fixtures/$name"
        )
        for (c in candidates) {
            val f = File(c)
            if (f.isFile) return f.readText(Charsets.UTF_8)
        }
        throw AssertionError("FAIL: 找不到样例 $name")
    }

    private fun req(url: String): MitmHttpRequest {
        return MitmHttpRequest("GET", url, mutableMapOf(), ByteArray(0))
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val mgr = MitmManager()
        mgr.add("surge-demo", readFixture("surge.sgmodule"))
        val engine = MitmEngine(mgr)

        // URL 重写命中（首条即停）+ 请求头重写全部列出。
        val ads = engine.matchRules(req("https://api.example.com/v1/ads"))
        check(ads.any { it.contains("URL重写") && it.contains("reject-dict") }, "URL 重写命中：$ads")
        check(ads.any { it.contains("请求头重写") }, "请求头重写也列出：$ads")
        check(ads.none { it.contains("Body重写") }, "没给响应 Content-Type 时不匹配 Body 规则")

        // 响应是文本时 Body 规则才匹配。
        val feed = engine.matchRules(req("https://api.example.com/v1/feed"), "application/json")
        check(feed.any { it.contains("Body重写") }, "文本响应匹配 Body 规则：$feed")
        check(feed.any { it.contains("响应头重写") }, "响应头重写列出：$feed")

        // 响应不是文本时 Body 规则不匹配。
        val feedImg = engine.matchRules(req("https://api.example.com/v1/feed"), "image/png")
        check(feedImg.none { it.contains("Body重写") }, "图片响应不匹配 Body 规则")

        // map-local 命中。
        val mock = engine.matchRules(req("https://api.example.com/v1/mock"))
        check(mock.any { it.contains("本地映射") }, "map-local 命中：$mock")

        // 没命中的 URL 返回空。
        val none = engine.matchRules(req("https://other.example.com/hello"))
        check(none.isEmpty(), "没命中任何规则时返回空：$none")

        // 停用模块后不再匹配。
        mgr.setEnabled("surge-demo", false)
        check(engine.matchRules(req("https://api.example.com/v1/ads")).isEmpty(), "停用模块后不匹配")
        println("MitmMatchRulesTest: $passed passed")
    }
}
