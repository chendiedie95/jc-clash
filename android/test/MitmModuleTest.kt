package com.jcclash

import java.io.File

/**
 * JVM 单测：MITM 模块解析（v2.3.7 第 9 项）。
 * 样例文件复用 Go 版的 fixtures（mini-clash-windows/app/mitm/fixtures/），
 * 与 Go 版 module_test.go 覆盖同一批断言，保证两端语义一致。
 */
object MitmModuleTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun readFixture(name: String): String {
        val candidates = listOf(
            "test/fixtures/$name",
            "../mini-clash-windows/app/mitm/fixtures/$name",
            "mini-clash-android/test/fixtures/$name",
            "/home/hatch/workspace/mini-clash-windows/app/mitm/fixtures/$name"
        )
        for (c in candidates) {
            val f = File(c)
            if (f.isFile) return f.readText(Charsets.UTF_8)
        }
        throw AssertionError("FAIL: 找不到样例 $name（试过 ${candidates.joinToString()}）")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testParseSurge()
        testParseQuanX()
        testParseBad()
        testMatchHostname()
        testManager()
        println("MitmModuleTest: $passed passed")
    }

    private fun testParseSurge() {
        val mod = MitmModuleParser.parse("surge-demo", readFixture("surge.sgmodule"))
        check(mod.format == MitmFormat.SURGE, "Surge 样例格式为 surge")
        check(mod.errors.isEmpty(), "Surge 样例零错误（${mod.errors}）")
        check(mod.status() == "ok", "Surge 样例状态 ok")
        check(mod.desc == "演示用的 Surge 格式模块", "desc 解析")
        check(mod.hostnames.size == 2, "MITM 域名 2 个（排除项另计），得到 ${mod.hostnames}")
        check(mod.excludes.size == 1 && mod.excludes[0] == "tracker.example.com", "排除域名解析")
        check(mod.urlRewrites.size == 4, "URL 重写 4 条")
        val kinds = listOf("reject-dict", "reject-200", "302", "header")
        for (i in kinds.indices) {
            check(mod.urlRewrites[i].kind == kinds[i], "第 $i 条 URL 重写类型为 ${kinds[i]}")
        }
        check(mod.headerRewrites.size == 4, "Header 重写 4 条")
        check(mod.headerRewrites[0].op == "header-add" && mod.headerRewrites[0].field == "X-Debug-Test", "第一条 Header 重写")
        check(
            mod.headerRewrites[3].op == "header-replace-regex" && mod.headerRewrites[3].direction == "http-response",
            "第四条 Header 重写"
        )
        check(mod.bodyRewrites.size == 1 && mod.bodyRewrites[0].op == "body-replace-regex", "Body 重写 1 条")
        check(mod.mapLocals.size == 1 && mod.mapLocals[0].body == "{\"mock\":true}", "map-local 解析")
        check(mod.scripts.size == 1, "脚本 1 条")
        check(!mod.scripts[0].executable, "脚本 executable 恒为 false")
        check(mod.scripts[0].type == "http-response" && mod.scripts[0].requiresBody, "脚本字段解析")
        check(mod.hosts["api.example.com"] == "127.0.0.1", "[Host] 解析")
        check(mod.rules.size == 1, "[Rule] 保留 1 行")
    }

    private fun testParseQuanX() {
        val mod = MitmModuleParser.parse("quanx-demo", readFixture("quanx.conf"))
        check(mod.format == MitmFormat.QUANX, "QuanX 样例格式为 quantumult-x")
        check(mod.errors.isEmpty(), "QuanX 样例零错误（${mod.errors}）")
        check(mod.hostnames.size == 2, "QuanX MITM 域名 2 个")
        check(mod.urlRewrites.size == 3, "QuanX URL 重写 3 条")
        check(
            mod.mapLocals.size == 1 && mod.mapLocals[0].status == 200 && mod.mapLocals[0].body == "{\"echo\":true}",
            "script-echo-response 转 map-local"
        )
        check(mod.scripts.size == 1 && mod.scripts[0].type == "script-response-body", "QuanX 脚本 1 条")
        check(mod.headerRewrites.size == 2, "QuanX 头重写 2 条结构化规则")
        check(
            mod.headerRewrites[0].op == "header-replace" && mod.headerRewrites[0].field == "User-Agent" &&
                mod.headerRewrites[0].value == "QuanXTest/1.0",
            "QuanX 请求头重写解析"
        )
        check(
            mod.headerRewrites[1].direction == "http-response" && mod.headerRewrites[1].field == "Server" &&
                mod.headerRewrites[1].value == "JCGo",
            "QuanX 响应头重写解析"
        )
        check(mod.bodyRewrites.size == 1, "QuanX response-body 1 条 Body 重写")
        check(mod.warnings.isNotEmpty(), "filter_local 应有“只记录不执行”警告")
    }

    private fun testParseBad() {
        val mod = MitmModuleParser.parse("bad", readFixture("bad.sgmodule"))
        check(mod.status() == "failed", "坏格式模块状态 failed")
        check(mod.errors.size >= 5, "坏格式至少 5 个错误，得到 ${mod.errors.size}：${mod.errors}")
        check(mod.urlRewrites.any { it.kind == "reject-200" }, "坏模块里对的 reject-200 规则应保留")
        check(mod.hosts.isEmpty(), "坏 IP 的 [Host] 行应被丢弃")
    }

    private fun testMatchHostname() {
        val pos = listOf("api.example.com", "*.ads.example.com")
        val ex = listOf("tracker.example.com")
        val dis = listOf("safe.example.com")
        val cases = listOf(
            "api.example.com" to true,
            "x.ads.example.com" to true,
            "ads.example.com" to false,
            "tracker.example.com" to false,
            "safe.example.com" to false,
            "other.org" to false
        )
        for ((host, want) in cases) {
            check(
                MitmModuleParser.matchHostname(host, pos, ex, dis) == want,
                "matchHostname($host)=$want"
            )
        }
        check(MitmModuleParser.matchHostname("anything.example", listOf("*"), emptyList(), emptyList()), "`*` 命中任意域名")
        check(MitmModuleParser.matchHostname("a.b.example.com", listOf("*.example.com"), emptyList(), emptyList()), "*.example.com 命中多级子域")
    }

    private fun testManager() {
        val mgr = MitmManager()
        val bad = mgr.add("bad", readFixture("bad.sgmodule"))
        check(bad.status() == "failed", "bad 模块 failed")
        check(mgr.setEnabled("bad", true) != null, "failed 模块不允许启用")
        val good = mgr.add("good", readFixture("surge.sgmodule"))
        check(good.status() == "ok", "好模块 ok")
        check(mgr.matchesMitm("api.example.com"), "启用后 api.example.com 在 MITM 范围内")
        check(mgr.setEnabled("good", false) == null, "停用成功")
        check(!mgr.matchesMitm("api.example.com"), "停用后不在 MITM 范围内")
        check(mgr.resolveHost("api.example.com") == null, "停用后 [Host] 映射失效")
        check(mgr.setEnabled("good", true) == null, "重新启用成功")
        check(mgr.resolveHost("api.example.com") == "127.0.0.1", "[Host] 映射")
        check(mgr.setEnabled("no-such", true) != null, "不存在的模块启用应报错")
    }
}
