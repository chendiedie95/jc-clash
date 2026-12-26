package com.jcclash

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 核心自动更新的联网部分（后台线程跑，回调在后台线程，调用方自己 post 回主线程）。
 *
 * 检查流程：/releases/latest 跳转拿最新 tag → 按 GitHub Pages →
 * GitHub 官方 → Vercel 逐个试，下载该版 metadata.json →
 * 比版本号、比 bridgeABI → 有新版且接口兼容才允许下载。
 * 下载流程：按同样顺序逐个源下 AAR 到缓存 → 验 metadata 里的
 * SHA256（metadata 从哪个源拿到就用那份里的哈希）→ 解出两个 .so →
 * 写 version.txt → 原子换目录（旧目录先挪走，失败可恢复）。
 * 任一源失败都记原因换下一个源，全部源失败才报错（原因里每个源
 * 都写明，与应用更新器同一套写法）。
 * 任何一步失败都删临时文件、保留旧版（回滚 = 继续用内置版）。
 *
 * 下载约 46MB（AAR 含三个 ABI），只在用户点了“下载并更新”后才下，
 * 界面会提醒用 Wi-Fi。
 */
class CoreUpdateRunner private constructor() {
    /** status：latest（已是最新）/ new（有新版）/ abi（新版接口变了）/ error。 */
    class CheckResult(
        val status: String,
        val tag: String?,
        val coreVersion: String?,
        val bridgeABI: Int,
        val sha256: String?,
        val error: String?
    )

    companion object {
        private const val CONNECT_TIMEOUT = 10_000
        private const val READ_TIMEOUT = 120_000

        /** 检查官方最新版。 */
        @JvmStatic
        fun check(filesDir: File, onResult: (CheckResult) -> Unit) {
            Thread {
                try {
                    NetGuard.check("github.com")
                    // GitHub 官方源的 metadata 与 AAR 都会 302 跳到这里
                    NetGuard.check("objects.githubusercontent.com")
                    NetGuard.record(filesDir, "核心更新", "github.com", "检查最新版")
                    val tag = fetchLatestTag()
                    if (tag == null) {
                        onResult(
                            CheckResult("error", null, null, 0, null, "没拿到最新版本号")
                        )
                        return@Thread
                    }
                    if (!CoreUpdate.isNewer(tag, CoreUpdate.CURRENT_WRAPPER)) {
                        onResult(CheckResult("latest", tag, null, 0, null, null))
                        return@Thread
                    }
                    // 全部源失败时 fetchMetadata 抛错，原因里每个源都写明，
                    // 外层 catch 拿 e.message 当 CheckResult 的 error。
                    val meta = fetchMetadata(tag, filesDir)
                    if (meta.bridgeABI != CoreUpdate.EXPECTED_BRIDGE_ABI) {
                        onResult(
                            CheckResult(
                                "abi", tag, meta.coreVersion, meta.bridgeABI, null, null
                            )
                        )
                        return@Thread
                    }
                    onResult(
                        CheckResult(
                            "new", tag, meta.coreVersion, meta.bridgeABI, meta.sha256, null
                        )
                    )
                } catch (e: NetGuard.BlockedException) {
                    onResult(
                        CheckResult("error", null, null, 0, null, "核心更新地址不在白名单")
                    )
                } catch (e: Exception) {
                    onResult(
                        CheckResult("error", null, null, 0, null, e.message ?: "检查失败")
                    )
                }
            }.start()
        }

        /**
         * 下载并安装指定版本。调用前须先 check() 拿到 metadata 的 sha256。
         * onResult(true/false, 提示文字)。
         */
        @JvmStatic
        fun downloadAndInstall(
            context: Context,
            tag: String,
            expectedSha256: String,
            onResult: (Boolean, String) -> Unit
        ) {
            Thread {
                val filesDir = context.filesDir
                val tmpAar = File(context.cacheDir, "core-update-tmp.aar")
                val newDir = File(filesDir, CoreUpdate.UPDATE_DIR + "-new")
                val oldDir = File(filesDir, CoreUpdate.UPDATE_DIR + "-old")
                try {
                    // GitHub 官方源的 AAR 会 302 跳到这里
                    NetGuard.check("objects.githubusercontent.com")
                    // AAR 按 GitHub Pages → GitHub 官方 → Vercel 逐个试：
                    // 任一源下载失败、哈希对不上都记原因换下一个源，
                    // 全部失败才报错。哈希以 check() 拿到的那份
                    // metadata 里的 sha256 为准。
                    CoreUpdate.downloadWithFallback(CoreUpdate.aarSources(tag)) { src ->
                        val host = URL(src.url).host
                        NetGuard.check(host)
                        NetGuard.record(
                            filesDir, "核心更新", host, "下载核心更新文件"
                        )
                        downloadFile(src.url, tmpAar)
                        val actual = CoreVerify.sha256Hex(tmpAar)
                        if (actual == null || actual != expectedSha256.lowercase()) {
                            throw Exception("下载的文件哈希对不上，已丢弃")
                        }
                    }
                    newDir.deleteRecursively()
                    if (!CoreUpdate.extractSos(tmpAar, newDir)) {
                        throw Exception("下载的文件里缺核心文件，已丢弃")
                    }
                    val clashSha = CoreVerify.sha256Hex(File(newDir, "libclash.so"))
                    val jniSha = CoreVerify.sha256Hex(File(newDir, "libmihomo-jni.so"))
                    if (clashSha == null || jniSha == null) {
                        throw Exception("解出的核心文件验不出哈希，已丢弃")
                    }
                    CoreUpdate.writeVersion(
                        newDir,
                        CoreUpdate.VersionInfo(tag, clashSha, jniSha)
                    )
                    // 原子换目录：旧版挪走 → 新版就位 → 删旧版；失败则恢复旧版
                    val curDir = File(filesDir, CoreUpdate.UPDATE_DIR)
                    oldDir.deleteRecursively()
                    var movedOld = false
                    if (curDir.exists()) {
                        movedOld = curDir.renameTo(oldDir)
                    }
                    if (!newDir.renameTo(curDir)) {
                        if (movedOld) oldDir.renameTo(curDir)
                        throw Exception("换目录失败，已恢复旧版")
                    }
                    oldDir.deleteRecursively()
                    onResult(true, "已更新，下次启动代理时生效")
                } catch (e: NetGuard.BlockedException) {
                    onResult(false, "核心更新地址不在白名单，已拦截")
                } catch (e: Exception) {
                    onResult(false, e.message ?: "更新失败，已保留旧版")
                } finally {
                    tmpAar.delete()
                    newDir.deleteRecursively()
                }
            }.start()
        }

        /** GET /releases/latest（不跟跳转），从 Location 头取最新 tag。 */
        private fun fetchLatestTag(): String? {
            val url = URL(CoreUpdate.latestRedirectUrl())
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = CONNECT_TIMEOUT
            conn.setRequestProperty("User-Agent", "JC-Clash")
            return try {
                conn.connect()
                val code = conn.responseCode
                if (code in 301..308) {
                    CoreUpdate.tagFromLatestLocation(conn.getHeaderField("Location"))
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }

        /**
         * 下指定版的 metadata.json 并解析：按 GitHub Pages → GitHub
         * 官方 → Vercel 逐个试；任一源 HTTP 非 200、解析失败都记原因
         * 换下一个源，全部失败才抛错（原因里每个源都写明）。
         * metadata 从哪个源拿到，AAR 的哈希就以那份里的 sha256 为准。
         */
        private fun fetchMetadata(tag: String, filesDir: File): CoreUpdate.Metadata {
            var result: CoreUpdate.Metadata? = null
            CoreUpdate.downloadWithFallback(CoreUpdate.metadataSources(tag)) { src ->
                val host = URL(src.url).host
                NetGuard.check(host)
                NetGuard.record(filesDir, "核心更新", host, "下载新版信息")
                result = fetchMetadataFrom(src.url)
                    ?: throw Exception("新版信息格式不对")
            }
            return result ?: throw Exception("新版信息下不下来")
        }

        /** 从一个地址下 metadata.json 并解析；HTTP 非 200 时抛错，格式不对返回 null。 */
        private fun fetchMetadataFrom(urlStr: String): CoreUpdate.Metadata? {
            val url = URL(urlStr)
            val conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = CONNECT_TIMEOUT
            conn.setRequestProperty("User-Agent", "JC-Clash")
            try {
                conn.connect()
                if (conn.responseCode != 200) {
                    throw Exception("下载失败，HTTP ${conn.responseCode}")
                }
                val text = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                return CoreUpdate.parseMetadata(text)
            } finally {
                conn.disconnect()
            }
        }

        /** 下文件（跟跳转；GitHub release 资产会跳到 objects.githubusercontent.com）。 */
        private fun downloadFile(urlStr: String, out: File) {
            val url = URL(urlStr)
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.connectTimeout = CONNECT_TIMEOUT
            conn.readTimeout = READ_TIMEOUT
            conn.setRequestProperty("User-Agent", "JC-Clash")
            try {
                conn.connect()
                if (conn.responseCode != 200) {
                    throw Exception("下载失败，HTTP ${conn.responseCode}")
                }
                conn.inputStream.use { inp ->
                    FileOutputStream(out).use { o -> inp.copyTo(o) }
                }
            } finally {
                conn.disconnect()
            }
        }
    }
}
