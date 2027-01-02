package com.jcclash

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLSocket

/**
 * JVM 单测：MitM 本地代理端到端（v3.0，回环流量）。
 * 假 SOCKS5 + 假上行（明文 HTTP / TLS / 回显），不连外网。
 * 用法：java -Djava.net.preferIPv4Stack=true -cp ... com.jcclash.MitmProxyTest
 */
object MitmProxyTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private val MODULE_TEXT = """#!name=ads-test
[MITM]
hostname = api.test, *.ads.test
[URL Rewrite]
^https?://api\.test/ads - reject-dict
^https?://api\.test/v1/feed https://api.test/v2/feed header
"""

    /** 假 SOCKS5：按 (host, port) 路由到本地目标端口。 */
    private class FakeSocks5(private val route: (String, Int) -> Int) {
        val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        private val acceptThread = Thread({
            while (!server.isClosed) {
                try {
                    val s = server.accept()
                    val t = Thread({ handle(s) }, "fake-socks5")
                    t.isDaemon = true
                    t.start()
                } catch (_: Exception) {
                    return@Thread
                }
            }
        }, "fake-socks5-accept").apply { isDaemon = true; start() }

        private fun handle(sock: Socket) {
            try {
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())
                // 握手。
                input.read(); input.read(); input.read()
                output.write(byteArrayOf(0x05, 0x00))
                output.flush()
                // CONNECT 请求。
                input.read(); input.read(); input.read()
                val atyp = input.read()
                val host = when (atyp) {
                    0x01 -> {
                        val b = ByteArray(4)
                        input.readNBytes(b, 0, 4)
                        b.joinToString(".") { (it.toInt() and 0xFF).toString() }
                    }
                    0x03 -> {
                        val n = input.read()
                        val b = ByteArray(n)
                        input.readNBytes(b, 0, n)
                        String(b, Charsets.UTF_8)
                    }
                    else -> throw IllegalStateException("ATYP=$atyp")
                }
                val portBytes = ByteArray(2)
                input.readNBytes(portBytes, 0, 2)
                val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
                output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                output.flush()
                val target = Socket("127.0.0.1", route(host, port))
                val tIn = BufferedInputStream(target.getInputStream())
                val tOut = BufferedOutputStream(target.getOutputStream())
                val t1 = Thread {
                    try {
                        copy(input, tOut); tOut.flush()
                    } catch (_: Exception) {
                    } finally {
                        try {
                            target.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                val t2 = Thread {
                    try {
                        copy(tIn, output); output.flush()
                    } catch (_: Exception) {
                    } finally {
                        try {
                            sock.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                t1.isDaemon = true; t2.isDaemon = true
                t1.start(); t2.start()
                t1.join(); t2.join()
            } catch (_: Exception) {
                try {
                    sock.close()
                } catch (_: Exception) {
                }
            }
        }

        // 注意：每次写完都 flush。假 SOCKS5 的管道是 BufferedOutputStream，
        // 不 flush 的话小请求会一直躺在缓冲区里发不出去，上游收不到请求、
        // 代理卡在读响应头、客户端超时拿到空响应（已踩过这个坑）。
        private fun copy(input: java.io.InputStream, output: java.io.OutputStream) {
            val buf = ByteArray(8192)
            while (true) {
                val n = try {
                    input.read(buf)
                } catch (_: Exception) {
                    break
                }
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        }

        fun stop() {
            try {
                server.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 假上行 HTTP 服务器：按路径回固定响应。
     * /events → text/event-stream；带 Upgrade: websocket → 101 后回显；
     * 其余 → application/json {"ok":true}。
     */
    private class FakeHttpUpstream {
        val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        private val acceptThread = Thread({
            while (!server.isClosed) {
                try {
                    val s = server.accept()
                    val t = Thread({ handle(s) }, "fake-http")
                    t.isDaemon = true
                    t.start()
                } catch (_: Exception) {
                    return@Thread
                }
            }
        }, "fake-http-accept").apply { isDaemon = true; start() }

        private fun handle(sock: Socket) {
            try {
                sock.soTimeout = 10000
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())
                val reqLine = readLine(input) ?: return
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: return
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val target = reqLine.split(" ").getOrNull(1) ?: "/"
                val path = target.substringBefore('?')
                if (headers["upgrade"]?.equals("websocket", ignoreCase = true) == true) {
                    output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".toByteArray(Charsets.UTF_8))
                    output.flush()
                    // 101 之后回显原始帧。
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = try {
                            input.read(buf)
                        } catch (_: Exception) {
                            break
                        }
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        output.flush()
                    }
                    return
                }
                val (ct, body) = if (path == "/events") {
                    "text/event-stream" to "data: hi\n\n".toByteArray(Charsets.UTF_8)
                } else {
                    "application/json" to "{\"ok\":true}".toByteArray(Charsets.UTF_8)
                }
                val head = "HTTP/1.1 200 OK\r\nContent-Type: $ct\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                output.write(head.toByteArray(Charsets.UTF_8))
                output.write(body)
                output.flush()
            } catch (_: Exception) {
            } finally {
                try {
                    sock.close()
                } catch (_: Exception) {
                }
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b == -1) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
            }
            return sb.toString()
        }

        fun stop() {
            try {
                server.close()
            } catch (_: Exception) {
            }
        }
    }

    /** 假上行 TLS 服务器：叶子证书由测试 CA 签发，内层与 FakeHttpUpstream 同款。 */
    private class FakeTlsUpstream(ca: MitmCa.CaBundle, host: String) {
        private val ctx = MitmControllerTest.serverContextFor(ca, host)
        private val plain = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int = plain.localPort
        private val acceptThread = Thread({
            while (!plain.isClosed) {
                try {
                    val raw = plain.accept()
                    val tls = ctx.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
                    tls.useClientMode = false
                    val t = Thread({
                        try {
                            tls.startHandshake()
                            // 握手后把 TLS 流转给一个本地 HTTP 上行处理：这里直接复用
                            // FakeHttpUpstream 的处理逻辑——把它挂到回环 TCP 上。
                            // 简化：直接在 TLS 流上跑 HTTP 处理。
                            handleTls(tls)
                        } catch (_: Exception) {
                            try {
                                tls.close()
                            } catch (_: Exception) {
                            }
                        }
                    }, "fake-tls")
                    t.isDaemon = true
                    t.start()
                } catch (_: Exception) {
                    return@Thread
                }
            }
        }, "fake-tls-accept").apply { isDaemon = true; start() }

        private fun handleTls(tls: SSLSocket) {
            // 与 FakeHttpUpstream.handle 相同的最小实现（TLS 流上）。
            try {
                tls.soTimeout = 10000
                val input = BufferedInputStream(tls.inputStream)
                val output = BufferedOutputStream(tls.outputStream)
                val reqLine = readLine(input) ?: return
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: return
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                val target = reqLine.split(" ").getOrNull(1) ?: "/"
                val path = target.substringBefore('?')
                val (ct, body) = if (path == "/events") {
                    "text/event-stream" to "data: hi\n\n".toByteArray(Charsets.UTF_8)
                } else {
                    "application/json" to "{\"ok\":true}".toByteArray(Charsets.UTF_8)
                }
                val head = "HTTP/1.1 200 OK\r\nContent-Type: $ct\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                output.write(head.toByteArray(Charsets.UTF_8))
                output.write(body)
                output.flush()
            } catch (_: Exception) {
            } finally {
                try {
                    tls.close()
                } catch (_: Exception) {
                }
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b == -1) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
            }
            return sb.toString()
        }

        fun stop() {
            try {
                plain.close()
            } catch (_: Exception) {
            }
        }
    }

    /** 假回显服务器（透传测试用）。 */
    private class FakeEcho {
        val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        private val acceptThread = Thread({
            while (!server.isClosed) {
                try {
                    val s = server.accept()
                    val t = Thread({
                        try {
                            val buf = ByteArray(8192)
                            while (true) {
                                val n = s.getInputStream().read(buf)
                                if (n <= 0) break
                                s.getOutputStream().write(buf, 0, n)
                                s.getOutputStream().flush()
                            }
                        } catch (_: Exception) {
                        } finally {
                            try {
                                s.close()
                            } catch (_: Exception) {
                            }
                        }
                    }, "fake-echo")
                    t.isDaemon = true
                    t.start()
                } catch (_: Exception) {
                    return@Thread
                }
            }
        }, "fake-echo-accept").apply { isDaemon = true; start() }

        fun stop() {
            try {
                server.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun freePort(): Int {
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { return it.localPort }
    }

    private fun readAll(sock: Socket, timeoutMs: Int = 5000): ByteArray {
        sock.soTimeout = timeoutMs
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        try {
            while (true) {
                val n = sock.getInputStream().read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        } catch (_: java.net.SocketTimeoutException) {
            // 超时即认为读完（101/透传场景下对端还开着）。
        }
        return out.toByteArray()
    }

    private fun waitFlow(flows: MitmFlowStore, timeoutMs: Long = 5000, pred: (MitmFlowRecord) -> Boolean): MitmFlowRecord? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val found = flows.snapshot().firstOrNull(pred)
            if (found != null) return found
            Thread.sleep(50)
        }
        return null
    }

    @JvmStatic
    fun main(args: Array<String>) {
        MitmCa.ensureProvider()
        val ca = MitmCa.generate()
        val httpUp = FakeHttpUpstream()
        val tlsUp = FakeTlsUpstream(ca, "api.test")
        val echo = FakeEcho()
        val socks = FakeSocks5 { host, port ->
            when {
                host == "other.test" -> echo.port
                port == 443 -> tlsUp.port
                else -> httpUp.port
            }
        }
        val mgr = MitmManager()
        mgr.add("ads-test", MODULE_TEXT)
        val engine = MitmEngine(mgr)
        val flows = MitmFlowStore()
        val proxyPort = freePort()
        val proxy = MitmProxyServer(
            ca, mgr, engine, flows,
            listenPort = proxyPort,
            upstreamSocksHost = "127.0.0.1",
            upstreamSocksPort = socks.port,
            tlsClientFactory = MitmControllerTest.trustFactoryFor(ca)
        )
        check(proxy.start() == null, "代理能启动")
        try {
            testPlainHttp(proxyPort, flows)
            testHttpsIntercept(proxyPort, flows, ca)
            testTunnel(proxyPort, flows)
            testRuleMarking(proxyPort, flows)
            testSse(proxyPort, flows)
            testWebSocket(proxyPort, flows)
        } finally {
            proxy.stop()
            socks.stop()
            httpUp.stop()
            tlsUp.stop()
            echo.stop()
        }
        println("MitmProxyTest: $passed passed")
    }

    private fun testPlainHttp(proxyPort: Int, flows: MitmFlowStore) {
        val before = flows.size()
        Socket("127.0.0.1", proxyPort).use { s ->
            s.getOutputStream().write(
                "GET http://api.test/hello?token=secret123 HTTP/1.1\r\nHost: api.test\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8)
            )
            s.getOutputStream().flush()
            val resp = readAll(s).toString(Charsets.UTF_8)
            check(resp.contains("200 OK") && resp.contains("{\"ok\":true}"), "明文 HTTP 原样回包：$resp")
        }
        val f = waitFlow(flows) { it.host == "api.test" && it.path == "/hello" }
        check(f != null, "明文请求进了 Flow")
        if (f != null) {
            check(f.method == "GET", "Flow 方法 GET")
            check(f.status == 200, "Flow 状态 200")
            check(f.kind == MitmFlowKind.HTTP, "Flow 类型 http")
            check(f.intercepted, "MITM 域名标记为拦截")
            check(!f.path.contains("secret123"), "Flow 路径不含 token")
            check(f.respBytes > 0, "Flow 记了下行字节")
            check(flows.size() == before + 1, "只记了一条 Flow")
        }
    }

    private fun testHttpsIntercept(proxyPort: Int, flows: MitmFlowStore, ca: MitmCa.CaBundle) {
        val raw = Socket("127.0.0.1", proxyPort)
        raw.soTimeout = 5000
        raw.getOutputStream().write("CONNECT api.test:443 HTTP/1.1\r\nHost: api.test:443\r\n\r\n".toByteArray(Charsets.UTF_8))
        raw.getOutputStream().flush()
        val buf = ByteArray(1024)
        val n = raw.getInputStream().read(buf)
        val head = String(buf, 0, n, Charsets.UTF_8)
        check(head.contains("200"), "CONNECT 回 200：$head")
        val factory = MitmControllerTest.trustFactoryFor(ca)
        val tls = factory.createSocket(raw, "api.test", proxyPort, true) as SSLSocket
        tls.useClientMode = true
        tls.startHandshake()
        tls.getOutputStream().write(
            "GET /secure?token=abc HTTP/1.1\r\nHost: api.test\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8)
        )
        tls.getOutputStream().flush()
        val resp = readAll(tls).toString(Charsets.UTF_8)
        check(resp.contains("200 OK") && resp.contains("{\"ok\":true}"), "TLS 终结后内层请求原样回包：$resp")
        tls.close()
        val f = waitFlow(flows) { it.host == "api.test" && it.path == "/secure" }
        check(f != null, "HTTPS 内层请求进了 Flow")
        if (f != null) {
            check(f.scheme == "https" && f.kind == MitmFlowKind.HTTPS, "Flow 是 https 类型")
            check(f.intercepted, "HTTPS 标记为拦截")
            check(f.status == 200, "HTTPS Flow 状态 200")
            check(!f.path.contains("abc"), "HTTPS Flow 路径不含 token")
        }
    }

    private fun testTunnel(proxyPort: Int, flows: MitmFlowStore) {
        val s = Socket("127.0.0.1", proxyPort)
        s.soTimeout = 5000
        s.getOutputStream().write("CONNECT other.test:443 HTTP/1.1\r\nHost: other.test:443\r\n\r\n".toByteArray(Charsets.UTF_8))
        s.getOutputStream().flush()
        val buf = ByteArray(1024)
        val n = s.getInputStream().read(buf)
        check(String(buf, 0, n, Charsets.UTF_8).contains("200"), "非 MITM CONNECT 回 200")
        s.getOutputStream().write("ping-tunnel".toByteArray(Charsets.UTF_8))
        s.getOutputStream().flush()
        val echoBuf = ByteArray(64)
        val m = s.getInputStream().read(echoBuf)
        check(String(echoBuf, 0, m, Charsets.UTF_8) == "ping-tunnel", "透传回显原样")
        s.close()
        // 注意：隧道 Flow 在连接开始时就进了 store（字节数是 0），
        // 字节数要等隧道结束（或 200ms 一次的 ticker）才补上；谓词
        // 必须等 reqBytes 补全再返回，否则第一次轮询就拿到 0 字节
        // 的未完成记录（已踩过这个坑）。
        val f = waitFlow(flows) { it.host == "other.test" && it.kind == MitmFlowKind.TUNNEL && it.reqBytes >= 11 }
        check(f != null, "透传进了 Flow")
        if (f != null) {
            check(!f.intercepted, "透传不标记拦截")
            check(f.reqBytes >= 11, "透传记了上行字节：${f.reqBytes}")
            check(f.respBytes >= 11, "透传记了下行字节：${f.respBytes}")
            check(f.rules.isEmpty(), "透传没有规则标记")
        }
    }

    private fun testRuleMarking(proxyPort: Int, flows: MitmFlowStore) {
        Socket("127.0.0.1", proxyPort).use { s ->
            s.getOutputStream().write(
                "GET http://api.test/ads?x=1 HTTP/1.1\r\nHost: api.test\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8)
            )
            s.getOutputStream().flush()
            readAll(s)
        }
        val f = waitFlow(flows) { it.host == "api.test" && it.path == "/ads" }
        check(f != null, "命中规则的请求进了 Flow")
        if (f != null) {
            check(f.rules.isNotEmpty(), "命中规则被标出来：${f.rules}")
            check(f.rules.any { it.contains("URL重写") }, "标的是 URL 重写规则")
        }
    }

    private fun testSse(proxyPort: Int, flows: MitmFlowStore) {
        Socket("127.0.0.1", proxyPort).use { s ->
            s.getOutputStream().write(
                "GET http://api.test/events HTTP/1.1\r\nHost: api.test\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8)
            )
            s.getOutputStream().flush()
            val resp = readAll(s).toString(Charsets.UTF_8)
            check(resp.contains("text/event-stream") && resp.contains("data: hi"), "SSE 响应原样回包")
        }
        val f = waitFlow(flows) { it.host == "api.test" && it.path == "/events" }
        check(f != null && f.kind == MitmFlowKind.SSE, "SSE 被识别为 sse 类型")
    }

    private fun testWebSocket(proxyPort: Int, flows: MitmFlowStore) {
        val s = Socket("127.0.0.1", proxyPort)
        s.soTimeout = 5000
        s.getOutputStream().write(
            ("GET http://api.test/ws HTTP/1.1\r\nHost: api.test\r\n" +
                "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray(Charsets.UTF_8)
        )
        s.getOutputStream().flush()
        val buf = ByteArray(1024)
        val n = s.getInputStream().read(buf)
        val head = String(buf, 0, n, Charsets.UTF_8)
        check(head.contains("101"), "WebSocket 升级回 101：$head")
        s.getOutputStream().write("hello-ws".toByteArray(Charsets.UTF_8))
        s.getOutputStream().flush()
        val echoBuf = ByteArray(64)
        val m = s.getInputStream().read(echoBuf)
        check(String(echoBuf, 0, m, Charsets.UTF_8) == "hello-ws", "WebSocket 升级后双向透传")
        s.close()
        val f = waitFlow(flows) { it.host == "api.test" && it.path == "/ws" }
        check(f != null && f.kind == MitmFlowKind.WEBSOCKET, "WebSocket 被识别为 websocket 类型")
    }
}
