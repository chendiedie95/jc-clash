package com.jcclash

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * 配置云同步接 WebDAV（v2.3.5，纯逻辑；网络由 Transport 注入，JVM 单测用假的）：
 *
 * 之前配置云同步只有校验与加解密（SyncShare.validateWebdav /
 * encryptPayload / decryptPayload / looksLikeSyncJson），
 * 上传/下载没有调用方。现在接上真正的 WebDAV 客户端
 * （HttpTransport，PUT / GET + Basic 认证，只走 https）：
 * - 上传：先校验地址/账号/密码（必须是 https，防明文传密码），
 *   同步 JSON 加密后 PUT；成功后立即 GET 回来解密校验，
 *   校验不过就报错，不假装传好了；
 * - 下载：GET → 解密 → 结构校验（必须含订阅与设置两段），
 *   不通过就拒绝覆盖本地；
 * - 失败重试最多 3 次（指数退避，复用 AutoOps.retryDelayMs），
 *   每次失败都明确报原因，不静默吞掉；
 * - 同步密码不对时解密返回 null，直接报“同步密码不对”，不拿乱码覆盖。
 *
 * 密码只发给用户自己填的 WebDAV 地址（Basic 认证头只发给同一个
 * host，不跟跳转走）；同步内容本身还用同步密码再加密一层，
 * 服务器上也看不到明文订阅与设置。
 *
 * 纯 Kotlin（只用 java.net），可在 JVM 上单测。
 */
class WebdavSync private constructor() {

    /** WebDAV 网络接口（调用方注入；真机用 HttpTransport）。 */
    interface Transport {
        /** PUT 上传，返回 HTTP 状态码；网络异常时抛异常。 */
        fun put(url: String, bytes: ByteArray, user: String, password: String): Int

        /** GET 下载，成功返回内容；非 200 返回 null；网络异常时抛异常。 */
        fun get(url: String, user: String, password: String): ByteArray?
    }

    /** 真实的 WebDAV 传输（HttpURLConnection，Basic 认证，只走 https）。 */
    class HttpTransport : Transport {
        override fun put(url: String, bytes: ByteArray, user: String, password: String): Int {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection)
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.instanceFollowRedirects = false
                conn.requestMethod = "PUT"
                conn.doOutput = true
                conn.setRequestProperty("Authorization", basicAuthHeader(user, password))
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("User-Agent", "JCGo/2.3.5")
                conn.outputStream.use { out: OutputStream -> out.write(bytes) }
                return conn.responseCode
            } finally {
                conn?.disconnect()
            }
        }

        override fun get(url: String, user: String, password: String): ByteArray? {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection)
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.instanceFollowRedirects = false
                conn.requestMethod = "GET"
                conn.setRequestProperty("Authorization", basicAuthHeader(user, password))
                conn.setRequestProperty("User-Agent", "JCGo/2.3.5")
                if (conn.responseCode != 200) return null
                val out = ByteArrayOutputStream()
                conn.inputStream.use { ins: InputStream -> ins.copyTo(out) }
                return out.toByteArray()
            } finally {
                conn?.disconnect()
            }
        }
    }

    /** 一次同步的结果。 */
    class Result(
        /** 成功与否。 */
        @JvmField val ok: Boolean,
        /** 中文说明。 */
        @JvmField val message: String,
        /** 下载成功时的同步 JSON（上传时为 null）。 */
        @JvmField val json: String?
    )

    companion object {
        /** 上传 / 下载失败最多试几次（含第一次）。 */
        const val MAX_ATTEMPTS = 3

        /** Basic 认证头（只发给用户自己填的 WebDAV 地址）。 */
        @JvmStatic
        fun basicAuthHeader(user: String, password: String): String {
            val raw = user + ":" + password
            return "Basic " + Base64.getEncoder()
                .encodeToString(raw.toByteArray(Charsets.UTF_8))
        }

        /**
         * 上传同步数据：先校验 → 加密 → PUT → GET 回来解密校验。
         * 失败重试最多 3 次；最后一次失败的原因写进结果里。
         */
        @JvmStatic
        fun upload(
            transport: Transport, baseUrl: String?, user: String?, password: String?,
            json: String, syncPassword: String
        ): Result {
            val errs = SyncShare.validateWebdav(baseUrl, user, password)
            if (errs.isNotEmpty()) return Result(false, errs[0], null)
            val url = SyncShare.syncUrl(baseUrl) ?: return Result(false, "请填 WebDAV 地址", null)
            if (json.isBlank()) return Result(false, "没有可同步的内容", null)
            if (!SyncShare.looksLikeSyncJson(json)) {
                return Result(false, "同步内容不完整（缺订阅或设置），已拒绝上传", null)
            }
            val encrypted = try {
                SyncShare.encryptPayload(json, syncPassword)
            } catch (e: Exception) {
                return Result(false, "加密失败：" + (e.message ?: e.toString()), null)
            }
            val bytes = encrypted.toByteArray(Charsets.UTF_8)
            var lastErr = ""
            for (attempt in 1..MAX_ATTEMPTS) {
                try {
                    val code = transport.put(url, bytes, user!!, password!!)
                    if (code == 200 || code == 201 || code == 204) {
                        // 上传后校验：GET 回来解密，能对上才算成功
                        val verify = download(transport, baseUrl, user, password, syncPassword)
                        if (verify.ok) {
                            return Result(true, "已上传到 WebDAV，并校验通过", null)
                        }
                        return Result(
                            false,
                            "上传后校验失败（云端内容对不上），请重试", null
                        )
                    }
                    lastErr = "服务器返回 HTTP " + code
                } catch (e: Exception) {
                    lastErr = e.message ?: e.toString()
                }
                if (attempt < MAX_ATTEMPTS) sleepQuietly(AutoOps.retryDelayMs(attempt))
            }
            return Result(false, "上传失败：" + lastErr, null)
        }

        /**
         * 下载同步数据：GET → 解密 → 结构校验。
         * 失败重试最多 3 次；云端没有文件（404）时明确报“云端还没有同步数据”。
         */
        @JvmStatic
        fun download(
            transport: Transport, baseUrl: String?, user: String?, password: String?,
            syncPassword: String
        ): Result {
            val errs = SyncShare.validateWebdav(baseUrl, user, password)
            if (errs.isNotEmpty()) return Result(false, errs[0], null)
            val url = SyncShare.syncUrl(baseUrl) ?: return Result(false, "请填 WebDAV 地址", null)
            var lastErr = ""
            for (attempt in 1..MAX_ATTEMPTS) {
                try {
                    val bytes = transport.get(url, user!!, password!!)
                    if (bytes == null) {
                        lastErr = "云端还没有同步数据（或服务器返回了非 200）"
                    } else {
                        val text = String(bytes, Charsets.UTF_8)
                        val plain = SyncShare.decryptPayload(text, syncPassword)
                        if (plain == null) {
                            return Result(false, "解密失败：同步密码不对？", null)
                        }
                        if (!SyncShare.looksLikeSyncJson(plain)) {
                            return Result(
                                false,
                                "云端文件不是 JCGo 的同步数据，已拒绝覆盖本地", null
                            )
                        }
                        return Result(true, "已从 WebDAV 下载，并校验通过", plain)
                    }
                } catch (e: Exception) {
                    lastErr = e.message ?: e.toString()
                }
                if (attempt < MAX_ATTEMPTS) sleepQuietly(AutoOps.retryDelayMs(attempt))
            }
            return Result(false, "下载失败：" + lastErr, null)
        }

        private fun sleepQuietly(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (ignored: InterruptedException) {
            }
        }
    }
}
