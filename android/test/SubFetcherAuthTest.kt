package com.jcclash

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.io.FileInputStream
import java.net.InetSocketAddress
import java.net.URL
import java.security.KeyStore
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * JVM 单测：订阅下载的 Basic 认证（v2.2.1 修 401 bug）。
 * 起一个本地 HTTPS mock 订阅服务器（自签名证书 test/mock-server.jks，
 * 密码 test1234，只供本测试用），要求 Basic 认证；覆盖：正确密码 200、
 * 错密码 401、不带认证 401、带认证的同站 302 跳转（相对与绝对地址）
 * 仍能拿到内容；另测 basicAuthHeader / percentDecodeUserInfo 纯函数。
 *
 * 注意：mock 服务器只在 JVM 测试进程里跑，不进 APK。测试地址用
 * 127.0.0.1 而不用 localhost——沙箱里 localhost 先解析到 ::1，
 * IPv6 回环会被拦住导致握手挂起；证书 SAN 里已含 IP 127.0.0.1。
 */
object SubFetcherAuthTest {
    private var passed = 0
    private const val USER = "testuser"
    private const val PASS = "testpass123"
    private const val BODY = "proxies:\n  - {name: test-node, type: vless}\n"
    private const val FINAL_BODY = "proxies:\n  - {name: final-node, type: vless}\n"

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun expectedAuth(): String = "Basic " + Base64.getEncoder()
        .encodeToString("$USER:$PASS".toByteArray(Charsets.UTF_8))

    @JvmStatic
    fun main(args: Array<String>) {
        testBasicAuthHeader()
        testDownloadWithMockServer()
        println("TOTAL PASSED: $passed")
    }

    // ---- 纯函数：basicAuthHeader / percentDecodeUserInfo ----

    private fun testBasicAuthHeader() {
        check(
            SubFetcher.basicAuthHeader(URL("https://u:p@example.com/x")) ==
                "Basic " + Base64.getEncoder().encodeToString("u:p".toByteArray(Charsets.UTF_8)),
            "认证：有 userinfo 生成 Basic 头"
        )
        check(
            SubFetcher.basicAuthHeader(URL("https://example.com/x")) == null,
            "认证：无 userinfo 不发头"
        )
        check(SubFetcher.basicAuthHeader(null) == null, "认证：URL null 不发头")
        check(
            SubFetcher.basicAuthHeader(URL("https://u:p%40ss@example.com/x")) ==
                "Basic " + Base64.getEncoder().encodeToString("u:p@ss".toByteArray(Charsets.UTF_8)),
            "认证：%40 先解开再编码"
        )
        check(
            SubFetcher.basicAuthHeader(URL("https://u:pa%3Ass@example.com/x")) ==
                "Basic " + Base64.getEncoder().encodeToString("u:pa:ss".toByteArray(Charsets.UTF_8)),
            "认证：密码里的冒号保留"
        )
        check(
            SubFetcher.percentDecodeUserInfo("abc%zz%2") == "abc%zz%2",
            "认证：非法 % 序列原样保留"
        )
        check(SubFetcher.percentDecodeUserInfo("a%41b") == "aAb", "认证：%41 解成 A")
    }

    // ---- 端到端：本地 HTTPS mock 服务器 ----

    private fun testDownloadWithMockServer() {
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
        server.createContext("/sub.yaml") { ex -> handleAuthed(ex, BODY) }
        server.createContext("/final") { ex -> handleAuthed(ex, FINAL_BODY) }
        server.createContext("/redir") { ex ->
            ex.responseHeaders.set("Location", "/final")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/redir-abs") { ex ->
            val port = server.address.port
            ex.responseHeaders.set("Location", "https://127.0.0.1:$port/final")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        // 必须显式给线程池：executor 为 null 时请求没人处理，
        // 握手能通但永远等不到 HTTP 响应（读超时）。
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = pool
        server.start()
        val port = server.address.port
        try {
            // 只信任本测试的 mock 证书，且只放行 127.0.0.1（测完进程就退出）。
            HttpsURLConnection.setDefaultSSLSocketFactory(ssl.socketFactory)
            HttpsURLConnection.setDefaultHostnameVerifier { hostname, _ ->
                hostname == "127.0.0.1" || hostname == "localhost"
            }

            val base = "https://$USER:$PASS@127.0.0.1:$port"
            check(
                SubFetcher.download("$base/sub.yaml") == BODY,
                "认证：带正确账号密码返回 200 拿到内容"
            )
            expect401(
                "https://wrong:bad@127.0.0.1:$port/sub.yaml",
                "认证：错密码返回 401"
            )
            expect401("https://127.0.0.1:$port/sub.yaml", "认证：不带认证返回 401")
            check(
                SubFetcher.download("$base/redir") == FINAL_BODY,
                "认证：带认证的同站 302 跳转（相对地址）仍拿到内容"
            )
            check(
                SubFetcher.download("$base/redir-abs") == FINAL_BODY,
                "认证：带认证的同站 302 跳转（绝对地址）仍拿到内容"
            )
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    /** mock 端点：Authorization 对不上就 401，对上才返回内容。 */
    private fun handleAuthed(ex: HttpExchange, body: String) {
        val auth = ex.requestHeaders.getFirst("Authorization")
        if (auth != expectedAuth()) {
            ex.sendResponseHeaders(401, -1)
            ex.close()
            return
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/yaml")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
        ex.close()
    }

    /** 预期 download() 抛“订阅服务器返回 401”。 */
    private fun expect401(url: String, name: String) {
        try {
            SubFetcher.download(url)
        } catch (e: Exception) {
            check(e.message?.contains("401") == true, "$name（抛 401）")
            return
        }
        throw AssertionError("FAIL: $name（预期 401，却成功了）")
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
