package com.jcclash

import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * 节点延迟测试：走 mihomo 核心自带的外部控制接口
 * GET http://127.0.0.1:9090/proxies/{节点名}/delay?url=…&timeout=…
 * 返回 {"delay": 123}；失败返回 -1。
 *
 * 真活检测（testLiveness）：不光测一次延迟，还真走代理拉两次小数据
 * （/delay 接口本身就是经该节点拉一次 generate_204），算出平均延迟、
 * 抖动（两次的最大差值）和丢包次数——延迟低但打不开网页的算不通，
 * 抖动大、偶尔丢包的标出来。自动选择策略组仍用核心自己的 url-test
 * 延迟数据，不受这里影响。
 *
 * v2.3.1：测速不再只有 HTTP 一种。失败要分清是哪一环：
 * 控制器连不上 / 节点拉测速地址超时 / 测速地址本身不通——以前这三种
 * 全坍缩成 -1、界面只写“不通”，三台节点全不通时根本看不出病根。
 * 新增 TCP 测速（直连节点服务器 IP:端口测握手，不走代理、开关没开
 * 也能测）与测速地址预设（gstatic / Cloudflare / Apple / 自定义）。
 *
 * v2.3.3：自动模式改成 TCP 优先——TCP 协议的节点先直连服务器握手，
 * 通了就用 TCP 的数（这就是“自己到节点的延迟”，不依赖核心、更快）；
 * TCP 不通再走 HTTP 真活检测补一次；Hy2、TUIC 走 UDP，TCP 握手
 * 不适用，跳过 TCP 直接走 HTTP；两种都失败才显示“不通”。
 *
 * v2.3.3（三档测速）：测速方法按 TCP / ICMP / CONNECT 三档做——
 * CONNECT 就是原来的 HTTP（走核心 /delay 拉测速地址，全程经代理），
 * 只改界面叫法，实现不变；ICMP 调系统 ping（/system/bin/ping -c 3，
 * 取平均往返），手机没 root 发不了真 ping 时明确报“ICMP 不可用”，
 * 绝不编数字、绝不悄悄回落成 TCP；ICMP 不进自动，只手动选。
 *
 * 纯 Kotlin（不依赖 Android API），URL 拼接与 JSON 解析可在 JVM 上单测。
 * 测速只在代理运行中（核心已启动）时才有意义，调用前由界面判断。
 * （TCP 测速例外：直连服务器握手，开关没开也能测。）
 *
 * 由 DelayTester.java 迁移而来：类名、包名、公开接口不变。
 */
class DelayTester private constructor() {

    /** 真活检测结果。 */
    class Liveness(
        /** 平均延迟（毫秒），全失败为 -1。 */
        @JvmField val avgMs: Int,
        /** 抖动（成功样本的最大差值，毫秒），不足两次成功为 0。 */
        @JvmField val jitterMs: Int,
        /** 失败次数。 */
        @JvmField val fails: Int
    ) {
        /** 至少一次成功算活着。 */
        fun alive(): Boolean = avgMs >= 0

        /** 抖动大或有丢包（但还活着）时标出来。 */
        fun shaky(): Boolean = alive() && (jitterMs > JITTER_WARN_MS || fails > 0)
    }

    /** 测速用的方法：CONNECT（走核心 /delay，全程经代理，原名 HTTP）、
     * TCP（直连服务器握手）或 ICMP（系统 ping）。 */
    enum class Method { HTTP, TCP, ICMP }

    /** 测速失败的原因：界面按这个写清是哪一步失败，不只写“不通”。 */
    enum class FailReason {
        NONE,
        /** 连不上本机控制器 127.0.0.1:9090（核心没起或控制器没监听）。 */
        CONTROLLER_UNREACHABLE,
        /** 节点拉测速地址失败（超时或节点到该地址不通；直连能打开已验证）。 */
        NODE_TIMEOUT,
        /** 测速地址本身不通（直连也打不开）。 */
        TEST_URL_UNREACHABLE,
        /** TCP 握手连不上节点服务器。 */
        TCP_UNREACHABLE,
        /** ICMP 不可用（没 ping 命令、没权限、超时都没回包）。 */
        ICMP_UNAVAILABLE,
        /** 其他失败。 */
        UNKNOWN
    }

    /** 一次测速结果：毫秒数（失败为 -1）+ 方法 + 失败原因。 */
    class DelayResult(
        @JvmField val ms: Int,
        @JvmField val method: Method,
        @JvmField val reason: FailReason,
        /** 附加说明（如自动模式下 TCP 也失败了），显示时跟在原因后面。 */
        @JvmField val extra: String = "",
        /** v2.3.4：这次结果是不是重测后拿到的（超时重测一次）。 */
        @JvmField val retried: Boolean = false
    ) {
        fun ok(): Boolean = ms >= 0

        /** 界面显示：成功 “123ms · TCP”，失败 “不通 · 控制器连不上”。 */
        fun displayText(): String {
            if (ok()) {
                return "$ms" + "ms · " + methodLabel(method) +
                    if (retried) "（重测后通）" else ""
            }
            return "不通 · " + reasonText(reason) + extra
        }
    }

    /** 真活检测的详细结果：平均延迟、抖动、丢包 + 代表性的一次测速结果。 */
    class LivenessDetail(
        @JvmField val avgMs: Int,
        @JvmField val jitterMs: Int,
        @JvmField val fails: Int,
        @JvmField val result: DelayResult
    )

    /** 测速方式设置：自动（TCP 优先，不通补 CONNECT）/ CONNECT / TCP / ICMP。
     * （内部仍叫 HTTP：存的 prefs 值 "http" 与 Method.HTTP 都不动，
     * 只改界面上给用户看的叫法。） */
    enum class Mode { AUTO, HTTP, TCP, ICMP }

    companion object {
        @JvmField
        val CONTROLLER_BASE = "http://127.0.0.1:" + ConfigGen.CONTROLLER_PORT
        @JvmField
        val DEFAULT_TEST_URL = ConfigGen.DELAY_TEST_URL
        /** 单次 HTTP 测速超时：4 秒对慢节点太短，放宽到 8 秒。 */
        const val DEFAULT_TIMEOUT_MS = 8000

        /** 真活检测采样次数（2 次就能看出抖动和丢包）。 */
        const val LIVENESS_SAMPLES = 2

        /** 真活检测单次超时（比单测短，死节点不用等太久）。 */
        const val LIVENESS_TIMEOUT_MS = 8000

        /** 抖动超过这个值标“抖动大”。 */
        const val JITTER_WARN_MS = 150

        /** 控制器连通性探测超时（本机接口，2 秒够了）。 */
        const val CONTROLLER_PROBE_TIMEOUT_MS = 2000

        /** 直连测速地址的验证超时（国内直连 gstatic 常被屏蔽，等太久没意义）。 */
        const val DIRECT_CHECK_TIMEOUT_MS = 3000

        /** TCP 握手超时。 */
        const val TCP_TIMEOUT_MS = 3000

        /** ICMP 测速整轮超时（ping -c 3，每包最多等 3 秒）。 */
        const val ICMP_TIMEOUT_MS = 12000

        /** 系统 ping 的路径（Android 上一般是 /system/bin/ping）。 */
        @JvmField
        val PING_PATH = "/system/bin/ping"

        /** 测速地址预设（存在 prefs 的 delay_url_preset 里）。 */
        const val URL_PRESET_GSTATIC = "gstatic"
        const val URL_PRESET_CLOUDFLARE = "cloudflare"
        const val URL_PRESET_APPLE = "apple"
        const val URL_PRESET_CUSTOM = "custom"

        @JvmField
        val TEST_URL_GSTATIC = "https://www.gstatic.com/generate_204"
        @JvmField
        val TEST_URL_CLOUDFLARE = "https://cp.cloudflare.com/generate_204"
        @JvmField
        val TEST_URL_APPLE = "https://captive.apple.com/hotspot-detect.html"

        /** 测速方式存在 prefs 的 delay_mode 里（auto/http/tcp/icmp）。 */
        const val MODE_AUTO = "auto"
        const val MODE_HTTP = "http"
        const val MODE_TCP = "tcp"
        const val MODE_ICMP = "icmp"

        /** 测速设置的 prefs 键。 */
        const val PREF_DELAY_MODE = "delay_mode"
        const val PREF_DELAY_URL_PRESET = "delay_url_preset"
        const val PREF_DELAY_URL_CUSTOM = "delay_url_custom"

        /** 失败原因说成人话（界面直接用，短一点，节点行放得下）。 */
        @JvmStatic
        fun reasonText(reason: FailReason): String = when (reason) {
            FailReason.CONTROLLER_UNREACHABLE -> "控制器连不上"
            FailReason.NODE_TIMEOUT -> "节点拉测速地址超时"
            FailReason.TEST_URL_UNREACHABLE -> "测速地址不通"
            FailReason.TCP_UNREACHABLE -> "TCP 连不上"
            FailReason.ICMP_UNAVAILABLE -> "ICMP 不可用"
            else -> "测速失败"
        }

        /** 测速方法的显示名：HTTP 在界面上叫 CONNECT（实现不变）。 */
        @JvmStatic
        fun methodLabel(method: Method): String = when (method) {
            Method.TCP -> "TCP"
            Method.ICMP -> "ICMP"
            else -> "CONNECT"
        }

        /** 测速方式的显示名。 */
        @JvmStatic
        fun modeLabel(mode: Mode): String = when (mode) {
            Mode.HTTP -> "CONNECT"
            Mode.TCP -> "TCP"
            Mode.ICMP -> "ICMP"
            else -> "自动"
        }

        /** prefs 里的字符串转测速方式：认不出的一律按自动。 */
        @JvmStatic
        fun parseMode(raw: String?): Mode = when (raw?.lowercase()?.trim()) {
            MODE_HTTP -> Mode.HTTP
            MODE_TCP -> Mode.TCP
            MODE_ICMP -> Mode.ICMP
            else -> Mode.AUTO
        }

        /** 测速地址预设的显示名。 */
        @JvmStatic
        fun presetLabel(preset: String?): String = when (preset) {
            URL_PRESET_CLOUDFLARE -> "Cloudflare"
            URL_PRESET_APPLE -> "Apple"
            URL_PRESET_CUSTOM -> "自定义"
            else -> "gstatic"
        }

        /**
         * 按预设 + 自定义输入算出真正用的测速地址：
         * 自定义只认 http(s) 开头的输入，乱填就回落到默认地址。
         */
        @JvmStatic
        fun resolveTestUrl(preset: String?, custom: String?): String {
            if (preset == URL_PRESET_CUSTOM) {
                val c = custom?.trim() ?: ""
                if (c.startsWith("http://") || c.startsWith("https://")) return c
                return TEST_URL_GSTATIC
            }
            return when (preset) {
                URL_PRESET_CLOUDFLARE -> TEST_URL_CLOUDFLARE
                URL_PRESET_APPLE -> TEST_URL_APPLE
                else -> TEST_URL_GSTATIC
            }
        }

        /**
         * TCP 测速对这个协议有没有意义：Hy2、TUIC 走 UDP，服务器端口
         * 不接受 TCP 握手，测了也白测，自动模式里不补 TCP。
         */
        @JvmStatic
        fun tcpApplies(proto: String?): Boolean {
            return when (proto?.lowercase()?.trim()) {
                "hysteria2", "tuic" -> false
                else -> true
            }
        }

        /** 从订阅的节点 map 里取服务器地址和端口；取不到返回 null。 */
        @JvmStatic
        fun serverPortFor(proxy: Map<String, Any?>?): Pair<String, Int>? {
            if (proxy == null) return null
            val server = proxy["server"]?.toString()?.trim() ?: return null
            if (server.isEmpty()) return null
            val port = proxy["port"]?.toString()?.toIntOrNull() ?: return null
            if (port < 1 || port > 65535) return null
            return Pair(server, port)
        }

        /**
         * 自动模式的合并：HTTP 通了就用 HTTP；HTTP 不通、TCP 通了就用 TCP；
         * 两种都失败才算不通，原因写 HTTP 那边的（主因），后面补一句
         * TCP 也失败了。tcp 为 null 表示这个协议不适用 TCP（没补测）。
         */
        @JvmStatic
        fun combineAuto(http: DelayResult, tcp: DelayResult?): DelayResult {
            if (http.ok()) return http
            if (tcp != null && tcp.ok()) return tcp
            if (tcp != null) {
                return DelayResult(-1, Method.HTTP, http.reason, "；TCP 也连不上")
            }
            return http
        }

        /**
         * 自动模式的结果合并（带抖动/丢包数）：HTTP 通了保留 HTTP 的
         * 抖动与丢包；HTTP 不通、TCP 通了就用 TCP，且抖动/丢包清零——
         * TCP 握手成功证明服务器端口通，不能再按 HTTP 的失败次数
         * 标“丢包”（v2.3.1 的 bug：TCP 通了还显示“123ms · TCP · 丢包”）；
         * 两种都失败保留 HTTP 的抖动与丢包。
         * （HTTP 优先的旧合并；v2.3.3 起自动模式改用下面的
         * mergeAutoTcpFirst，TCP 优先。这个函数留着，单测还在用。）
         */
        @JvmStatic
        fun mergeAutoMeasure(
            live: LivenessDetail, tcp: DelayResult?
        ): Triple<DelayResult, Int, Int> {
            if (tcp != null && tcp.ok()) {
                return Triple(tcp, 0, 0)
            }
            return Triple(combineAuto(live.result, tcp), live.jitterMs, live.fails)
        }

        /**
         * 自动模式的结果合并（TCP 优先，v2.3.3）：TCP 通了直接用 TCP
         * 的数，抖动/丢包清零（TCP 握手成功证明服务器端口通，不能再
         * 按 HTTP 的失败次数标“丢包”）；TCP 不通再看 HTTP 真活检测，
         * HTTP 通了用 HTTP 的结果、保留它的抖动与丢包；两种都失败
         * 算不通，原因写 HTTP 那边的（控制器/节点超时分得清），后面
         * 补一句 TCP 也连不上；Hy2、TUIC 没跑 TCP（tcp 为 null），
         * 直接用 HTTP 的结果、不提 TCP。
         */
        @JvmStatic
        fun mergeAutoTcpFirst(
            tcp: DelayResult?, live: LivenessDetail?
        ): Triple<DelayResult, Int, Int> {
            if (tcp != null && tcp.ok()) {
                return Triple(tcp, 0, 0)
            }
            if (live != null && live.result.ok()) {
                return Triple(live.result, live.jitterMs, live.fails)
            }
            if (live != null) {
                if (tcp == null) {
                    // 没跑 TCP（Hy2、TUIC）：HTTP 的结果原样返回
                    return Triple(live.result, live.jitterMs, live.fails)
                }
                val extra = live.result.extra + "；TCP 也连不上"
                return Triple(
                    DelayResult(-1, Method.HTTP, live.result.reason, extra),
                    live.jitterMs, live.fails
                )
            }
            return Triple(
                tcp ?: DelayResult(-1, Method.TCP, FailReason.TCP_UNREACHABLE),
                0, if (tcp != null) 1 else 0
            )
        }

        /** 本机控制器通不通（Socket 直连 127.0.0.1:端口，纯函数，可单测）。 */
        @JvmStatic
        fun isControllerReachable(port: Int, timeoutMs: Int): Boolean {
            var sock: Socket? = null
            try {
                sock = Socket()
                sock.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                return true
            } catch (ignored: Exception) {
                return false
            } finally {
                try {
                    sock?.close()
                } catch (ignored: Exception) {
                }
            }
        }

        /**
         * 直连一次测速地址（不走代理）：能拿到 HTTP 响应就算通。
         * 用来分清“节点拉不到”还是“地址本身不通”。
         */
        @JvmStatic
        fun checkTestUrlDirect(testUrl: String, timeoutMs: Int): Boolean {
            var conn: HttpURLConnection? = null
            try {
                val url = URL(testUrl)
                conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = false
                val code = conn.responseCode
                return code in 200..399
            } catch (ignored: Exception) {
                return false
            } finally {
                conn?.disconnect()
            }
        }

        private val DELAY_PATTERN = Pattern.compile("\"delay\"\\s*:\\s*(\\d+)")

        /** 拼出测延迟的接口地址（节点名按 URL 编码）。 */
        @JvmStatic
        @Throws(Exception::class)
        fun delayUrl(proxyName: String, testUrl: String, timeoutMs: Int): String {
            return delayUrl(proxyName, testUrl, timeoutMs, ConfigGen.CONTROLLER_PORT)
        }

        /**
         * 拼出测延迟的接口地址（节点名按 URL 编码，端口由调用方传；
         * 2b：`MihomoCore` 走 `controllerPort`，不再写死 9090）。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun delayUrl(proxyName: String, testUrl: String, timeoutMs: Int, port: Int): String {
            return "http://127.0.0.1:" + port + "/proxies/" +
                URLEncoder.encode(proxyName, StandardCharsets.UTF_8.name()) +
                "/delay?url=" + URLEncoder.encode(testUrl, StandardCharsets.UTF_8.name()) +
                "&timeout=" + timeoutMs
        }

        /** 从 {"delay": 123} 里取毫秒数；取不到返回 -1。 */
        @JvmStatic
        fun parseDelayJson(json: String?): Int {
            if (json == null) return -1
            val m = DELAY_PATTERN.matcher(json)
            if (!m.find()) return -1
            return try {
                val delay = m.group(1).toInt()
                if (delay > 0) delay else -1
            } catch (e: NumberFormatException) {
                -1
            }
        }

        /**
         * 测一个节点的延迟（毫秒）。核心没启动、节点不存在、超时都返回 -1。
         * 阻塞调用，只能在后台线程里用。
         */
        @JvmStatic
        fun testDelay(proxyName: String): Int {
            return testDelay(proxyName, DEFAULT_TEST_URL, DEFAULT_TIMEOUT_MS)
        }

        /** 从多次采样算真活结果：平均延迟、抖动、失败次数（纯函数，可单测）。 */
        @JvmStatic
        fun computeLiveness(samples: IntArray?): Liveness {
            if (samples == null || samples.isEmpty()) {
                return Liveness(-1, 0, 0)
            }
            var fails = 0
            var sum = 0
            var ok = 0
            var min = Int.MAX_VALUE
            var max = Int.MIN_VALUE
            for (s in samples) {
                if (s < 0) {
                    fails++
                } else {
                    ok++
                    sum += s
                    if (s < min) min = s
                    if (s > max) max = s
                }
            }
            if (ok == 0) return Liveness(-1, 0, fails)
            return Liveness(sum / ok, if (ok > 1) max - min else 0, fails)
        }

        /**
         * 真活检测：对一个节点拉两次小数据，返回平均延迟、抖动、丢包。
         * 阻塞调用，只能在后台线程里用；每次采样最多等 LIVENESS_TIMEOUT_MS。
         */
        @JvmStatic
        fun testLiveness(proxyName: String): Liveness {
            return testLivenessDetailed(
                proxyName, DEFAULT_TEST_URL, LIVENESS_TIMEOUT_MS
            ).let {
                Liveness(it.avgMs, it.jitterMs, it.fails)
            }
        }

        /**
         * 真活检测（详细版）：两次采样都带失败原因；全失败时代表性结果
         * 取第一次采样的原因，界面能写清是哪一步失败。
         */
        @JvmStatic
        fun testLivenessDetailed(
            proxyName: String, testUrl: String, timeoutMs: Int
        ): LivenessDetail {
            // 控制器不通就一次都不测：以前两次采样各探一次控制器，
            // 探不到时白白浪费两倍探测时间。
            if (!isControllerReachable(
                    ConfigGen.CONTROLLER_PORT, CONTROLLER_PROBE_TIMEOUT_MS
                )
            ) {
                return LivenessDetail(
                    -1, 0, LIVENESS_SAMPLES,
                    DelayResult(-1, Method.HTTP, FailReason.CONTROLLER_UNREACHABLE)
                )
            }
            val results = ArrayList<DelayResult>()
            for (i in 0 until LIVENESS_SAMPLES) {
                results.add(testDelayDetailed(proxyName, testUrl, timeoutMs))
            }
            val samples = IntArray(results.size) { results[it].ms }
            val l = computeLiveness(samples)
            // v2.3.4：两次采样全因节点拉测速地址超时失败时，再重测一次
            // 再出结果（少报“不通”）；重测通了按 1 次成功算。
            if (l.avgMs < 0 && results[0].reason == FailReason.NODE_TIMEOUT) {
                val retry = testDelayDetailed(proxyName, testUrl, timeoutMs)
                if (retry.ok()) {
                    return LivenessDetail(
                        retry.ms, 0, LIVENESS_SAMPLES - 1,
                        DelayResult(retry.ms, Method.HTTP, FailReason.NONE, "", true)
                    )
                }
            }
            val rep = if (l.avgMs >= 0) {
                DelayResult(l.avgMs, Method.HTTP, FailReason.NONE)
            } else {
                results[0]
            }
            return LivenessDetail(l.avgMs, l.jitterMs, l.fails, rep)
        }

        /**
         * TCP 测速：直连节点服务器 IP:端口测握手耗时，不走代理，
         * 开关没开也能测。只证明服务器端口通，不证明代理能用。
         * 阻塞调用，只能在后台线程里用。
         */
        @JvmStatic
        fun testTcpDelay(host: String, port: Int): DelayResult {
            return testTcpDelay(host, port, TCP_TIMEOUT_MS)
        }

        @JvmStatic
        fun testTcpDelay(host: String, port: Int, timeoutMs: Int): DelayResult {
            if (host.isEmpty() || port < 1 || port > 65535) {
                return DelayResult(-1, Method.TCP, FailReason.TCP_UNREACHABLE)
            }
            var sock: Socket? = null
            try {
                val start = System.nanoTime()
                sock = Socket()
                sock.connect(InetSocketAddress(host, port), timeoutMs)
                val ms = ((System.nanoTime() - start) / 1_000_000).toInt()
                return DelayResult(if (ms < 0) 0 else ms, Method.TCP, FailReason.NONE)
            } catch (ignored: Exception) {
                return DelayResult(-1, Method.TCP, FailReason.TCP_UNREACHABLE)
            } finally {
                try {
                    sock?.close()
                } catch (ignored: Exception) {
                }
            }
        }

        /**
         * 从 ping 的输出里取平均往返（毫秒，四舍五入）：
         * Linux 的 "rtt min/avg/max/mdev = …" 与 BSD 的
         * "round-trip min/avg/max/stddev = …" 都认；取不到返回 -1。
         * 纯函数，可单测。
         */
        @JvmStatic
        fun parsePingAvg(output: String?): Int {
            if (output.isNullOrBlank()) return -1
            for (line in output.lines()) {
                val t = line.trim()
                if (!t.contains("min/avg/max")) continue
                val eq = t.substringAfter("=", "")
                val parts = eq.trim().split("/")
                if (parts.size < 2) continue
                val avg = parts[1].trim().removeSuffix("ms").trim().toDoubleOrNull()
                if (avg != null && avg >= 0) return Math.round(avg).toInt()
            }
            return -1
        }

        /**
         * ICMP 测速：调系统 ping（-c 3，每包最多等 3 秒），取平均往返。
         * 手机没 root 发不了真 ping 时（没 ping 命令、没权限、超时都没
         * 回包），一律明确报 ICMP 不可用，绝不编数字、绝不悄悄回落成
         * TCP——显示的方法必须是真实用的方法。
         * 阻塞调用，只能在后台线程里用。pingPath 只给单测注入假 ping 用。
         */
        @JvmStatic
        fun testIcmpDelay(host: String): DelayResult {
            return testIcmpDelay(host, ICMP_TIMEOUT_MS, PING_PATH)
        }

        @JvmStatic
        fun testIcmpDelay(host: String, timeoutMs: Int, pingPath: String): DelayResult {
            val h = host.trim()
            if (h.isEmpty()) {
                return DelayResult(
                    -1, Method.ICMP, FailReason.ICMP_UNAVAILABLE,
                    "（没拿到节点服务器地址）"
                )
            }
            val proc = try {
                ProcessBuilder(pingPath, "-c", "3", "-W", "3", h)
                    .redirectErrorStream(true)
                    .start()
            } catch (e: Exception) {
                return DelayResult(
                    -1, Method.ICMP, FailReason.ICMP_UNAVAILABLE,
                    "（手机没 root 发不了 ping）"
                )
            }
            try {
                val finished = proc.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    return DelayResult(
                        -1, Method.ICMP, FailReason.ICMP_UNAVAILABLE,
                        "（ping 超时没回包）"
                    )
                }
                val out = proc.inputStream
                    .bufferedReader(StandardCharsets.UTF_8).readText()
                val avg = parsePingAvg(out)
                if (proc.exitValue() == 0 && avg >= 0) {
                    return DelayResult(avg, Method.ICMP, FailReason.NONE)
                }
                return DelayResult(
                    -1, Method.ICMP, FailReason.ICMP_UNAVAILABLE,
                    "（ping 没回包，手机没 root 可能发不了）"
                )
            } catch (e: Exception) {
                try {
                    proc.destroyForcibly()
                } catch (ignored: Exception) {
                }
                return DelayResult(
                    -1, Method.ICMP, FailReason.ICMP_UNAVAILABLE,
                    "（手机没 root 发不了 ping）"
                )
            }
        }

        /**
         * HTTP 测速（详细版）：失败分三环——先探控制器通不通，
         * 再调 /delay；节点侧失败（408）时直连一次测速地址，
         * 分清是节点拉不到还是地址本身不通。
         * 阻塞调用，只能在后台线程里用。
         *
         * 2b 步骤②：CONNECT 部分搬进 `MihomoCore.testDelayDetailed`
         *（`Core.TestDelay` 的实现），这里只转发；TCP / ICMP /
         * 自动编排不动，仍在这里。
         */
        @JvmStatic
        fun testDelayDetailed(
            proxyName: String, testUrl: String, timeoutMs: Int
        ): DelayResult {
            return com.jcclash.core.MihomoCore.testDelayDetailed(proxyName, testUrl, timeoutMs)
        }

        @JvmStatic
        fun testDelay(proxyName: String, testUrl: String, timeoutMs: Int): Int {
            return testDelayDetailed(proxyName, testUrl, timeoutMs).ms
        }

        /**
         * v2.3.4：延迟超时自动重测一次——第一次因节点拉测速地址超时
         * （NODE_TIMEOUT）失败时，立刻再测一次再出结果，少报“不通”。
         * probe 参数只给单测注入假测速用；生产走默认的 testDelayDetailed。
         * 控制器连不上时不重测（重测也没用，还白白多等一次）。
         */
        @JvmStatic
        fun testDelayDetailedWithRetry(
            proxyName: String, testUrl: String, timeoutMs: Int,
            probe: (String, String, Int) -> DelayResult = { n, u, t ->
                testDelayDetailed(n, u, t)
            }
        ): DelayResult {
            val first = probe(proxyName, testUrl, timeoutMs)
            if (first.ok()) return first
            if (first.reason != FailReason.NODE_TIMEOUT) return first
            val second = probe(proxyName, testUrl, timeoutMs)
            return DelayResult(second.ms, second.method, second.reason, second.extra, true)
        }
    }
}
