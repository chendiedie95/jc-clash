package com.jcclash

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * MitM 本地代理（v3.0，安卓端抓包引擎）。
 *
 * 进程内跑（不另起 sidecar 进程）：监听 127.0.0.1:18089，
 * 由核心配置里的 JCGo-MITM 出站（http 类型）把 MITM 域名表内的
 * 流量引进来（见 ConfigGen 的 MITM 接线）。
 *
 * 行为（“只看不改”）：
 * - 明文 HTTP：记 Flow（元数据），规则只匹配、不改动，原样转发；
 * - CONNECT + MITM 域名：用 MitmCa 签发的叶子证书做 TLS 终结，
 *   看内层 HTTP 请求记 Flow（只记元数据），再经 SOCKS5 + TLS 发上行；
 * - CONNECT + 非 MITM 域名：原样 TCP 透传，只记域名与字节数；
 * - SSE / WebSocket：按响应头识别类型记进 Flow（WebSocket 升级后
 *   双向透传原始帧）。
 * - 全程流式转发，不缓冲正文（不做 Body 重写）；上行一律走核心
 *   SOCKS5 混合端口（127.0.0.1:7890），不直连、不环路——
 *   配置里 SRC-IP 规则保证代理自己的上行不再进 MITM 出站。
 *
 * 安全：只抓本机自己的流量；默认关闭；CA 没装、用户没确认安装时
 * 拒绝启动；关闭即停，不留后台拦截。
 *
 * 除 ServerSocket/SSLSocket 外不依赖 Android API，可在 JVM 上
 * 用回环流量单测（不要连外网真实节点测抓包）。
 */
class MitmProxyServer(
    private val ca: MitmCa.CaBundle,
    private val manager: MitmManager,
    private val engine: MitmEngine,
    private val flows: MitmFlowStore,
    private val listenPort: Int = MITM_PROXY_PORT,
    private val upstreamSocksHost: String = "127.0.0.1",
    private val upstreamSocksPort: Int = ConfigGen.MIXED_PORT,
    /** 上行 TLS 客户端工厂（只供单测注入信任测试 CA 的工厂；生产传 null，走系统根证书）。 */
    private val tlsClientFactory: SSLSocketFactory? = null
) {
    companion object {
        /** 本地 MITM 代理监听端口（与 Windows 端一致，避开 7890/9090/18080）。 */
        const val MITM_PROXY_PORT = 18089
        /** 局域网 CA 分享端口（只 serve 公开的 ca-cert.pem）。 */
        const val CA_SHARE_PORT = 18090
        /** 读头超时（毫秒）：半截请求不占着线程。 */
        const val HEAD_TIMEOUT_MS = 15_000
        /** 空闲超时（毫秒）：WebSocket 透传也靠它收尾。 */
        const val IDLE_TIMEOUT_MS = 120_000
        private const val CHUNK_BUF = 8192
    }

    @Volatile
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val tlsContexts = ConcurrentHashMap<String, SSLContext>()

    /** 是否在跑。 */
    fun isRunning(): Boolean = server != null && server?.isClosed == false

    /** 启动监听。已在跑时返回 null；失败返回错误信息。 */
    fun start(): String? {
        if (isRunning()) return null
        return try {
            MitmCa.ensureProvider()
            val ss = ServerSocket(listenPort, 50, InetAddress.getByName("127.0.0.1"))
            server = ss
            val t = Thread({ acceptLoop(ss) }, "mitm-proxy-accept")
            t.isDaemon = true
            t.start()
            acceptThread = t
            null
        } catch (e: Exception) {
            "MITM 代理启动失败：" + (e.message ?: e.toString())
        }
    }

    /** 停掉监听与全部客户端连接。 */
    fun stop() {
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        acceptThread = null
        val copy = clients.toList()
        clients.clear()
        for (s in copy) {
            try {
                s.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            try {
                val s = ss.accept()
                s.soTimeout = HEAD_TIMEOUT_MS
                clients.add(s)
                val t = Thread({ handleClient(s) }, "mitm-proxy-conn")
                t.isDaemon = true
                t.start()
            } catch (_: Exception) {
                // 服务端关了就退出循环。
                if (ss.isClosed) return
            }
        }
    }

    // ---------------- 客户端连接处理 ----------------

    private fun handleClient(sock: Socket) {
        try {
            val input = BufferedInputStream(sock.getInputStream())
            val output = BufferedOutputStream(sock.getOutputStream())
            val head = readHead(input) ?: return
            val (firstLine, headers) = head
            val parts = firstLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            if (method.equals("CONNECT", ignoreCase = true)) {
                handleConnect(sock, input, output, target, headers)
            } else {
                handlePlainHttp(sock, input, output, method, target, headers)
            }
        } catch (_: Exception) {
            // 客户端断开/超时/半截请求：安静关掉。
        } finally {
            clients.remove(sock)
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    /** 明文 HTTP（代理收到的绝对形式请求）。 */
    private fun handlePlainHttp(
        sock: Socket,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        method: String,
        target: String,
        headers: HttpHeaders
    ) {
        val start = System.currentTimeMillis()
        val url = if (target.startsWith("http://") || target.startsWith("https://")) {
            target
        } else {
            "http://" + (headers.get("Host") ?: "") + target
        }
        val host = hostOf(url)
        val flow = MitmFlowRecord(
            startedAtMs = start, method = method.uppercase(), host = host,
            path = mitmPathOf(url), scheme = "http", kind = MitmFlowKind.HTTP
        )
        val req = MitmHttpRequest(method.uppercase(), url, headers.toMutableMap(), ByteArray(0))
        flow.intercepted = manager.matchesMitm(host)
        flow.rules = engine.matchRules(req, "")
        try {
            val (upSock, upIn, upOut) = socks5Connect(host, portOf(url, 80))
            try {
                // 转发：绝对形式改回 origin-form，Host 跟 URL 走。
                val originTarget = originForm(url)
                writeRequestLine(upOut, method.uppercase(), originTarget)
                writeHeadersFiltering(upOut, headers, host)
                upOut.flush()
                val reqBytes = relayBody(input, upOut, headers, false)
                // 读响应头、回写给客户端，再流式回传正文。
                val respHead = readHead(upIn)
                if (respHead == null) {
                    flow.status = 502
                    flow.error = "上行没有返回响应头"
                    flow.durationMs = System.currentTimeMillis() - start
                    flows.add(flow)
                    writeSimpleResponse(output, 502, "上行没有返回")
                    return
                }
                val (respLine, respHeaders) = respHead
                val status = parseStatus(respLine)
                val ct = respHeaders.get("Content-Type") ?: ""
                if (flow.rules.isEmpty()) flow.rules = engine.matchRules(req, ct)
                flow.kind = mitmDetectKind("http", headers.get("Upgrade"), status, ct)
                writeLine(output, respLine)
                writeHeaders(output, respHeaders)
                output.flush()
                // WebSocket 升级成功：101 没有正文，直接双向透传原始帧。
                if (status == 101) {
                    flow.status = status
                    flow.reqBytes = reqBytes
                    flow.durationMs = System.currentTimeMillis() - start
                    flows.add(flow)
                    val (wsUp, wsDown) = pipeBidirectional(sock, input, output, upSock, upIn, upOut)
                    // 管道结束后补最终字节数（连接活着时 Flows 页只看到
                    // 101 之前记的请求字节，WS 帧字节在断开后才补全）。
                    flows.touch(flow) {
                        it.reqBytes = reqBytes + wsUp
                        it.respBytes = wsDown
                        it.durationMs = System.currentTimeMillis() - start
                    }
                    return
                }
                val respBytes = relayBody(upIn, output, respHeaders, responseHasBody(method, status))
                output.flush()
                flow.status = status
                flow.reqBytes = reqBytes
                flow.respBytes = respBytes
                flow.durationMs = System.currentTimeMillis() - start
                flows.add(flow)
            } finally {
                try {
                    upSock.close()
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            flow.status = 502
            flow.error = "上行请求失败：" + (e.message ?: e.toString())
            flow.durationMs = System.currentTimeMillis() - start
            flows.add(flow)
            try {
                writeSimpleResponse(output, 502, "上行请求失败")
            } catch (_: Exception) {
            }
        }
    }

    /** CONNECT：MITM 域名做 TLS 终结，其余原样透传。 */
    private fun handleConnect(
        sock: Socket,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        target: String,
        @Suppress("UNUSED_PARAMETER") headers: HttpHeaders
    ) {
        val start = System.currentTimeMillis()
        val host = target.substringBefore(':')
        val port = target.substringAfter(':', "443").toIntOrNull() ?: 443
        if (!manager.matchesMitm(host)) {
            tunnelTcp(sock, input, output, target, host, start)
            return
        }
        // TLS 终结：先回 200，再用叶子证书握手。
        try {
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.UTF_8))
            output.flush()
        } catch (_: Exception) {
            return
        }
        val tlsSock = try {
            wrapTlsServer(sock, host)
        } catch (e: Exception) {
            flows.add(
                MitmFlowRecord(
                    startedAtMs = start, method = "CONNECT", host = host,
                    scheme = "https", kind = MitmFlowKind.HTTPS, intercepted = true,
                    status = 0, error = "与客户端 TLS 握手失败：" + (e.message ?: e.toString()),
                    durationMs = System.currentTimeMillis() - start
                )
            )
            return
        }
        try {
            tlsSock.soTimeout = IDLE_TIMEOUT_MS
            val tlsIn = BufferedInputStream(tlsSock.inputStream)
            val tlsOut = BufferedOutputStream(tlsSock.outputStream)
            while (!tlsSock.isClosed) {
                val reqStart = System.currentTimeMillis()
                val head = readHead(tlsIn) ?: return
                val (firstLine, reqHeaders) = head
                val reqParts = firstLine.split(" ")
                if (reqParts.size < 2) return
                val method = reqParts[0]
                val target2 = reqParts[1]
                val url = "https://$host$target2"
                val flow = MitmFlowRecord(
                    startedAtMs = reqStart, method = method.uppercase(), host = host,
                    path = mitmPathOf(url), scheme = "https",
                    kind = MitmFlowKind.HTTPS, intercepted = true
                )
                val req = MitmHttpRequest(method.uppercase(), url, reqHeaders.toMutableMap(), ByteArray(0))
                flow.rules = engine.matchRules(req, "")
                try {
                    val (upSock, upIn, upOut) = socks5Connect(host, port)
                    try {
                        val tlsUp = wrapTlsClient(upSock, host)
                        try {
                            tlsUp.soTimeout = HEAD_TIMEOUT_MS
                            val upTlsOut = BufferedOutputStream(tlsUp.outputStream)
                            val upTlsIn = BufferedInputStream(tlsUp.inputStream)
                            writeRequestLine(upTlsOut, method.uppercase(), target2)
                            writeHeadersFiltering(upTlsOut, reqHeaders, host)
                            upTlsOut.flush()
                            val reqBytes = relayBody(tlsIn, upTlsOut, reqHeaders, false)
                            val respHead = readHead(upTlsIn)
                            if (respHead == null) {
                                flow.status = 502
                                flow.error = "上行没有返回响应头"
                                flow.durationMs = System.currentTimeMillis() - reqStart
                                flows.add(flow)
                                writeSimpleResponse(tlsOut, 502, "上行没有返回")
                                return
                            }
                            val (respLine, respHeaders) = respHead
                            val status = parseStatus(respLine)
                            val ct = respHeaders.get("Content-Type") ?: ""
                            flow.rules = engine.matchRules(req, ct)
                            flow.kind = mitmDetectKind("https", reqHeaders.get("Upgrade"), status, ct)
                            writeLine(tlsOut, respLine)
                            writeHeaders(tlsOut, respHeaders)
                            tlsOut.flush()
                            // WebSocket 升级成功后：双向透传原始帧。
                            if (flow.kind == MitmFlowKind.WEBSOCKET) {
                                flow.status = status
                                flow.reqBytes = reqBytes
                                flow.durationMs = System.currentTimeMillis() - reqStart
                                flows.add(flow)
                                val (wsUp, wsDown) = pipeBidirectional(tlsSock, tlsIn, tlsOut, tlsUp, upTlsIn, upTlsOut)
                                // 管道结束后补最终字节数（连接活着时只看到
                                // 101 之前记的请求字节，WS 帧字节在断开后补全）。
                                flows.touch(flow) {
                                    it.reqBytes = reqBytes + wsUp
                                    it.respBytes = wsDown
                                    it.durationMs = System.currentTimeMillis() - reqStart
                                }
                                return
                            }
                            val respBytes = relayBody(upTlsIn, tlsOut, respHeaders, responseHasBody(method, status))
                            tlsOut.flush()
                            flow.status = status
                            flow.reqBytes = reqBytes
                            flow.respBytes = respBytes
                            flow.durationMs = System.currentTimeMillis() - reqStart
                            flows.add(flow)
                            // 响应是“读到关闭”式（无长度、无分块）：上行已关，本端也关。
                            if (responseHasBody(method, status) &&
                                respHeaders.get("Content-Length") == null &&
                                !(respHeaders.get("Transfer-Encoding")?.contains("chunked", ignoreCase = true) == true)
                            ) return
                            if (reqHeaders.get("Connection")?.contains("close", ignoreCase = true) == true) return
                        } finally {
                            try {
                                tlsUp.close()
                            } catch (_: Exception) {
                            }
                        }
                    } finally {
                        try {
                            upSock.close()
                        } catch (_: Exception) {
                        }
                    }
                } catch (e: Exception) {
                    flow.status = 502
                    flow.error = "上行 TLS 请求失败：" + (e.message ?: e.toString())
                    flow.durationMs = System.currentTimeMillis() - reqStart
                    flows.add(flow)
                    try {
                        writeSimpleResponse(tlsOut, 502, "上行请求失败")
                    } catch (_: Exception) {
                    }
                    return
                }
            }
        } catch (_: Exception) {
            // 客户端断开/超时：安静关掉。
        } finally {
            try {
                tlsSock.close()
            } catch (_: Exception) {
            }
        }
    }

    /** 非 MITM 域名的 CONNECT：原样 TCP 透传，只记域名与字节数。 */
    private fun tunnelTcp(
        sock: Socket,
        input: BufferedInputStream,
        output: BufferedOutputStream,
        target: String,
        host: String,
        start: Long
    ) {
        val flow = MitmFlowRecord(
            startedAtMs = start, method = "CONNECT", host = host,
            scheme = "tunnel", kind = MitmFlowKind.TUNNEL, intercepted = false
        )
        flows.add(flow)
        val hostPort = target.substringAfter(':', "443")
        val port = hostPort.toIntOrNull() ?: 443
        val upSock = try {
            socks5Connect(host, port).first
        } catch (e: Exception) {
            flows.touch(flow) {
                it.durationMs = System.currentTimeMillis() - start
                it.error = "透传拨号失败：" + (e.message ?: e.toString())
            }
            try {
                output.write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray(Charsets.UTF_8))
                output.flush()
            } catch (_: Exception) {
            }
            return
        }
        try {
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.UTF_8))
            output.flush()
            val upIn = BufferedInputStream(upSock.getInputStream())
            val upOut = BufferedOutputStream(upSock.getOutputStream())
            val reqBytesArr = LongArray(1)
            val respBytesArr = LongArray(1)
            val t1 = Thread {
                try {
                    reqBytesArr[0] = copyStream(input, upOut)
                    upOut.flush()
                } catch (_: Exception) {
                } finally {
                    try {
                        upSock.close()
                    } catch (_: Exception) {
                    }
                }
            }
            val t2 = Thread {
                try {
                    respBytesArr[0] = copyStream(upIn, output)
                    output.flush()
                } catch (_: Exception) {
                } finally {
                    try {
                        sock.close()
                    } catch (_: Exception) {
                    }
                }
            }
            t1.isDaemon = true
            t2.isDaemon = true
            t1.start()
            t2.start()
            // 实时 ticker：长连接隧道活着时，Flows 页每 200ms 刷新一次
            // 字节数，而不是等隧道断开才补（否则测试轮询会先看到 0 字节
            // 的未完成记录）。结束时再由下面的 touch 补最终值。
            val tickStop = java.util.concurrent.atomic.AtomicBoolean(false)
            val tick = Thread {
                while (!tickStop.get()) {
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                        break
                    }
                    flows.touch(flow) {
                        it.reqBytes = reqBytesArr[0]
                        it.respBytes = respBytesArr[0]
                    }
                }
            }
            tick.isDaemon = true
            tick.start()
            t1.join()
            t2.join()
            tickStop.set(true)
            tick.join(500)
            flows.touch(flow) {
                it.reqBytes = reqBytesArr[0]
                it.respBytes = respBytesArr[0]
                it.durationMs = System.currentTimeMillis() - start
            }
        } finally {
            try {
                upSock.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * WebSocket 升级后双向透传原始帧（两端都是已缓冲的流）。
     * 一个方向结束时关掉对端 socket，否则另一方向永远等不到 EOF。
     * 返回 Pair(客户端上行字节, 上行下行字节)，调用方用它补 Flow。
     */
    private fun pipeBidirectional(
        clientSock: Socket,
        clientIn: BufferedInputStream,
        clientOut: BufferedOutputStream,
        upSock: Socket,
        upIn: BufferedInputStream,
        upOut: BufferedOutputStream
    ): Pair<Long, Long> {
        val reqBytesArr = LongArray(1)
        val respBytesArr = LongArray(1)
        val t1 = Thread {
            try {
                reqBytesArr[0] = copyStream(clientIn, upOut)
                upOut.flush()
            } catch (_: Exception) {
            } finally {
                try {
                    upSock.close()
                } catch (_: Exception) {
                }
            }
        }
        val t2 = Thread {
            try {
                respBytesArr[0] = copyStream(upIn, clientOut)
                clientOut.flush()
            } catch (_: Exception) {
            } finally {
                try {
                    clientSock.close()
                } catch (_: Exception) {
                }
            }
        }
        t1.isDaemon = true
        t2.isDaemon = true
        t1.start()
        t2.start()
        t1.join()
        t2.join()
        return Pair(reqBytesArr[0], respBytesArr[0])
    }

    // ---------------- TLS ----------------

    /** 用叶子证书把客户端连接包成 TLS 服务端（SNI 取 host）。 */
    private fun wrapTlsServer(sock: Socket, host: String): SSLSocket {
        val ctx = tlsContexts[host] ?: run {
            MitmCa.ensureProvider()
            val ks = MitmCa.issue(ca, host)
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            val kmfErr = try {
                kmf.init(ks, null)
                null
            } catch (e: Exception) {
                e
            }
            if (kmfErr != null) {
                // 某些 JDK 上 null 口令取不出私钥，改试空口令。
                kmf.init(ks, CharArray(0))
            }
            val c = SSLContext.getInstance("TLS")
            c.init(kmf.keyManagers, null, SecureRandom())
            if (tlsContexts.size > 64) tlsContexts.clear()
            tlsContexts[host] = c
            c
        }
        val tls = ctx.socketFactory.createSocket(sock, sock.inetAddress.hostAddress, sock.port, true) as SSLSocket
        tls.useClientMode = false
        tls.startHandshake()
        return tls
    }

    /** 上行 TLS 客户端（系统根证书校验，绝不跳过；SNI 跟 host 走）。 */
    private fun wrapTlsClient(sock: Socket, host: String): SSLSocket {
        // 注意：Android stub 里 SSLSocketFactory.getDefault() 声明返回
        // SocketFactory，必须显式转回 SSLSocketFactory 才能调
        // createSocket(Socket, String, int, boolean)。
        val factory = (tlsClientFactory ?: SSLSocketFactory.getDefault()) as SSLSocketFactory
        val tls = factory.createSocket(sock, host, 443, true) as SSLSocket
        tls.useClientMode = true
        val params = SSLParameters()
        params.serverNames = listOf(SNIHostName(host))
        tls.sslParameters = params
        tls.startHandshake()
        return tls
    }

    // ---------------- SOCKS5 ----------------

    /**
     * 经核心 SOCKS5 混合端口拨上行（无认证）。
     * 返回 (socket, 输入流, 输出流)。目标只传域名，由核心侧解析。
     */
    private fun socks5Connect(targetHost: String, targetPort: Int): Triple<Socket, BufferedInputStream, BufferedOutputStream> {
        val sock = Socket()
        sock.connect(java.net.InetSocketAddress(upstreamSocksHost, upstreamSocksPort), 10_000)
        sock.soTimeout = HEAD_TIMEOUT_MS
        val input = BufferedInputStream(sock.getInputStream())
        val output = BufferedOutputStream(sock.getOutputStream())
        // 握手：VER=5, NMETHODS=1, METHOD=0（无认证）。
        output.write(byteArrayOf(0x05, 0x01, 0x00))
        output.flush()
        val ver = input.read()
        val method = input.read()
        if (ver != 0x05 || method != 0x00) {
            sock.close()
            throw java.io.IOException("SOCKS5 握手失败（ver=$ver method=$method）")
        }
        // CONNECT：ATYP=3（域名）。
        val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
        val req = ByteArrayOutputStream()
        req.write(byteArrayOf(0x05, 0x01, 0x00, 0x03, hostBytes.size.toByte()))
        req.write(hostBytes)
        req.write(byteArrayOf((targetPort shr 8).toByte(), targetPort.toByte()))
        output.write(req.toByteArray())
        output.flush()
        val rVer = input.read()
        val rep = input.read()
        input.read() // RSV
        val atyp = input.read()
        if (rVer != 0x05 || rep != 0x00) {
            sock.close()
            throw java.io.IOException("SOCKS5 连接 $targetHost:$targetPort 被拒（REP=$rep）")
        }
        // 读掉 BND.ADDR + BND.PORT。
        when (atyp) {
            0x01 -> {
                input.readNBytes(4)
                input.readNBytes(2)
            }
            0x03 -> {
                val n = input.read()
                if (n > 0) input.readNBytes(n)
                input.readNBytes(2)
            }
            0x04 -> {
                input.readNBytes(16)
                input.readNBytes(2)
            }
            else -> throw java.io.IOException("SOCKS5 返回了未知的地址类型：$atyp")
        }
        return Triple(sock, input, output)
    }

    // ---------------- HTTP 读写小工具 ----------------

    /** 请求头/响应头：保序、多值，取值不区分大小写。 */
    class HttpHeaders {
        val entries = ArrayList<Pair<String, String>>()

        fun get(name: String): String? {
            for ((k, v) in entries) {
                if (k.equals(name, ignoreCase = true)) return v
            }
            return null
        }

        fun toMutableMap(): MutableMap<String, MutableList<String>> {
            val out = LinkedHashMap<String, MutableList<String>>()
            for ((k, v) in entries) out.getOrPut(k) { mutableListOf() }.add(v)
            return out
        }
    }

    /** 读一个请求/响应头块：返回 (首行, 头)。EOF 或空行失败时返回 null。 */
    private fun readHead(input: BufferedInputStream): Pair<String, HttpHeaders>? {
        val first = readLine(input) ?: return null
        if (first.isEmpty()) return null
        val headers = HttpHeaders()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx < 0) continue
            headers.entries.add(line.substring(0, idx).trim() to line.substring(idx + 1).trim())
        }
        return first to headers
    }

    /** 读一行（CRLF 或 LF 结尾，不含换行符；超长行截断到 16KB）。 */
    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var b: Int
        var prevCr = false
        while (true) {
            b = try {
                input.read()
            } catch (_: Exception) {
                return null
            }
            if (b == -1) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (b == '\n'.code) break
            if (b == '\r'.code) {
                prevCr = true
                continue
            }
            if (prevCr) {
                // 上一个 \r 后面不是 \n：把 \r 当普通字符补回。
                sb.append('\r')
                prevCr = false
            }
            sb.append(b.toChar())
            if (sb.length > 16384) break
        }
        return sb.toString()
    }

    /**
     * 按头流式转发正文（不缓冲）：
     * Content-Length → 按数抄；chunked → 按块抄（原样保留分块帧）；
     * 两者都没有时：closeDelimited=true（HTTP/1.0 式响应）读到对端
     * 关闭；false（无正文的请求，如 GET）直接返回 0，不阻塞。
     * 返回抄了的字节数。
     */
    private fun relayBody(input: BufferedInputStream, output: OutputStream, headers: HttpHeaders, closeDelimited: Boolean): Long {
        val te = headers.get("Transfer-Encoding") ?: ""
        val cl = headers.get("Content-Length")?.toLongOrNull()
        if (te.contains("chunked", ignoreCase = true)) {
            var total = 0L
            while (true) {
                val sizeLine = readLine(input) ?: break
                writeLine(output, sizeLine)
                val size = sizeLine.trim().substringBefore(';').toLongOrNull(16) ?: break
                if (size == 0L) {
                    // 尾块：继续抄 trailer 头直到空行。
                    while (true) {
                        val t = readLine(input) ?: break
                        writeLine(output, t)
                        if (t.isEmpty()) break
                    }
                    output.flush()
                    break
                }
                total += copyExact(input, output, size)
                // 块后的 CRLF。
                val crlf = ByteArray(2)
                var got = 0
                while (got < 2) {
                    val n = input.read(crlf, got, 2 - got)
                    if (n <= 0) break
                    got += n
                }
                output.write(crlf, 0, got)
                // 每块都 flush：SSE 这类长连接事件必须立刻流到客户端。
                output.flush()
            }
            output.flush()
            return total
        }
        if (cl != null) {
            if (cl <= 0) return 0
            val n = copyExact(input, output, cl)
            output.flush()
            return n
        }
        // 无长度、无分块：closeDelimited 时读到对端关闭（HTTP/1.0 式
        // 响应与 SSE 长连接）；否则没有正文（GET 这类请求），返回 0。
        if (!closeDelimited) return 0
        val n = copyStream(input, output)
        output.flush()
        return n
    }

    /** 精确抄 n 字节。 */
    private fun copyExact(input: InputStream, output: OutputStream, n: Long): Long {
        val buf = ByteArray(CHUNK_BUF)
        var left = n
        var total = 0L
        while (left > 0) {
            val want = minOf(CHUNK_BUF.toLong(), left).toInt()
            val read = input.read(buf, 0, want)
            if (read <= 0) break
            output.write(buf, 0, read)
            total += read
            left -= read
        }
        return total
    }

    /** 抄到 EOF。每次写完都 flush：管道里的数据必须立刻流过去，不能等缓冲区满。 */
    private fun copyStream(input: InputStream, output: OutputStream): Long {
        val buf = ByteArray(CHUNK_BUF)
        var total = 0L
        while (true) {
            val read = try {
                input.read(buf)
            } catch (_: Exception) {
                break
            }
            if (read <= 0) break
            output.write(buf, 0, read)
            output.flush()
            total += read
        }
        return total
    }

    private fun writeLine(output: OutputStream, line: String) {
        output.write((line + "\r\n").toByteArray(Charsets.UTF_8))
    }

    private fun writeRequestLine(output: OutputStream, method: String, target: String) {
        writeLine(output, "$method $target HTTP/1.1")
    }

    /** 写请求头：去掉 hop-by-hop 头与代理头，Host 跟 URL 走。 */
    private fun writeHeadersFiltering(output: OutputStream, headers: HttpHeaders, host: String) {
        // WebSocket 升级请求必须把 Upgrade 透传给上游，否则上游永远
        // 不回 101、只回 200（已踩过这个坑）。普通请求才过滤逐跳头
        // 并写 Connection: close。
        val isUpgrade = headers.get("Upgrade")?.contains("websocket", ignoreCase = true) == true
        val skip = mutableSetOf(
            "proxy-connection", "proxy-authorization", "connection",
            "keep-alive", "te", "trailer", "transfer-encoding",
            "proxy-authenticate"
        )
        if (!isUpgrade) skip.add("upgrade")
        var hasHost = false
        for ((k, v) in headers.entries) {
            val lk = k.lowercase()
            if (lk in skip) continue
            if (lk == "host") {
                hasHost = true
                writeLine(output, "Host: $host")
                continue
            }
            writeLine(output, "$k: $v")
        }
        if (!hasHost) writeLine(output, "Host: $host")
        if (isUpgrade) {
            writeLine(output, "Connection: Upgrade")
        } else {
            writeLine(output, "Connection: close")
        }
        writeLine(output, "")
    }

    private fun writeHeaders(output: OutputStream, headers: HttpHeaders) {
        for ((k, v) in headers.entries) {
            writeLine(output, "$k: $v")
        }
        writeLine(output, "")
    }

    private fun writeSimpleResponse(output: OutputStream, status: Int, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        writeLine(output, "HTTP/1.1 $status ${httpReason(status)}")
        writeLine(output, "Content-Type: text/plain; charset=utf-8")
        writeLine(output, "Content-Length: ${body.size}")
        writeLine(output, "Connection: close")
        writeLine(output, "")
        output.write(body)
        output.flush()
    }

    private fun httpReason(status: Int): String {
        return when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            502 -> "Bad Gateway"
            else -> ""
        }
    }

    private fun parseStatus(statusLine: String): Int {
        val parts = statusLine.split(" ")
        if (parts.size >= 2) return parts[1].toIntOrNull() ?: 0
        return 0
    }

    /** 该响应按规范有没有正文（1xx / 204 / 304 与 HEAD 响应没有正文）。 */
    private fun responseHasBody(method: String, status: Int): Boolean {
        if (method.equals("HEAD", ignoreCase = true)) return false
        if (status in 100..199) return false
        if (status == 204 || status == 304) return false
        return true
    }

    private fun hostOf(url: String): String {
        return try {
            java.net.URL(url).host ?: ""
        } catch (_: Exception) {
            url.substringBefore('/').substringBefore(':')
        }
    }

    private fun portOf(url: String, defaultPort: Int): Int {
        return try {
            val p = java.net.URL(url).port
            if (p == -1) defaultPort else p
        } catch (_: Exception) {
            defaultPort
        }
    }

    /** 绝对形式 URL → origin-form（/path?query）。 */
    private fun originForm(url: String): String {
        return try {
            val u = java.net.URL(url)
            val path = if (u.path.isNullOrEmpty()) "/" else u.path
            if (u.query != null) "$path?${u.query}" else path
        } catch (_: Exception) {
            url
        }
    }
}
