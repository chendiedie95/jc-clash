package com.jcclash

import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * 一键诊断：网站连通性、流媒体解锁、当前节点下载测速。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 全部请求都走本机代理（127.0.0.1:7890 混合端口），测的是当前
 * 选中的节点。proxyHost 为 null 表示直连（测试用）。
 * 流媒体只报能测到的：按 HTTP 状态码判断，200 叫“可能已解锁”，
 * 403 叫“被屏蔽”，其余一律“测不到”，不猜。
 * 阻塞调用，只能在后台线程里用。
 *
 * 由 DiagnosisRunner.java 迁移而来：类名、包名、公开接口不变。
 * DEFAULT_* 常量与 Check 的字段加了 @JvmField：Java 调用方直接访问。
 */
class DiagnosisRunner private constructor() {

    /** 单个检查项的结果。 */
    class Check(
        /** 检查名，如 网站·Google。 */
        @JvmField val name: String,
        /** 通 / 不通 / 可能已解锁 / 被屏蔽 / 测不到。 */
        @JvmField val status: String,
        /** 补充说明，如 123ms / HTTP 403 / 8.5 MB/s。 */
        @JvmField val detail: String
    ) {
        /** 一行中文结果，供界面直接显示。 */
        fun line(): String {
            return name + "：" + status + if (detail.isEmpty()) "" else "（" + detail + "）"
        }
    }

    companion object {
        /** 默认连通性检查目标：名字 + 地址。 */
        @JvmField
        val DEFAULT_SITES: Array<Array<String>> = arrayOf(
            arrayOf("Google", "https://www.google.com/generate_204"),
            arrayOf("YouTube", "https://www.youtube.com/generate_204"),
            arrayOf("GitHub", "https://github.com"),
            arrayOf("Cloudflare", "https://www.cloudflare.com/cdn-cgi/trace"),
            arrayOf("百度", "https://www.baidu.com")
        )

        /** 默认流媒体检查目标：名字 + 地址（200 疑似解锁，403 疑似屏蔽）。 */
        @JvmField
        val DEFAULT_STREAMING: Array<Array<String>> = arrayOf(
            arrayOf("Netflix", "https://www.netflix.com/title/80018499"),
            arrayOf("Disney+", "https://www.disneyplus.com")
        )

        /** 默认下载测速地址（Cloudflare 测速，10MB）。 */
        const val DEFAULT_SPEED_URL = "https://speed.cloudflare.com/__down?bytes=10000000"
        const val SITE_TIMEOUT_MS = 8000
        const val SPEED_TIMEOUT_MS = 30000

        /** 联网记录写到哪里（App 启动时设为 getFilesDir()，null 表示不记）。 */
        @Volatile
        private var logDir: java.io.File? = null

        @JvmStatic
        fun setLogDir(dir: java.io.File?) {
            logDir = dir
        }

        /**
         * 跑完整套诊断。proxyHost 为 null 表示直连（测试用）。
         * 返回按顺序的结果行：连通性 → 流媒体 → 下载测速。
         */
        @JvmStatic
        fun runAll(proxyHost: String?, proxyPort: Int): List<Check> {
            return runAll(proxyHost, proxyPort, DEFAULT_SITES, DEFAULT_STREAMING, DEFAULT_SPEED_URL)
        }

        @JvmStatic
        fun runAll(
            proxyHost: String?, proxyPort: Int,
            sites: Array<Array<String>>, streaming: Array<Array<String>>, speedUrl: String
        ): List<Check> {
            val out = ArrayList<Check>()
            val proxy = if (proxyHost == null) null
            else Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort))
            for (s in sites) {
                out.add(checkSite(proxy, s[0], s[1]))
            }
            for (s in streaming) {
                out.add(checkStreaming(proxy, s[0], s[1]))
            }
            out.add(checkDownloadSpeed(proxy, speedUrl))
            return out
        }

        /** 连通性：200/204 算通，其余算不通，超时/异常算测不到。 */
        @JvmStatic
        fun checkSite(proxy: Proxy?, name: String, url: String): Check {
            val t0 = System.currentTimeMillis()
            var conn: HttpURLConnection? = null
            try {
                conn = openConn(proxy, url, SITE_TIMEOUT_MS)
                val code = conn.responseCode
                return mapSiteResult(name, code, System.currentTimeMillis() - t0)
            } catch (e: NetGuard.BlockedException) {
                return Check("网站·$name", "测不到", "已拦截")
            } catch (e: Exception) {
                return Check("网站·$name", "测不到", "")
            } finally {
                conn?.disconnect()
            }
        }

        /** 状态码 → 连通性结果（纯函数，可单测）。 */
        @JvmStatic
        fun mapSiteResult(name: String, code: Int, ms: Long): Check {
            if (code == 200 || code == 204) {
                return Check("网站·$name", "通", ms.toString() + "ms")
            }
            return Check("网站·$name", "不通", "HTTP $code")
        }

        /** 流媒体：200 可能已解锁，403 被屏蔽，其余测不到。 */
        @JvmStatic
        fun checkStreaming(proxy: Proxy?, name: String, url: String): Check {
            var conn: HttpURLConnection? = null
            try {
                conn = openConn(proxy, url, SITE_TIMEOUT_MS)
                conn.instanceFollowRedirects = false
                return mapStreamingResult(name, conn.responseCode)
            } catch (e: NetGuard.BlockedException) {
                return Check("流媒体·$name", "测不到", "已拦截")
            } catch (e: Exception) {
                return Check("流媒体·$name", "测不到", "")
            } finally {
                conn?.disconnect()
            }
        }

        /** 状态码 → 流媒体结果（纯函数，可单测）。 */
        @JvmStatic
        fun mapStreamingResult(name: String, code: Int): Check {
            if (code == 200) return Check("流媒体·$name", "可能已解锁", "HTTP 200")
            if (code == 403) return Check("流媒体·$name", "被屏蔽", "HTTP 403")
            return Check("流媒体·$name", "测不到", "HTTP $code")
        }

        /** 下载测速：拉一小段数据算速度，失败算测不到。 */
        @JvmStatic
        fun checkDownloadSpeed(proxy: Proxy?, url: String): Check {
            var conn: HttpURLConnection? = null
            try {
                conn = openConn(proxy, url, SPEED_TIMEOUT_MS)
                val code = conn.responseCode
                if (code != 200) return Check("下载测速", "测不到", "HTTP $code")
                val input = conn.inputStream
                val buf = ByteArray(8192)
                var total = 0L
                val t0 = System.currentTimeMillis()
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    total += n
                }
                val ms = System.currentTimeMillis() - t0
                input.close()
                if (ms <= 0 || total <= 0) return Check("下载测速", "测不到", "")
                val mbps = total / 1024.0 / 1024.0 / (ms / 1000.0)
                return Check(
                    "下载测速",
                    String.format(java.util.Locale.US, "%.1f MB/s", mbps),
                    TrafficStats.formatBytes(total)
                )
            } catch (e: NetGuard.BlockedException) {
                return Check("下载测速", "测不到", "已拦截")
            } catch (e: Exception) {
                return Check("下载测速", "测不到", "")
            } finally {
                conn?.disconnect()
            }
        }

        @Throws(Exception::class)
        private fun openConn(proxy: Proxy?, url: String, timeoutMs: Int): HttpURLConnection {
            val u = URL(url)
            // 白名单检查：诊断只许连列表里的那几个站，其他地址直接拦下
            try {
                NetGuard.check(u.host)
            } catch (e: NetGuard.BlockedException) {
                NetGuard.recordBlocked(logDir, "一键诊断", u.host)
                throw e
            }
            val conn = if (proxy == null) {
                u.openConnection() as HttpURLConnection
            } else {
                u.openConnection(proxy) as HttpURLConnection
            }
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "JCClash")
            NetGuard.record(logDir, "一键诊断", u.host, "")
            return conn
        }
    }
}
