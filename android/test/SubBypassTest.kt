package com.jcclash

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * JVM 单测：订阅更新绕开 VPN（2027-01-01 订阅 bypass）。
 *
 * 背景：VPN（TUN）开着时，手机全部流量都被 TUN 接管走代理，包括
 * 本 App 自己拉订阅的请求——订阅更新走 mihomo → VLESS 节点 →
 * 订阅服务器；节点一挂订阅也拉不下来。修法：订阅连接的 socket 经
 * VpnService.protect() 保护后不走 TUN、直连订阅服务器。
 * 实现：SubFetcher 里的 ProtectingSSLSocketFactory 包装默认工厂，
 * 建出来的每个 socket 先经注入的 socketProtector 保护再返回。
 *
 * 覆盖：
 * 1. 工厂单元：每个 createSocket 重载都调 protector，返回的 socket
 *    就是被保护的那个；protector 返回 false 也不抛（照常返回 socket，
 *    只是仍走 VPN 的老行为）。
 * 2. 端到端：本地 HTTPS mock 服务器 + 注入 recording protector，
 *    SubFetcher.download() 能拿到内容，且 protector 至少被调一次
 *    （证明订阅拉取真的走了保护型工厂）。
 * 3. 无 protector 时下载仍能工作（老行为不变）。
 *
 * mock 服务器与 SubFetcherAuthTest 同款（自签名证书
 * test/mock-server.jks，密码 test1234，只供本测试用）；地址用
 * 127.0.0.1 而不用 localhost——沙箱里 localhost 先解析到 ::1，
 * IPv6 回环会被拦住导致握手挂起；证书 SAN 里已含 IP 127.0.0.1。
 */
object SubBypassTest {
    private var passed = 0
    private const val BODY = "proxies:\n  - {name: test-node, type: vless}\n"

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testProtectingFactoryUnit()
        testDownloadCallsProtector()
        testNoProtectorStillWorks()
        println("TOTAL PASSED: $passed")
    }

    /** 假 delegate 工厂：只造未连接的空 Socket，不碰网络。 */
    private class FakeFactory : SSLSocketFactory() {
        val created = mutableListOf<Socket>()
        override fun getDefaultCipherSuites(): Array<String> = emptyArray()
        override fun getSupportedCipherSuites(): Array<String> = emptyArray()
        override fun createSocket(
            s: Socket?, host: String?, port: Int, autoClose: Boolean
        ): Socket {
            val sock = Socket()
            created.add(sock)
            return sock
        }

        override fun createSocket(host: String?, port: Int): Socket {
            val sock = Socket()
            created.add(sock)
            return sock
        }

        override fun createSocket(
            host: String?, port: Int, localHost: InetAddress?, localPort: Int
        ): Socket {
            val sock = Socket()
            created.add(sock)
            return sock
        }

        override fun createSocket(host: InetAddress?, port: Int): Socket {
            val sock = Socket()
            created.add(sock)
            return sock
        }

        override fun createSocket(
            address: InetAddress?, port: Int,
            localAddress: InetAddress?, localPort: Int
        ): Socket {
            val sock = Socket()
            created.add(sock)
            return sock
        }

        override fun createSocket(): Socket {
            val sock = Socket()
            created.add(sock)
            return sock
        }
    }

    // ---- 1. 工厂单元 ----

    private fun testProtectingFactoryUnit() {
        val fake = FakeFactory()
        val guarded = mutableListOf<Socket>()
        val factory = SubFetcher.ProtectingSSLSocketFactory(fake) { s ->
            guarded.add(s)
            true
        }
        check(factory.defaultCipherSuites.isEmpty(), "工厂：默认套件透传 delegate")
        check(factory.supportedCipherSuites.isEmpty(), "工厂：支持套件透传 delegate")

        val s1 = factory.createSocket()
        val s2 = factory.createSocket("127.0.0.1", 443)
        val s3 = factory.createSocket(InetAddress.getByName("127.0.0.1"), 443)
        val s4 = factory.createSocket("127.0.0.1", 443, InetAddress.getByName("127.0.0.1"), 0)
        val s5 = factory.createSocket(
            InetAddress.getByName("127.0.0.1"), 443,
            InetAddress.getByName("127.0.0.1"), 0
        )
        val plain = Socket()
        val s6 = factory.createSocket(plain, "127.0.0.1", 443, true)
        check(guarded.size == 7, "工厂：6 个重载共保护 7 个 socket（含分层那个的底层 socket）")
        check(guarded.contains(s1), "工厂：createSocket() 的 socket 被保护")
        check(guarded.contains(s2), "工厂：createSocket(host, port) 的 socket 被保护")
        check(guarded.contains(s3), "工厂：createSocket(InetAddress, port) 的 socket 被保护")
        check(guarded.contains(s4), "工厂：createSocket(host, port, 本地) 的 socket 被保护")
        check(guarded.contains(s5), "工厂：createSocket(InetAddress, port, 本地) 的 socket 被保护")
        check(guarded.contains(plain), "工厂：分层 socket 的底层 socket 也被保护")
        check(guarded.contains(s6), "工厂：分层返回的 socket 被保护")
        (fake.created + plain).forEach { runCatching { it.close() } }

        // protector 返回 false 也不抛：照常返回 socket（老行为）。
        val failing = SubFetcher.ProtectingSSLSocketFactory(FakeFactory()) { false }
        val s7 = failing.createSocket()
        check(s7 is Socket, "工厂：protector 失败时仍返回 socket、不抛")
        runCatching { s7.close() }
    }

    // ---- 2/3. 端到端（mock HTTPS 服务器） ----

    private fun testDownloadCallsProtector() {
        val (server, pool, port) = startMockServer()
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(mockSsl().socketFactory)
            HttpsURLConnection.setDefaultHostnameVerifier { hostname, _ ->
                hostname == "127.0.0.1" || hostname == "localhost"
            }
            val guarded = mutableListOf<Socket>()
            SubFetcher.setSocketProtector { s ->
                guarded.add(s)
                true
            }
            try {
                val body = SubFetcher.download("https://127.0.0.1:$port/sub.yaml")
                check(body == BODY, "端到端：注入 protector 后下载仍能拿到内容")
                check(guarded.isNotEmpty(), "端到端：下载时 protector 至少被调一次（socket 被保护）")
            } finally {
                SubFetcher.setSocketProtector(null)
            }
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    private fun testNoProtectorStillWorks() {
        val (server, pool, port) = startMockServer()
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(mockSsl().socketFactory)
            HttpsURLConnection.setDefaultHostnameVerifier { hostname, _ ->
                hostname == "127.0.0.1" || hostname == "localhost"
            }
            SubFetcher.setSocketProtector(null)
            val body = SubFetcher.download("https://127.0.0.1:$port/sub.yaml")
            check(body == BODY, "无 protector：下载仍能工作（老行为不变）")
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    private fun mockSsl(): SSLContext {
        val ksFile = findKeystore()
        val ks = KeyStore.getInstance("JKS")
        FileInputStream(ksFile).use { ks.load(it, "test1234".toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, "test1234".toCharArray())
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(kmf.keyManagers, tmf.trustManagers, null)
        return ssl
    }

    private fun startMockServer(): Triple<HttpsServer, java.util.concurrent.ExecutorService, Int> {
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(mockSsl())
        server.createContext("/sub.yaml") { ex ->
            val bytes = BODY.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.set("Content-Type", "application/yaml")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        // 必须显式给线程池：executor 为 null 时请求没人处理，
        // 握手能通但永远等不到 HTTP 响应（读超时）。
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = pool
        server.start()
        return Triple(server, pool, server.address.port)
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
