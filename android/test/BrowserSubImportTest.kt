package com.jcclash

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.security.KeyStore
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * JVM 单测：浏览器导入订阅（过 Cloudflare 验证）。
 * 覆盖：页面分类（订阅 YAML / base64 订阅 / 多行节点链接 /
 * 验证页 / 其他页）、订阅正文归一化成 YAML、Cookie 头解析与组装、
 * 403 过期判断、内存 Cookie 存取；另起本地 HTTPS mock 服务器验
 * SubFetcher 带 Cookie 下载：带对的 Cookie 200，沒带或带错 403。
 *
 * mock 服务器只在 JVM 测试进程里跑，不进 APK。测试地址用
 * 127.0.0.1 而不用 localhost——沙箱里 localhost 先解析到 ::1，
 * IPv6 回环会被拦住导致握手挂起；证书 SAN 里已含 IP 127.0.0.1。
 * （与 SubFetcherAuthTest 同一套 mock 证书 test/mock-server.jks。）
 */
object BrowserSubImportTest {
    private var passed = 0

    private const val YAML = "proxies:\n" +
        "  - {name: test-node, type: vless, server: 1.2.3.4, port: 443, " +
        "uuid: 11111111-2222-3333-4444-555555555555}\n"
    private const val LINK =
        "vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443#test-node\n"
    private const val CHALLENGE_HTML = "<html><head>" +
        "<title>Just a moment...</title></head><body>" +
        "Checking your browser before accessing dash.example.com." +
        "</body></html>"
    private const val OTHER_TEXT = "Hello world, this is a normal page."

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testHostOf()
        testClassify()
        testNormalize()
        testCookieHeader()
        testExpiredError()
        testMemoryStore()
        testDownloadWithCookie()
        println("TOTAL PASSED: $passed")
    }

    private fun testHostOf() {
        check(
            BrowserSubImport.hostOf("https://dash.example.com/api/v1/x") ==
                "dash.example.com",
            "host：正常 URL 取 host"
        )
        check(
            BrowserSubImport.hostOf("https://DASH.Example.COM/x") ==
                "dash.example.com",
            "host：大小写统一成小写"
        )
        check(BrowserSubImport.hostOf(null) == null, "host：null 返回 null")
        check(BrowserSubImport.hostOf("not a url") == null, "host：非法串返回 null")
        check(BrowserSubImport.hostOf("") == null, "host：空串返回 null")
    }

    private fun testClassify() {
        check(
            BrowserSubImport.classifyPageText(YAML) ==
                BrowserSubImport.PageKind.SUBSCRIPTION,
            "分类：YAML 订阅认成订阅"
        )
        val b64 = Base64.getEncoder().encodeToString(YAML.toByteArray(Charsets.UTF_8))
        check(
            BrowserSubImport.classifyPageText(b64) ==
                BrowserSubImport.PageKind.SUBSCRIPTION,
            "分类：base64 订阅认成订阅"
        )
        check(
            BrowserSubImport.classifyPageText(LINK) ==
                BrowserSubImport.PageKind.SUBSCRIPTION,
            "分类：多行节点链接认成订阅"
        )
        check(
            BrowserSubImport.classifyPageText(CHALLENGE_HTML) ==
                BrowserSubImport.PageKind.CHALLENGE,
            "分类：Cloudflare 验证页认成验证页"
        )
        check(
            BrowserSubImport.classifyPageText(
                "Attention Required! | Cloudflare"
            ) == BrowserSubImport.PageKind.CHALLENGE,
            "分类：Attention Required 认成验证页"
        )
        check(
            BrowserSubImport.classifyPageText(OTHER_TEXT) ==
                BrowserSubImport.PageKind.OTHER,
            "分类：普通页面认成其他"
        )
        check(
            BrowserSubImport.classifyPageText(null) ==
                BrowserSubImport.PageKind.OTHER,
            "分类：null 认成其他"
        )
        check(
            BrowserSubImport.classifyPageText("   ") ==
                BrowserSubImport.PageKind.OTHER,
            "分类：空白认成其他"
        )
        check(BrowserSubImport.countProxies(YAML) == 1, "计数：YAML 里 1 个节点")
        check(BrowserSubImport.countProxies(OTHER_TEXT) == 0, "计数：普通页 0 个节点")
    }

    private fun testNormalize() {
        check(
            BrowserSubImport.normalizeToYaml(YAML) == YAML,
            "归一化：YAML 原样返回"
        )
        val fromLinks = BrowserSubImport.normalizeToYaml(LINK)
        check(fromLinks.contains("proxies:"), "归一化：链接行拼出 proxies YAML")
        check(
            SubParser.parseProxies(fromLinks).size == 1 &&
                SubParser.parseProxies(fromLinks)[0]["name"] == "test-node",
            "归一化：拼出的 YAML 能再解析回节点"
        )
        try {
            BrowserSubImport.normalizeToYaml(OTHER_TEXT)
            throw AssertionError("FAIL: 归一化：普通文本应抛异常")
        } catch (e: Exception) {
            check(
                e.message?.contains("没有可用节点") == true,
                "归一化：普通文本抛“没有可用节点”"
            )
        }
        try {
            BrowserSubImport.normalizeToYaml(null)
            throw AssertionError("FAIL: 归一化：null 应抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("为空") == true, "归一化：null 抛“内容为空”")
        }
    }

    private fun testCookieHeader() {
        val pairs = BrowserSubImport.parseCookieHeader(
            "cf_clearance=abc123; _cfuvid=xyz; Path=/; HttpOnly; Secure"
        )
        check(pairs["cf_clearance"] == "abc123", "Cookie：取到 cf_clearance")
        check(pairs["_cfuvid"] == "xyz", "Cookie：取到 _cfuvid")
        check(!pairs.containsKey("Path"), "Cookie：Path 属性丢掉")
        check(!pairs.containsKey("HttpOnly"), "Cookie：HttpOnly 属性丢掉")
        check(pairs.size == 2, "Cookie：只剩 2 个真正的 cookie 对")
        check(
            BrowserSubImport.buildCookieHeader(pairs) ==
                "cf_clearance=abc123; _cfuvid=xyz",
            "Cookie：拼回请求头"
        )
        check(
            BrowserSubImport.parseCookieHeader(null).isEmpty(),
            "Cookie：null 解析为空"
        )
        check(
            BrowserSubImport.parseCookieHeader("").isEmpty(),
            "Cookie：空串解析为空"
        )
        check(
            BrowserSubImport.parseCookieHeader("weird-no-equals; a=b") ==
                mapOf("a" to "b"),
            "Cookie：没有 = 的段丢掉"
        )
        // 往返：拼出来的头再解析回来不变
        val rebuilt = BrowserSubImport.parseCookieHeader(
            BrowserSubImport.buildCookieHeader(pairs)
        )
        check(rebuilt == pairs, "Cookie：解析→组装→解析往返一致")
    }

    private fun testExpiredError() {
        check(
            BrowserSubImport.isExpiredAuthError("订阅服务器返回 403"),
            "过期：403 判过期"
        )
        check(
            !BrowserSubImport.isExpiredAuthError("订阅服务器返回 404"),
            "过期：404 不判过期"
        )
        check(
            !BrowserSubImport.isExpiredAuthError("订阅服务器返回 401"),
            "过期：401 不判过期"
        )
        check(!BrowserSubImport.isExpiredAuthError(null), "过期：null 不判过期")
    }

    private fun testMemoryStore() {
        val store = BrowserSubImport.InMemoryCookieStore()
        check(!store.has("example.com"), "存取：一开始没有")
        store.put("example.com", "cf_clearance=ok")
        check(store.has("example.com"), "存取：存了就有")
        check(
            store.get("example.com") == "cf_clearance=ok",
            "存取：取回来的和存的一样"
        )
        check(store.get("other.com") == null, "存取：别的站取不到")
        store.remove("example.com")
        check(!store.has("example.com"), "存取：删了就没有")
    }

    // ---- 端到端：本地 HTTPS mock 服务器（要 Cookie 才给订阅） ----

    private fun testDownloadWithCookie() {
        val ksFile = findKeystore()
        val ks = KeyStore.getInstance("JKS")
        FileInputStream(ksFile).use { ks.load(it, "test1234".toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, "test1234".toCharArray())
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(kmf.keyManagers, tmf.trustManagers, null)

        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(ssl)
        server.createContext("/sub") { ex -> handleCookieGated(ex, YAML) }
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = pool
        server.start()
        val port = server.address.port
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(ssl.socketFactory)
            HttpsURLConnection.setDefaultHostnameVerifier { hostname, _ ->
                hostname == "127.0.0.1" || hostname == "localhost"
            }
            val url = "https://127.0.0.1:$port/sub"
            check(
                SubFetcher.downloadDetailed(url, "cf_clearance=ok").body == YAML,
                "Cookie 下载：带对的 Cookie 拿到订阅"
            )
            expect403(url, null, "Cookie 下载：不带 Cookie 返回 403")
            expect403(
                url, "cf_clearance=wrong",
                "Cookie 下载：带错的 Cookie 返回 403"
            )
            // 老入口（不带 Cookie）行为不变：同样 403
            try {
                SubFetcher.download(url)
                throw AssertionError("FAIL: Cookie 下载：老入口不带 Cookie 应 403")
            } catch (e: Exception) {
                check(
                    e.message?.contains("403") == true,
                    "Cookie 下载：老入口不带 Cookie 抛 403"
                )
            }
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    /** mock 端点：Cookie 对不上就 403（模拟 Cloudflare 验证墙），对上才返回订阅。 */
    private fun handleCookieGated(ex: HttpExchange, body: String) {
        val cookie = ex.requestHeaders.getFirst("Cookie")
        if (cookie != "cf_clearance=ok") {
            ex.sendResponseHeaders(403, -1)
            ex.close()
            return
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/yaml")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
        ex.close()
    }

    private fun expect403(url: String, cookie: String?, name: String) {
        try {
            SubFetcher.downloadDetailed(url, cookie)
        } catch (e: Exception) {
            check(e.message?.contains("403") == true, "$name（抛 403）")
            return
        }
        throw AssertionError("FAIL: $name（预期 403，却成功了）")
    }

    private fun findKeystore(): File {
        val candidates = listOf(
            File("test/mock-server.jks"),
            File("mini-clash-android/test/mock-server.jks")
        )
        for (f in candidates) if (f.isFile) return f
        throw AssertionError("FAIL: 找不到 mock 服务器证书 test/mock-server.jks")
    }
}
