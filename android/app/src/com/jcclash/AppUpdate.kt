package com.jcclash

import java.security.MessageDigest
import java.util.Locale

/**
 * 应用内自动更新（纯逻辑；联网与安装在 AppUpdateRunner）。
 *
 * 来源：本 App 自己的 GitHub 仓库 chendiedie95/jc-clash 的 release，
 * 每版一个 JCGO.apk。检查不走 GitHub API（未登录 API
 * 限流 60 次/小时，核心更新已踩过这个坑），改走 /releases/latest
 * 的 302 跳转拿最新 tag，再下该版的 APK。
 *
 * 下载源（v2.3.1 起）：先走 jsDelivr @master
 * https://cdn.jsdelivr.net/gh/chendiedie95/jc-clash-releases@master/JCGO.apk
 * （@master 永远是最新提交的包，v2.3 时 @v2.3 标签半天没同步出来、
 * 一直 502/404，@master 反而是通的）；@master 失败再试 jsDelivr @tag，
 * 再回落自己域名 https://jian.loc.cc/JCGO.apk（Cloudflare
 * Pages，每次发版同步，和 GitHub release 是同一个文件）；再失败回落
 * GitHub 原地址。@master 和 @tag 是同一个包，验签不变。
 *
 * 安全规则（fail-closed，绝不装来路不明的包）：
 * - 下载的 APK 签名证书必须与本机已装 App 的签名证书一致，
 *   不一致直接删掉、拒绝安装；
 * - 安装走系统安装器（PackageInstaller），弹安装确认框由用户
 *   点确认，绝不静默安装；
 * - Wi-Fi 且非计费网络时自动把 APK 下好（不弹下载确认），
 *   下好验过签才在界面顶部弹横幅让用户点安装；流量/计费网络
 *   下先弹窗问要不要下载，用户点了才下。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class AppUpdate private constructor() {
    companion object {
        /** 本 App 的 GitHub 仓库。 */
        const val REPO = "chendiedie95/jc-clash"

        /** release 里的 APK 文件名（v2.5.0 起改叫 JCGO.apk）。 */
        const val APK_NAME = "JCGO.apk"

        /** 下载下来的新版 APK 在缓存里的文件名。 */
        const val APK_FILE = "app-update.apk"

        /** 当前版本（与 Manifest 的 versionName 一致）。 */
        const val CURRENT_VERSION = "2.9.0"

        /** 自己域名的 APK 直链（第二下载源；每次发版同步，和 GitHub 是同一文件）。 */
        const val OWN_APK_URL = "https://jian.loc.cc/JCGO.apk"

        /** 自己域名的 host（NetGuard 白名单里也要放行）。 */
        const val OWN_HOST = "jian.loc.cc"

        /** jsDelivr 上的 APK 仓库（公开；APK 提交进去并打与 release 相同的标签）。 */
        const val JSDELIVR_REPO = "chendiedie95/jc-clash-releases"

        /** jsDelivr 的 host（NetGuard 白名单里也要放行）。 */
        const val JSDELIVR_HOST = "cdn.jsdelivr.net"

        /** 安装状态广播（PackageInstaller 回调用）。 */
        const val ACTION_INSTALL_STATUS = "com.jcclash.ACTION_INSTALL_STATUS"

        @JvmStatic
        fun latestRedirectUrl(): String = "https://github.com/$REPO/releases/latest"

        @JvmStatic
        fun apkUrl(tag: String): String =
            "https://github.com/$REPO/releases/download/$tag/$APK_NAME"

        /**
         * jsDelivr 上的 APK 地址（首选下载源）：tag 就是 GitHub
         * release 的版本号，如 v2.2.1。
         */
        @JvmStatic
        fun jsdelivrUrl(tag: String): String =
            "https://cdn.jsdelivr.net/gh/$JSDELIVR_REPO@$tag/$APK_NAME"

        /**
         * 下载源顺序：jsDelivr @master → jsDelivr @tag → 自己域名 → GitHub（备用）。
         * GitHub 与 jsDelivr 地址带 tag（每版一个 release/标签），
         * 自己域名上的文件每次发版同步成最新版，不带 tag。
         * @master 先试：新标签同步到 jsDelivr 索引要时间（v2.3 就撞上
         * @v2.3 半天 502/404），@master 是最新提交、一般立刻能下；
         * 两个 jsDelivr 地址是同一个包，验签不变。
         */
        @JvmStatic
        fun downloadSources(tag: String): List<String> =
            listOf(jsdelivrUrl("master"), jsdelivrUrl(tag), OWN_APK_URL, apkUrl(tag))

        /** 下载源地址 → 报错里写的人话名字（jsDelivr / 自己域名 / GitHub）。 */
        @JvmStatic
        fun sourceLabel(url: String): String {
            return when {
                url.contains(JSDELIVR_HOST) -> "jsDelivr"
                url.contains(OWN_HOST) -> "自己域名"
                url.contains("github.com") -> "GitHub"
                else -> url
            }
        }

        /**
         * 按顺序试下载源：第一个成功的留下；下载失败才试下一个。
         * 全部失败时抛一个把每个源的失败原因都写明的异常。
         * NetGuard 的白名单拦截（BlockedException）不回落，直接
         * 原样抛出——白名单拦下是安全拦截，换个源再下不能解决，
         * 也不该悄悄绕过去。
         * v2.3.6：download 动作里包含下载后的校验（签名、版本号），
         * 校验失败也算这个源失败、记原因试下一个源（以前验签在下载
         * 成功之后才做，失败直接取消，不回落）。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun downloadWithFallback(
            sources: List<String>,
            download: (String) -> Unit
        ) {
            val errors = ArrayList<String>()
            for (src in sources) {
                try {
                    download(src)
                    return
                } catch (e: NetGuard.BlockedException) {
                    throw e
                } catch (e: Exception) {
                    errors.add("${sourceLabel(src)}（${e.message ?: "下载失败"}）")
                }
            }
            throw Exception("全部下载源都失败：" + errors.joinToString("；"))
        }

        /**
         * 下载进度百分比：total <= 0（服务器没给 Content-Length）
         * 时返回 -1，表示算不出百分比，只能显示已下多少。
         * downloaded 超过 total 时按 100 算。
         */
        @JvmStatic
        fun progressPercent(downloadedBytes: Long, totalBytes: Long): Int {
            if (totalBytes <= 0) return -1
            if (downloadedBytes <= 0) return 0
            val p = (downloadedBytes * 100 / totalBytes).toInt()
            return if (p > 100) 100 else p
        }

        /** 字节数 → “20.0 MB”（一位小数，MB = 1024*1024）。 */
        @JvmStatic
        fun formatMb(bytes: Long): String =
            String.format(Locale.US, "%.1f MB", bytes / 1048576.0)

        /**
         * 横幅上显示的下载进度文案：
         * 有总大小 → “45%（9.0 MB / 20.0 MB）”；
         * 没总大小 → “已下 9.0 MB”。
         */
        @JvmStatic
        fun formatProgress(downloadedBytes: Long, totalBytes: Long): String {
            val percent = progressPercent(downloadedBytes, totalBytes)
            return if (percent < 0) {
                "已下 ${formatMb(downloadedBytes)}"
            } else {
                "$percent%（${formatMb(downloadedBytes)} / ${formatMb(totalBytes)}）"
            }
        }

        /**
         * 从 /releases/latest 的跳转地址里取版本号，
         * 如 https://github.com/chendiedie95/jc-clash/releases/tag/v2.3 → v2.3。
         * App 版本号两段或三段都认（核心更新那个只认三段，这里不能复用）。
         */
        @JvmStatic
        fun tagFromLatestLocation(location: String?): String? {
            if (location == null) return null
            val m = Regex("/releases/tag/(v[0-9]+\\.[0-9]+(?:\\.[0-9]+)?(?:-[0-9A-Za-z.]+)?)")
                .find(location)
            return m?.groupValues?.get(1)
        }

        /**
         * 两个版本号是不是同一版（v2.3.6：下载的 APK 版本必须与要升的 tag
         * 对得上，缓存里的旧包版本号对不上就换下一个源）。
         * "v" 前缀有没有都一样；非法版本号返回 false。
         */
        @JvmStatic
        fun isSameVersion(a: String, b: String): Boolean {
            val x = parseVer(a) ?: return false
            val y = parseVer(b) ?: return false
            return x.nums.contentEquals(y.nums) && x.pre == y.pre
        }

        /**
         * 语义版本比较：latest 是否比 current 新。
         * App 版本号是两段（2.2）或三段（2.2.1），缺的段按 0 算；
         * 预发布后缀同号算旧（与核心更新的比较逻辑一致）。
         */
        @JvmStatic
        fun isNewer(latest: String, current: String): Boolean {
            val l = parseVer(latest) ?: return false
            val c = parseVer(current) ?: return false
            for (i in 0..2) {
                if (l.nums[i] != c.nums[i]) return l.nums[i] > c.nums[i]
            }
            // 号相同：latest 带预发布后缀算旧
            return c.pre && !l.pre
        }

        private class Ver(val nums: IntArray, val pre: Boolean)

        private fun parseVer(tag: String): Ver? {
            val t = tag.trim().removePrefix("v")
            val parts = t.split("-", limit = 2)
            val nums = parts[0].split(".")
            if (nums.size !in 2..3) return null
            val n = IntArray(3)
            for (i in nums.indices) {
                n[i] = nums[i].toIntOrNull() ?: return null
            }
            return Ver(n, parts.size > 1)
        }

        /**
         * v2.3.7（第 10 项）：FlClash 式更新兜底文案。
         * 下好后提示“点一下安装”（横幅文案，tag 是当前要装的版本，
         * 从调用方传进来，不写死版本号）。
         */
        @JvmStatic
        fun installReadyText(tag: String): String = "新版 $tag 已下好，点一下安装"

        /** 某版的 GitHub release 页地址（tag 从调用方传进来）。 */
        @JvmStatic
        fun releasePageUrl(tag: String): String =
            "https://github.com/$REPO/releases/tag/$tag"

        /**
         * 装不上时的兜底文案：给 GitHub release 页链接，让用户手动下。
         * tag 是当前要装的版本，不写死版本号。
         */
        @JvmStatic
        fun manualDownloadText(tag: String): String =
            "装不上？去 GitHub release 页手动下载：" + releasePageUrl(tag)

        /**
         * 下载/验签失败的横幅文案：原因 + 兜底手动下载链接。
         * 回落链本身不动（jsDelivr 优先 → 自己域名 → GitHub），
         * 这里只补文案。
         */
        @JvmStatic
        fun installFailedText(tag: String, reason: String): String =
            "新版 $tag 下载失败：$reason。" + manualDownloadText(tag)

        /**
         * 决定启动时更新横幅怎么做（纯函数，可单测）。
         * 返回：
         * - "none"：没新版 / 用户已点“以后再说” → 什么都不显示
         * - "ready"：该版 APK 已下好且验过签 → 横幅“已下好，点一下安装”
         * - "auto"：Wi-Fi 且非计费 → 后台自动下载，下好验签后再弹横幅
         * - "ask"：流量/计费网络 → 弹窗问要不要下载，用户点了才下
         * - "fail:<原因>"：已尝试下载但失败（下载失败/验签失败）→
         *   横幅明说原因，不提示安装、不静默失败
         * 顺序有讲究：已下好优先于失败（失败是上一版的残留），
         * 失败优先于自动下载（别拿失败当没事再偷偷下一次）。
         */
        @JvmStatic
        fun updateAction(
            hasNew: Boolean,
            dismissed: Boolean,
            cachedReady: Boolean,
            wifiUnmetered: Boolean,
            downloadError: String?
        ): String {
            if (!hasNew || dismissed) return "none"
            if (cachedReady) return "ready"
            if (downloadError != null) return "fail:$downloadError"
            return if (wifiUnmetered) "auto" else "ask"
        }

        /**
         * v2.7.1：手动检查更新的结果文案（纯函数，可单测）。
         * 检查必须每次都给明确结果，不许悄悄没反应：
         * - "latest"：已是最新版（带当前版本号）；
         * - "new"：发现新版本（带 tag）；
         * - "error" 或其他：检查更新失败 + 原因。
         * 启动时那次检查只在 error 时弹这个（latest 静默、新版走横幅）。
         */
        @JvmStatic
        fun checkResultText(status: String, tag: String?, error: String?): String {
            return when (status) {
                "latest" -> "已是最新版 v$CURRENT_VERSION"
                "new" -> if (tag != null) "发现新版本 $tag" else "发现新版本"
                else -> "检查更新失败：${error ?: "未知原因"}"
            }
        }

        /**
         * 算一个签名证书的 SHA-256（小写十六进制）。
         * 证书取 X509Certificate.encoded 或 Signature.toByteArray()。
         */
        @JvmStatic
        fun certSha256(bytes: ByteArray?): String? {
            if (bytes == null) return null
            return try {
                val md = MessageDigest.getInstance("SHA-256")
                val digest = md.digest(bytes)
                val sb = StringBuilder()
                for (b in digest) sb.append("%02x".format(b.toInt() and 0xff))
                sb.toString()
            } catch (e: Exception) {
                null
            }
        }

        /**
         * 已装 App 与下载 APK 的签名证书是否一致。
         * 两边都得是非空集合、且内容完全相同（顺序、大小写都不敏感），
         * 否则返回 false（调用方删掉下载的 APK、拒绝安装）。
         */
        @JvmStatic
        fun signaturesMatch(installed: Set<String>?, downloaded: Set<String>?): Boolean {
            if (installed.isNullOrEmpty() || downloaded.isNullOrEmpty()) return false
            val a = installed.map { it.lowercase() }.toSet()
            val b = downloaded.map { it.lowercase() }.toSet()
            return a == b
        }
    }
}
