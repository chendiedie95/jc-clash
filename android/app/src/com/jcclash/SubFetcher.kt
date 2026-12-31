package com.jcclash

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * 下载订阅文本。纯 Kotlin（不依赖 Android API），主界面与后台
 * 自动更新服务共用同一份下载逻辑。
 *
 * 防后门的两条硬规矩：
 * 1. 只走 https：不是 https:// 开头的订阅地址直接拒绝（http 明文
 *    会被中间人掉包成恶意节点）。
 * 2. 跳转只许同站：服务器 301/302 跳到别的 host 直接拦截（订阅服务
 *    借跳转把请求拐到陌生地址是常见的投毒手法）；同站 https 跳转
 *    最多跟 5 次。
 * 每次下载都记进联网记录（NetGuard），地址是用户输入的订阅地址，
 * 下载前登记进白名单。
 *
 * 认证：订阅链接里带的 `账号:密码@`（URL userinfo）会转成
 * `Authorization: Basic` 请求头发出去——HttpURLConnection 不会
 * 自己转，不发就 401。同站跳转时认证头保留（跳转目标自带 userinfo
 * 时用跳转目标的）；跨站跳转本来就被拦截，所以认证头永远只发给
 * 同一个 host，不会漏给陌生站。
 *
 * 由 SubFetcher.java 迁移而来：类名、包名、公开接口不变。
 */
class SubFetcher private constructor() {

    /** 下载结果：订阅正文 + 服务器回的 subscription-userinfo 头（可能没有）。 */
    class DownloadResult(
        @JvmField val body: String,
        @JvmField val userinfo: String?
    )

    /**
     * 给 HttpsURLConnection 用的 SSLSocketFactory 包装：建出来的
     * 每个 socket 先经 protector 保护（VpnService.protect）再返回，
     * 保护发生在 connect 之前，所以流量不进 TUN。delegate 是系统
     * 默认工厂（或单测里注入的 mock 信任工厂），TLS 行为与原来一致。
     * 纯 JVM API（java.net / javax.net.ssl），可在 JVM 上单测。
     */
    class ProtectingSSLSocketFactory(
        private val delegate: SSLSocketFactory,
        private val protector: (Socket) -> Boolean
    ) : SSLSocketFactory() {

        private fun guard(s: Socket): Socket {
            // 保护失败也不抛：照常用这个 socket，只是仍走 VPN（老行为）。
            runCatching { protector(s) }
            return s
        }

        override fun getDefaultCipherSuites(): Array<String> =
            delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> =
            delegate.supportedCipherSuites

        override fun createSocket(
            s: Socket?, host: String?, port: Int, autoClose: Boolean
        ): Socket {
            if (s != null) guard(s)
            return guard(delegate.createSocket(s, host, port, autoClose))
        }

        override fun createSocket(host: String?, port: Int): Socket =
            guard(delegate.createSocket(host, port))

        override fun createSocket(
            host: String?, port: Int, localHost: InetAddress?, localPort: Int
        ): Socket = guard(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            guard(delegate.createSocket(host, port))

        override fun createSocket(
            address: InetAddress?, port: Int,
            localAddress: InetAddress?, localPort: Int
        ): Socket = guard(delegate.createSocket(address, port, localAddress, localPort))

        override fun createSocket(): Socket = guard(delegate.createSocket())
    }

    companion object {
        const val USER_AGENT = "JCClash/2.0"

        /** 最多跟几次跳转。 */
        const val MAX_REDIRECTS = 5

        /** 联网记录写到哪里（App 启动时设为 getFilesDir()，null 表示不记）。 */
        @Volatile
        private var logDir: File? = null

        @JvmStatic
        fun setLogDir(dir: File?) {
            logDir = dir
        }

        /**
         * 订阅直连绕开 VPN 的 socket 保护钩子（2027-01-01 订阅 bypass）。
         *
         * 问题：VPN（TUN）开着时，手机全部流量都被 TUN 接管走代理，包括
         * 本 App 自己拉订阅的请求——于是订阅更新走 mihomo → VLESS 节点
         * → 订阅服务器；节点一挂订阅也拉不下来，想靠更新订阅修节点都
         * 修不了（先有鸡先有蛋）。修法：订阅连接的 socket 经
         * VpnService.protect() 保护后不走 TUN、直连订阅服务器。
         *
         * 本类是纯 Kotlin（不依赖 Android API），protect 由 Android 侧
         * 注入：MiniVpnService 在 onCreate、MainActivity 在启动时调
         * setSocketProtector { MiniVpnService.protectSocket(it) }。
         * 钩子为 null 时走老行为（不保护，订阅仍走 VPN）。保护返回
         * false 时也不让下载失败——socket 照常连，只是仍走 VPN。
         */
        @Volatile
        var socketProtector: ((Socket) -> Boolean)? = null
            private set

        @JvmStatic
        fun setSocketProtector(protector: ((Socket) -> Boolean)?) {
            socketProtector = protector
        }

        /** 跳转是否安全：只许同站 https（纯函数，可单测）。 */
        @JvmStatic
        fun isSafeRedirect(current: URL?, next: URL?): Boolean {
            if (current == null || next == null) return false
            if (!"https".equals(next.protocol, ignoreCase = true)) return false
            return next.host != null && next.host.equals(current.host, ignoreCase = true)
        }

        /** 订阅地址是不是 https:// 开头（纯函数，可单测）。 */
        @JvmStatic
        fun isHttpsUrl(urlStr: String?): Boolean {
            return urlStr != null &&
                urlStr.lowercase(java.util.Locale.US).startsWith("https://")
        }

        /**
         * 从 URL 的 userinfo 生成 Basic 认证头；没有 userinfo 返回 null
         * （纯函数，可单测）。userinfo 是 `账号:密码` 整体做 base64，
         * 密码里的冒号照原样保留；百分号转义（%XX）先解开再编码。
         */
        @JvmStatic
        fun basicAuthHeader(url: URL?): String? {
            val info = url?.userInfo ?: return null
            if (info.isEmpty()) return null
            val decoded = percentDecodeUserInfo(info)
            val bytes = decoded.toByteArray(StandardCharsets.UTF_8)
            return "Basic " + Base64.getEncoder().encodeToString(bytes)
        }

        /** 宽容的百分号解码：非法的 % 序列原样保留，不抛异常。 */
        @JvmStatic
        fun percentDecodeUserInfo(s: String): String {
            if (!s.contains('%')) return s
            val out = java.io.ByteArrayOutputStream(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 < s.length) {
                    val hi = Character.digit(s[i + 1], 16)
                    val lo = Character.digit(s[i + 2], 16)
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                out.write(c.toString().toByteArray(StandardCharsets.UTF_8))
                i++
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }

        /** 下载订阅内容（明文 YAML 或 base64），HTTP 状态非 200 抛异常。 */
        @JvmStatic
        @Throws(Exception::class)
        fun download(urlStr: String): String {
            return downloadDetailed(urlStr).body
        }

        /**
         * 下载订阅内容，顺带取服务器回的 subscription-userinfo 头
         * （"upload=..; download=..; total=..; expire=.."，标准订阅
         * 后端会发，自家订阅服务器不发——没有就返回 null，调用方
         * 显示“未提供”，不编数字）。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun downloadDetailed(urlStr: String): DownloadResult {
            return downloadDetailed(urlStr, USER_AGENT, logDir)
        }

        /**
         * 带浏览器验证 Cookie 下载（v2.4.1 浏览器导入）：有些订阅站
         * 前面挡着 Cloudflare JS 验证，用户在 WebView 里过验证后
         * 拿到的 cf_clearance 之类 cookie 存下来，之后自动刷新带上
         * 就能直接拉到订阅，不用每次都进浏览器。cookieHeader 传
         * null 就是不带（老行为不变）。
         *
         * 安全：Cookie 只发给订阅自己的 host——跳转只许同站（下面
         * 的硬规矩），所以 Cookie 头永远只发给同一个 host，不会漏
         * 给陌生站（与 Authorization 头同一条规矩）。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun downloadDetailed(urlStr: String, cookieHeader: String?): DownloadResult {
            return downloadInternal(urlStr, USER_AGENT, logDir, cookieHeader)
        }

        @JvmStatic
        @Throws(Exception::class)
        fun downloadDetailed(urlStr: String, userAgent: String, dir: File?): DownloadResult {
            return downloadInternal(urlStr, userAgent, dir, null)
        }

        @JvmStatic
        @Throws(Exception::class)
        fun download(urlStr: String, userAgent: String): String {
            return download(urlStr, userAgent, logDir)
        }

        @JvmStatic
        @Throws(Exception::class)
        fun download(urlStr: String, dir: File?): String {
            return download(urlStr, USER_AGENT, dir)
        }

        @JvmStatic
        @Throws(Exception::class)
        fun download(urlStr: String, userAgent: String, dir: File?): String {
            return downloadInternal(urlStr, userAgent, dir, null).body
        }

        private fun downloadInternal(
            urlStr: String, userAgent: String, dir: File?, cookieHeader: String?
        ): DownloadResult {
            if (!isHttpsUrl(urlStr)) {
                throw Exception("只支持 https:// 开头的订阅链接（http:// 不安全，已拒绝）")
            }
            val url0 = URL(urlStr)
            val host = url0.host
            // 用户输入的订阅地址登记进白名单（只放行这一个 host）
            NetGuard.setSubscriptionHost(host)
            var url = url0
            // 订阅链接里的账号密码：HttpURLConnection 不会自动把 URL 的
            // userinfo 转成 Basic 认证发出去，不手动设就 401。
            var authHeader = basicAuthHeader(url)
            var conn: HttpURLConnection? = null
            try {
                for (hop in 0..MAX_REDIRECTS) {
                    conn = url.openConnection() as HttpURLConnection
                    // 订阅直连绕开 VPN：钩子已注入时，给 HttpsURLConnection
                    // 换上保护型 SSLSocketFactory，建出来的 socket 先
                    // protect 再连，流量不进 TUN。只走 https，这里 conn
                    // 一定是 HttpsURLConnection；每跳都设（跳转开新连接）。
                    val protector = socketProtector
                    if (protector != null && conn is HttpsURLConnection) {
                        // delegate 取连接自己的工厂（不是 SSLSocketFactory
                        // .getDefault()）：后者是 JVM 默认，拿不到调用方
                        // 经 setDefaultSSLSocketFactory 设的工厂（单测里
                        // 的 mock 信任工厂就是这么设的），包起来会丢信任
                        // 链、握手失败。真机上两者是同一个系统默认工厂。
                        conn.sslSocketFactory = ProtectingSSLSocketFactory(
                            conn.sslSocketFactory, protector
                        )
                    }
                    conn.connectTimeout = 15000
                    conn.readTimeout = 15000
                    conn.instanceFollowRedirects = false
                    conn.setRequestProperty("User-Agent", userAgent)
                    // 浏览器验证 Cookie：只发给订阅自己的 host（跳转
                    // 只许同站，所以每跳都是同一个 host，不会漏出去）。
                    if (!cookieHeader.isNullOrBlank()) {
                        conn.setRequestProperty("Cookie", cookieHeader)
                    }
                    // 跳转目标自带 userinfo 时用它的，否则保留上一跳的
                    // （跳转只许同站，所以认证头永远只发给同一个 host）。
                    val hopAuth = basicAuthHeader(url) ?: authHeader
                    if (hopAuth != null) {
                        conn.setRequestProperty("Authorization", hopAuth)
                        authHeader = hopAuth
                    }
                    val code = conn.responseCode
                    if (code == 301 || code == 302 || code == 303 ||
                        code == 307 || code == 308
                    ) {
                        val loc = conn.getHeaderField("Location")
                        conn.disconnect()
                        conn = null
                        if (loc.isNullOrEmpty()) {
                            throw Exception("订阅服务器跳转地址为空")
                        }
                        val next = URL(url, loc)
                        if (!"https".equals(next.protocol, ignoreCase = true)) {
                            NetGuard.recordBlocked(dir, "订阅更新", next.host)
                            throw Exception("订阅跳转到了非 https 地址，已拦截")
                        }
                        if (!isSafeRedirect(url, next)) {
                            NetGuard.recordBlocked(dir, "订阅更新", next.host)
                            throw Exception("订阅跳转到了其他地址（" + next.host + "），已拦截")
                        }
                        url = next
                        continue
                    }
                    if (code != 200) {
                        NetGuard.record(dir, "订阅更新", host, "失败 HTTP $code")
                        throw Exception("订阅服务器返回 $code")
                    }
                    val sb = StringBuilder()
                    BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) sb.append(line).append('\n')
                    }
                    NetGuard.record(dir, "订阅更新", host, "成功")
                    return DownloadResult(
                        sb.toString(),
                        conn.getHeaderField("subscription-userinfo")
                    )
                }
                throw Exception("订阅跳转次数太多（超过 $MAX_REDIRECTS 次）")
            } catch (e: Exception) {
                // 已记录的失败不再重复记；其他异常记一条失败
                if (e.message?.startsWith("订阅服务器返回") == true) throw e
                if (e.message?.contains("已拦截") == true) throw e
                NetGuard.record(dir, "订阅更新", host, "失败 " + e.message)
                throw e
            } finally {
                conn?.disconnect()
            }
        }
    }
}
