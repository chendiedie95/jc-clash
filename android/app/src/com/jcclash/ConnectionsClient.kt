package com.jcclash

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * 本机连接记录：接核心外部控制接口的 /connections（WebSocket 实时推）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测（帧解析与快照解析是
 * 纯函数；活路 WebSocket 在沙箱里测不了——Java 连本机回环会被拦截，
 * e2e 里用 Python 客户端对真核心验证）。
 * 数据只存在内存里（Tracker + 界面列表），不写盘、不上传；代理关了
 * 界面就清空。
 *
 * WebSocket 是手写的最小实现：握手 + 文本帧 + ping/pong + 关闭帧，
 * 不引第三方库。mihomo 每秒左右推一次完整快照。
 *
 * 由 ConnectionsClient.java 迁移而来：类名、包名、公开接口不变。
 * Conn / Frame 的字段加了 @JvmField：Java 调用方直接读字段。
 */
class ConnectionsClient {

    /** 一条连接。 */
    class Conn(
        /** 核心给的连接 id（用于跨快照算速度）。 */
        @JvmField val id: String,
        /** 域名或目标地址，如 example.com / 93.184.216.34:443。 */
        @JvmField val host: String,
        /** 目标 IP:端口。 */
        @JvmField val dest: String,
        /** 命中的规则，如 GEOSITE,CN / MATCH / DIRECT。 */
        @JvmField val rule: String,
        /** 出口节点（chains 最后一个），直连/拒绝时就是 DIRECT/REJECT。 */
        @JvmField val node: String,
        /** 累计上行/下行字节。 */
        @JvmField val upload: Long,
        @JvmField val download: Long,
        /** 实时上行/下行速度（字节/秒，两次快照算出）。 */
        @JvmField val upSpeed: Long,
        @JvmField val downSpeed: Long,
        /** 连接开始时间戳（毫秒）。 */
        @JvmField val startMs: Long
    ) {
        /** 持续时间（毫秒），开始时间未知时返回 -1。 */
        fun durationMs(nowMs: Long): Long {
            if (startMs <= 0) return -1
            return maxOf(0, nowMs - startMs)
        }
    }

    interface Listener {
        fun onUpdate(conns: List<Conn>)
        fun onError(msg: String)
    }

    /** 一帧（供单测）。 */
    class Frame(
        @JvmField val fin: Boolean,
        @JvmField val opcode: Int,
        @JvmField val payload: ByteArray
    )

    /** 跟踪器：连续快照算出每条连接的实时速度。 */
    class Tracker {
        /** id → {upload, download, timeMs}。 */
        private val prev = HashMap<String, LongArray>()

        /** 用一次快照更新，返回带速度的连接列表。 */
        @Synchronized
        @Throws(Exception::class)
        fun update(json: String, nowMs: Long): List<Conn> {
            val raw = parseSnapshot(json)
            val out = ArrayList<Conn>()
            for (c in raw) {
                val p = prev[c.id]
                var up = 0L
                var down = 0L
                if (p != null && nowMs > p[2]) {
                    val dt = (nowMs - p[2]) / 1000.0
                    up = maxOf(0, ((c.upload - p[0]) / dt).toLong())
                    down = maxOf(0, ((c.download - p[1]) / dt).toLong())
                }
                prev[c.id] = longArrayOf(c.upload, c.download, nowMs)
                out.add(
                    Conn(
                        c.id, c.host, c.dest, c.rule, c.node,
                        c.upload, c.download, up, down, c.startMs
                    )
                )
            }
            // 已消失的连接清掉，避免一直占着
            prev.keys.retainAll(idsOf(raw))
            return out
        }

        @Synchronized
        fun clear() {
            prev.clear()
        }

        private fun idsOf(conns: List<Conn>): Set<String> {
            val ids = HashSet<String>()
            for (c in conns) ids.add(c.id)
            return ids
        }
    }

    @Volatile
    private var closed = false

    @Volatile
    private var socket: Socket? = null

    /**
     * 连上 /connections 并循环读快照，回调 onUpdate。阻塞调用，
     * 必须在后台线程跑；close() 可从另一线程打断。
     */
    fun connect(host: String, port: Int, tracker: Tracker, listener: Listener) {
        closed = false
        var s: Socket? = null
        try {
            s = Socket()
            s.connect(InetSocketAddress(host, port), 5000)
            s.soTimeout = 0
            socket = s
            val out = s.outputStream
            out.write(handshakeRequest(host, port, makeKey()).toByteArray(Charsets.UTF_8))
            out.flush()
            val headers = readHeaders(s.inputStream)
            if (headers == null || !headers.contains("101")) {
                listener.onError("握手失败（核心没有返回 101）")
                return
            }
            val input = s.inputStream
            val text = StringBuilder()
            while (!closed) {
                val f = readFrame(input) ?: break
                if (f.opcode == 9) {
                    sendPong(out, f.payload)
                    continue
                }
                if (f.opcode == 8) break
                if (f.opcode == 1 || f.opcode == 0) {
                    text.append(String(f.payload, Charsets.UTF_8))
                    if (f.fin) {
                        val msg = text.toString()
                        text.setLength(0)
                        try {
                            val conns = tracker.update(msg, System.currentTimeMillis())
                            listener.onUpdate(conns)
                        } catch (ignored: Exception) {
                            // 单条快照解析失败就跳过，等下一条
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (!closed) listener.onError("连接断开：" + e.message)
        } finally {
            closeQuietly(s)
            socket = null
        }
    }

    /** 从另一线程打断 connect()。 */
    fun close() {
        closed = true
        try {
            socket?.close()
        } catch (ignored: Exception) {
        }
    }

    companion object {
        // ---- 快照解析（纯函数） ----

        /**
         * 解析一次 /connections 快照 JSON，返回不带速度的连接列表。
         * chainsOut 非空时，顺手把每条连接的完整 chains（出口链）
         * 也填进去——MihomoCore.connections() 原来为此又把整份 JSON
         * 解析第二遍，连接多时白白翻倍；现在一次解析全拿到。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun parseSnapshot(
            json: String,
            chainsOut: MutableMap<String, List<String>>? = null
        ): List<Conn> {
            val out = ArrayList<Conn>()
            val root = Json.obj(Json.parse(json)) ?: return out
            val conns = Json.arr(root["connections"]) ?: return out
            for (o in conns) {
                val c = Json.obj(o) ?: continue
                val meta = Json.obj(c["metadata"])
                var host = if (meta == null) "" else Json.str(meta, "host", "")
                val destIp = if (meta == null) "" else Json.str(meta, "destinationIP", "")
                val destPort = if (meta == null) "" else Json.str(meta, "destinationPort", "")
                val dest = destIp + if (destPort.isEmpty()) "" else ":$destPort"
                if (host.isEmpty()) host = dest
                var rule = Json.str(c, "rule", "")
                val payload = Json.str(c, "rulePayload", "")
                if (payload.isNotEmpty()) rule = "$rule,$payload"
                if (rule.isEmpty()) rule = "—"
                var node = ""
                val chains = Json.arr(c["chains"])
                if (chains != null && chains.isNotEmpty()) {
                    val last = chains[chains.size - 1]
                    if (last is String) node = last
                }
                if (node.isEmpty()) node = "—"
                if (chainsOut != null) {
                    val id = Json.str(c, "id", "")
                    chainsOut[id] = chains?.mapNotNull { it as? String } ?: emptyList()
                }
                val upload = Json.num(c, "upload", 0)
                val download = Json.num(c, "download", 0)
                val startMs = parseStartMs(Json.str(c, "start", ""))
                out.add(
                    Conn(
                        Json.str(c, "id", ""), host, dest, rule, node,
                        upload, download, 0, 0, startMs
                    )
                )
            }
            return out
        }

        /** 解析 mihomo 的 start 时间（ISO 8601 UTC，带纳秒小数也行）。 */
        @JvmStatic
        fun parseStartMs(iso: String?): Long {
            if (iso.isNullOrEmpty()) return 0
            return try {
                var s = iso
                val dot = s.indexOf('.')
                if (dot >= 0) {
                    // 去掉小数部分（纳秒），保留末尾的 Z
                    val tail = if (s.endsWith("Z")) "Z" else ""
                    s = s.substring(0, dot) + tail
                }
                val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                sdf.timeZone = TimeZone.getTimeZone("UTC")
                sdf.parse(s).time
            } catch (e: Exception) {
                0
            }
        }

        // ---- WebSocket 握手与帧（纯函数部分可单测） ----

        /** 拼握手请求。 */
        @JvmStatic
        fun handshakeRequest(host: String, port: Int, key: String): String {
            return "GET /connections HTTP/1.1\r\n" +
                "Host: $host:$port\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\n" +
                "\r\n"
        }

        /** 读握手响应头（读到 \r\n\r\n 为止），失败返回 null。 */
        private fun readHeaders(input: InputStream): String? {
            try {
                val buf = ByteArrayOutputStream()
                val last = IntArray(4)
                var n = 0
                var b: Int
                while (input.read().also { b = it } != -1) {
                    buf.write(b)
                    last[n % 4] = b
                    n++
                    if (n >= 4 && last[(n - 4) % 4] == '\r'.code && last[(n - 3) % 4] == '\n'.code &&
                        last[(n - 2) % 4] == '\r'.code && last[(n - 1) % 4] == '\n'.code
                    ) {
                        break
                    }
                    if (buf.size() > 8192) return null
                }
                return buf.toString(Charsets.UTF_8.name())
            } catch (e: Exception) {
                return null
            }
        }

        /** 读一帧；对端关闭返回 null。 */
        @JvmStatic
        @Throws(Exception::class)
        fun readFrame(input: InputStream): Frame? {
            val b0 = input.read()
            if (b0 == -1) return null
            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0f
            val b1 = input.read()
            if (b1 == -1) return null
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7f).toLong()
            if (len == 126L) {
                len = (((readByte(input) and 0xff) shl 8) or (readByte(input) and 0xff)).toLong()
            } else if (len == 127L) {
                len = 0
                for (i in 0 until 8) len = (len shl 8) or (readByte(input) and 0xff).toLong()
            }
            var mask: ByteArray? = null
            if (masked) {
                mask = ByteArray(4)
                readFully(input, mask)
            }
            if (len > 64L * 1024 * 1024) throw Exception("帧太大")
            val payload = ByteArray(len.toInt())
            readFully(input, payload)
            if (masked && mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            return Frame(fin, opcode, payload)
        }

        /** 发 pong 回复（客户端帧必须掩码）。 */
        private fun sendPong(out: OutputStream, payload: ByteArray) {
            try {
                val mask = ByteArray(4)
                java.util.Random().nextBytes(mask)
                val f = ByteArrayOutputStream()
                f.write(0x8A) // FIN + pong
                if (payload.size < 126) {
                    f.write(0x80 or payload.size)
                } else if (payload.size < 65536) {
                    f.write(0x80 or 126)
                    f.write((payload.size shr 8) and 0xff)
                    f.write(payload.size and 0xff)
                } else {
                    f.write(0x80 or 127)
                    for (i in 7 downTo 0) f.write((payload.size shr (8 * i)) and 0xff)
                }
                f.write(mask)
                for (i in payload.indices) f.write(payload[i].toInt() xor mask[i % 4].toInt())
                out.write(f.toByteArray())
                out.flush()
            } catch (ignored: Exception) {
            }
        }

        @Throws(Exception::class)
        private fun readByte(input: InputStream): Int {
            val b = input.read()
            if (b == -1) throw Exception("流意外结束")
            return b
        }

        @Throws(Exception::class)
        private fun readFully(input: InputStream, buf: ByteArray) {
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n == -1) throw Exception("流意外结束")
                off += n
            }
        }

        private fun closeQuietly(s: Socket?) {
            try {
                s?.close()
            } catch (ignored: Exception) {
            }
        }

        /** 生成 Sec-WebSocket-Key（16 随机字节的 base64；手写编码，兼容低版本安卓）。 */
        private fun makeKey(): String {
            val b = ByteArray(16)
            java.util.Random().nextBytes(b)
            return base64(b)
        }

        /** 最小 base64 编码（无换行，带 = 补齐）。 */
        @JvmStatic
        fun base64(data: ByteArray): String {
            val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            val sb = StringBuilder()
            for (i in data.indices step 3) {
                val b0 = data[i].toInt() and 0xff
                val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xff else 0
                val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xff else 0
                sb.append(table[b0 shr 2])
                sb.append(table[((b0 and 0x03) shl 4) or (b1 shr 4)])
                sb.append(
                    if (i + 1 < data.size) table[((b1 and 0x0f) shl 2) or (b2 shr 6)] else '='
                )
                sb.append(if (i + 2 < data.size) table[b2 and 0x3f] else '=')
            }
            return sb.toString()
        }
    }
}
