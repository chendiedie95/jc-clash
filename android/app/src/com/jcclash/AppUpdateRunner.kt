package com.jcclash

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.app.PendingIntent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用内自动更新的联网与安装部分（后台线程跑，回调在后台线程，
 * 调用方自己 post 回主线程）。
 *
 * 检查流程：/releases/latest 跳转拿最新 tag → 与本机 versionName
 * 比对 → 有新版才提示。Wi-Fi 且非计费网络时自动把 APK 下好
 * （不弹下载确认），下好验过签才弹横幅让用户点安装；流量下先问。
 * 下载流程：先走 jsDelivr
 * （cdn.jsdelivr.net/gh/chendiedie95/jc-clash-releases@<tag>/…，
 * 国内直连最快），失败回落自己域名 https://jian.loc.cc/jc-clash-release.apk
 * （Cloudflare Pages），再失败回落 GitHub；下 APK 到缓存 → 验签名
 * （新 APK 的签名证书必须与本机已装 App 一致，不一致删掉、拒绝安装；
 * v2.3.6 起验签与版本号校验都在每个下载源内做：任一源下载失败、
 * 签名对不上、版本号对不上都记一条原因、换下一个源，只有全部源都
 * 失败才取消更新）→ 走系统安装器发起安装，弹安装确认框由用户点确认
 * （绝不静默安装）。下载过程通过 onProgress 回调报进度（已下字节数、
 * 总字节数），调用方拿它在横幅上显示百分比和 MB 数。
 * 安装前再验一次签名与版本号（下载和安装之间文件可能被动过）。
 * 未安装未知应用权限时（Android 8+ 的“允许安装未知应用”没开），
 * 发起安装会返回 NEED_UNKNOWN_SOURCES，调用方弹对话框让用户去
 * 系统设置里开，绝不绕过。
 *
 * 下载约 20MB，界面会提醒用 Wi-Fi。
 */
class AppUpdateRunner private constructor() {
    /** status：latest（已是最新）/ new（有新版）/ error。 */
    class CheckResult(
        val status: String,
        val tag: String?,
        val error: String?
    )

    companion object {
        /** 需要用户去系统设置开“允许安装未知应用”时返回这个标记。 */
        const val NEED_UNKNOWN_SOURCES = "NEED_UNKNOWN_SOURCES"

        private const val CONNECT_TIMEOUT = 10_000
        private const val READ_TIMEOUT = 120_000
        private const val MAX_REDIRECTS = 5

        /** 启动时检查一次：有新版就回调 status=new。 */
        @JvmStatic
        fun check(context: Context, onResult: (CheckResult) -> Unit) {
            Thread {
                try {
                    NetGuard.check("github.com")
                    NetGuard.record(
                        context.filesDir, "应用更新", "github.com", "检查新版"
                    )
                    val tag = fetchLatestTag()
                    if (tag == null) {
                        onResult(
                            CheckResult("error", null, "没拿到最新版本号")
                        )
                        return@Thread
                    }
                    val current = installedVersionName(context)
                        ?: AppUpdate.CURRENT_VERSION
                    if (!AppUpdate.isNewer(tag, current)) {
                        onResult(CheckResult("latest", tag, null))
                        return@Thread
                    }
                    onResult(CheckResult("new", tag, null))
                } catch (e: NetGuard.BlockedException) {
                    onResult(
                        CheckResult("error", null, "应用更新地址不在白名单")
                    )
                } catch (e: Exception) {
                    onResult(
                        CheckResult("error", null, e.message ?: "检查失败")
                    )
                }
            }.start()
        }

        /**
         * 当前是不是 Wi-Fi 且非计费网络（是才自动下载更新）。
         * 计费 Wi-Fi（手机热点那种）不算，流量更不算。
         */
        @JvmStatic
        fun isWifiUnmetered(context: Context): Boolean {
            return try {
                val cm = context.getSystemService(
                    Context.CONNECTIVITY_SERVICE
                ) as ConnectivityManager
                val net = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return false
                }
                !cm.isActiveNetworkMetered
            } catch (e: Exception) {
                false
            }
        }

        /**
         * 只下载并验签，不安装（Wi-Fi 自动下载用）。
         * onResult(true, "ok") 表示已下好且签名一致；失败时删掉文件，
         * onResult(false, 原因)，调用方拿原因去弹横幅，不静默失败。
         * onProgress（可空）：下载进度回调（已下字节数，总字节数；
         * 总字节数 -1 表示服务器没给总大小），回调在后台线程，
         * 调用方自己 post 回主线程。
         */
        @JvmStatic
        fun downloadOnly(
            context: Context,
            tag: String,
            onProgress: ((Long, Long) -> Unit)? = null,
            onResult: (Boolean, String) -> Unit
        ) {
            Thread {
                val apkFile = File(context.cacheDir, AppUpdate.APK_FILE)
                try {
                    NetGuard.check(AppUpdate.JSDELIVR_HOST)
                    NetGuard.check(AppUpdate.OWN_HOST)
                    NetGuard.check("github.com")
                    NetGuard.check("release-assets.githubusercontent.com")
                    NetGuard.record(
                        context.filesDir, "应用更新", AppUpdate.JSDELIVR_HOST,
                        "下载 ${AppUpdate.APK_NAME}（$tag），先走 jsDelivr、失败回落自己域名、GitHub"
                    )
                    // v2.3.6：验签与版本号校验在每个下载源内做——任一源
                    // 下载失败、签名对不上、版本号对不上都记原因换下一个源，
                    // 只有全部源都失败才取消更新。
                    downloadApkWithFallback(tag, apkFile, onProgress) { file ->
                        if (!file.exists() || file.length() == 0L) {
                            throw Exception("下载的 APK 是空的，已丢弃")
                        }
                        // 验签名：新 APK 的证书必须与已装 App 一致
                        val installed = installedCerts(context)
                        val downloaded = apkCerts(context, file)
                        if (!AppUpdate.signaturesMatch(installed, downloaded)) {
                            throw Exception("下载的 APK 签名与已装 App 不一致，已拒绝安装")
                        }
                        // 验版本号：APK 里嵌的 versionName 必须与要升的 tag
                        // 对得上，缓存里的旧包在这里被拦下、换下一个源
                        val apkVersion = apkVersionName(context, file)
                        if (!AppUpdate.isSameVersion(apkVersion ?: "", tag)) {
                            throw Exception(
                                "下载的 APK 版本是 ${apkVersion ?: "未知"}，" +
                                    "与要升的 $tag 对不上（疑似缓存里的旧包），已拒绝安装"
                            )
                        }
                    }
                    onResult(true, "ok")
                } catch (e: NetGuard.BlockedException) {
                    apkFile.delete()
                    onResult(false, "应用更新地址不在白名单，已拦截")
                } catch (e: Exception) {
                    apkFile.delete()
                    onResult(false, e.message ?: "更新失败")
                }
            }.start()
        }

        /**
         * 缓存里有没有已下好且验过签的 APK（启动时用，避免重复下载）。
         * 只认文件 + 签名，版本归属由调用方拿 prefs 里的
         * app_update_downloaded_tag 对。
         */
        @JvmStatic
        fun isCachedApkReady(context: Context): Boolean {
            val apkFile = File(context.cacheDir, AppUpdate.APK_FILE)
            if (!apkFile.exists() || apkFile.length() == 0L) return false
            val installed = installedCerts(context)
            val downloaded = apkCerts(context, apkFile)
            return AppUpdate.signaturesMatch(installed, downloaded)
        }

        /**
         * 安装缓存里已下好的 APK。安装前再验一次签名与版本号（下载和安装
         * 之间文件可能被动过），验不过删掉、拒绝安装。
         * onResult(true/false, 提示文字)：true 表示已发起系统安装；
         * 收到 NEED_UNKNOWN_SOURCES 表示要先去系统设置开权限。
         */
        @JvmStatic
        fun installCachedApk(
            context: Context,
            tag: String,
            onResult: (Boolean, String) -> Unit
        ) {
            Thread {
                val apkFile = File(context.cacheDir, AppUpdate.APK_FILE)
                try {
                    if (!apkFile.exists() || apkFile.length() == 0L) {
                        onResult(false, "已下载的安装包找不到了，请重新下载")
                        return@Thread
                    }
                    val installed = installedCerts(context)
                    val downloaded = apkCerts(context, apkFile)
                    if (!AppUpdate.signaturesMatch(installed, downloaded)) {
                        apkFile.delete()
                        onResult(false, "安装包签名与已装 App 不一致，已拒绝安装")
                        return@Thread
                    }
                    // v2.3.6：安装前再验一次版本号，对不上要升的版不装
                    val apkVersion = apkVersionName(context, apkFile)
                    if (!AppUpdate.isSameVersion(apkVersion ?: "", tag)) {
                        apkFile.delete()
                        onResult(
                            false,
                            "安装包版本是 ${apkVersion ?: "未知"}，" +
                                "与要升的 $tag 对不上（疑似缓存里的旧包），已拒绝安装"
                        )
                        return@Thread
                    }
                    val err = installApk(context, apkFile)
                    if (err != null) {
                        if (err == NEED_UNKNOWN_SOURCES) {
                            onResult(false, NEED_UNKNOWN_SOURCES)
                        } else {
                            onResult(false, err)
                        }
                        return@Thread
                    }
                    onResult(true, "已发起安装，按系统提示确认即可")
                } catch (e: Exception) {
                    onResult(false, e.message ?: "安装失败")
                }
            }.start()
        }

        /**
         * 下载并安装指定版本。调用前须先 check() 拿到最新 tag。
         * onResult(true/false, 提示文字)：true 表示已发起系统安装；
         * 收到 NEED_UNKNOWN_SOURCES 表示要先去系统设置开权限。
         * onProgress（可空）：下载进度回调（已下字节数，总字节数）。
         */
        @JvmStatic
        fun downloadAndInstall(
            context: Context,
            tag: String,
            onProgress: ((Long, Long) -> Unit)? = null,
            onResult: (Boolean, String) -> Unit
        ) {
            downloadOnly(context, tag, onProgress) { ok, msg ->
                if (!ok) {
                    onResult(false, msg)
                    return@downloadOnly
                }
                installCachedApk(context, tag, onResult)
            }
        }

        /** GET /releases/latest（不跟跳转），从 Location 头取最新 tag。 */
        private fun fetchLatestTag(): String? {
            val url = URL(AppUpdate.latestRedirectUrl())
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = CONNECT_TIMEOUT
            conn.setRequestProperty("User-Agent", "JC-Clash")
            return try {
                conn.connect()
                val code = conn.responseCode
                if (code in 301..308) {
                    AppUpdate.tagFromLatestLocation(conn.getHeaderField("Location"))
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }

        /**
         * 下 APK：jsDelivr → 自己域名 → GitHub（纯逻辑在
         * AppUpdate.downloadWithFallback 里，可单测）。
         * v2.3.6：verify 在每个源下载成功后跑（验签、验版本号），
         * 失败抛异常 → 回落下一个源；全部源失败才报错。
         */
        private fun downloadApkWithFallback(
            tag: String,
            out: File,
            onProgress: ((Long, Long) -> Unit)?,
            verify: (File) -> Unit
        ) {
            AppUpdate.downloadWithFallback(AppUpdate.downloadSources(tag)) { url ->
                downloadFrom(url, out, onProgress)
                verify(out)
            }
        }

        /**
         * 从一个地址下 APK（手动跟跳转；GitHub release 下载会 302 到
         * release-assets.githubusercontent.com，jsDelivr 与自己域名一般直接 200）。
         * 每一跳的 host 都必须在 NetGuard 白名单里，否则拦截
         * （fail-closed）。按块读流，进度每变 1% 或 500ms 回调一次，
         * 下完再报一次终态；服务器没给 Content-Length 时 total 为 -1，
         * 调用方只显示已下多少 MB。
         */
        private fun downloadFrom(
            startUrl: String,
            out: File,
            onProgress: ((Long, Long) -> Unit)?
        ) {
            var url = URL(startUrl)
            var conn: HttpURLConnection? = null
            try {
                for (hop in 0..MAX_REDIRECTS) {
                    NetGuard.check(url.host)
                    conn = url.openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = CONNECT_TIMEOUT
                    conn.readTimeout = READ_TIMEOUT
                    conn.setRequestProperty("User-Agent", "JC-Clash")
                    val code = conn.responseCode
                    if (code == 301 || code == 302 || code == 303 ||
                        code == 307 || code == 308
                    ) {
                        val loc = conn.getHeaderField("Location")
                        conn.disconnect()
                        conn = null
                        if (loc.isNullOrEmpty()) {
                            throw Exception("下载跳转地址为空")
                        }
                        val next = URL(url, loc)
                        if (!"https".equals(next.protocol, ignoreCase = true)) {
                            throw Exception("下载跳转到了非 https 地址，已拦截")
                        }
                        url = next
                        continue
                    }
                    if (code != 200) {
                        throw Exception("下载失败，HTTP $code")
                    }
                    // contentLength 是 int（API 1 就有；APK 约 20MB 不会超）；
                    // -1 表示服务器没给总大小。
                    val total = conn.contentLength.toLong()
                    var downloaded = 0L
                    var lastReportMs = 0L
                    var lastPercent = -2
                    conn.inputStream.use { inp ->
                        FileOutputStream(out).use { o ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                o.write(buf, 0, n)
                                downloaded += n
                                val percent =
                                    AppUpdate.progressPercent(downloaded, total)
                                val now = System.currentTimeMillis()
                                if (percent != lastPercent ||
                                    now - lastReportMs >= 500
                                ) {
                                    lastPercent = percent
                                    lastReportMs = now
                                    onProgress?.invoke(downloaded, total)
                                }
                            }
                        }
                    }
                    onProgress?.invoke(downloaded, total)
                    return
                }
                throw Exception("下载跳转次数太多（超过 $MAX_REDIRECTS 次）")
            } finally {
                conn?.disconnect()
            }
        }

        /** 走系统安装器发起安装；返回 null 表示已发起，否则返回错误文字。 */
        private fun installApk(context: Context, apkFile: File): String? {
            if (Build.VERSION.SDK_INT >= 26 &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                return NEED_UNKNOWN_SOURCES
            }
            return try {
                val pi = context.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL
                )
                val sessionId = pi.createSession(params)
                val session = pi.openSession(sessionId)
                try {
                    FileInputStream(apkFile).use { inp ->
                        session.openWrite(
                            AppUpdate.APK_NAME, 0, apkFile.length()
                        ).use { out ->
                            inp.copyTo(out)
                            session.fsync(out)
                        }
                    }
                    val statusIntent = Intent(context, AppUpdateInstallReceiver::class.java)
                    statusIntent.action = AppUpdate.ACTION_INSTALL_STATUS
                    val flags = if (Build.VERSION.SDK_INT >= 31) {
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    } else {
                        PendingIntent.FLAG_UPDATE_CURRENT
                    }
                    val statusPi = PendingIntent.getBroadcast(
                        context, 0, statusIntent, flags
                    )
                    session.commit(statusPi.intentSender)
                } finally {
                    session.close()
                }
                null
            } catch (e: Exception) {
                e.message ?: "发起安装失败"
            }
        }

        /** 本机已装 App 的签名证书 SHA-256 集合。 */
        private fun installedCerts(context: Context): Set<String>? {
            return try {
                @Suppress("DEPRECATION")
                val pi = if (Build.VERSION.SDK_INT >= 28) {
                    context.packageManager.getPackageInfo(
                        context.packageName,
                        PackageManager.GET_SIGNING_CERTIFICATES
                    )
                } else {
                    context.packageManager.getPackageInfo(
                        context.packageName, PackageManager.GET_SIGNATURES
                    )
                }
                certsFromPackageInfo(pi)
            } catch (e: Exception) {
                null
            }
        }

        /** 下载的 APK 文件的签名证书 SHA-256 集合。 */
        private fun apkCerts(context: Context, apkFile: File): Set<String>? {
            return try {
                @Suppress("DEPRECATION")
                val pi = if (Build.VERSION.SDK_INT >= 28) {
                    context.packageManager.getPackageArchiveInfo(
                        apkFile.absolutePath,
                        PackageManager.GET_SIGNING_CERTIFICATES
                    )
                } else {
                    context.packageManager.getPackageArchiveInfo(
                        apkFile.absolutePath, PackageManager.GET_SIGNATURES
                    )
                } ?: return null
                certsFromPackageInfo(pi)
            } catch (e: Exception) {
                null
            }
        }

        /** 下载的 APK 文件的 versionName（读不到返回 null；v2.3.6：验版本号用）。 */
        private fun apkVersionName(context: Context, apkFile: File): String? {
            return try {
                @Suppress("DEPRECATION")
                val pi = context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath, 0
                ) ?: return null
                pi.versionName
            } catch (e: Exception) {
                null
            }
        }

        /** 从 PackageInfo 里取签名证书的 SHA-256 集合。 */
        private fun certsFromPackageInfo(pi: PackageInfo): Set<String> {
            val out = HashSet<String>()
            if (Build.VERSION.SDK_INT >= 28) {
                val si = pi.signingInfo ?: return out
                val certs = si.apkContentsSigners ?: emptyArray()
                for (s in certs) {
                    AppUpdate.certSha256(s.toByteArray())?.let { out.add(it) }
                }
            } else {
                @Suppress("DEPRECATION")
                val sigs = pi.signatures ?: return out
                for (s in sigs) {
                    AppUpdate.certSha256(s.toByteArray())?.let { out.add(it) }
                }
            }
            return out
        }

        /** 本机已装 App 的 versionName（读不到就返回 null）。 */
        private fun installedVersionName(context: Context): String? {
            return try {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(
                    context.packageName, 0
                ).versionName
            } catch (e: Exception) {
                null
            }
        }
    }
}
