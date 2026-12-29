package com.jcclash

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * 核心自动更新（纯逻辑；联网部分在 CoreUpdateRunner）。
 *
 * 来源：oviron/libmihomo-android 官方 GitHub release，镜像在
 * jcgo-downloads 仓库（GitHub Pages 与 Vercel 各一份，文件名与
 * 官方一致）。每版附 5 个资产，用 .metadata.json（内含 wrapper、
 * core 版本、bridgeABI、AAR SHA256）和 .aar.sha256 验真；不走
 * GitHub API（未登录 API 限流 60 次/小时，沙箱出口已被限流过），
 * 改走 /releases/latest 的 302 跳转拿最新版本号。
 * AAR 约 46MB，超 Cloudflare Pages 25MB 单文件上限，所以
 * jian.loc.cc 不进这条回落链。
 *
 * 下载源顺序：GitHub Pages → GitHub 官方 → Vercel（见
 * metadataSources / aarSources）；任一源失败都记原因换下一个源，
 * 全部失败才报错（downloadWithFallback，与应用更新器同一套写法）。
 *
 * 安全规则：
 * - 只认上面三个源（metadata 与 AAR 都一样），下载后先验 metadata
 *   里的 AAR SHA256——metadata 从哪个源拿到就用那份里的哈希；
 * - bridgeABI 必须等于当前 facade 的 4，否则拒绝（换了接口的 .so
 *   加载了也调不动，还会把核心弄坏）；
 * - 更新版两个 .so 必须一起换（Clash.load 从同一目录同时加载
 *   libclash.so 与 libmihomo-jni.so）；
 * - 任何一步失败都保留旧版（回滚 = 继续用内置版），绝不半更新。
 */
class CoreUpdate private constructor() {
    /** 官方 metadata.json 解析结果。 */
    data class Metadata(
        val wrapper: String,
        val coreVersion: String,
        val bridgeABI: Int,
        val sha256: String
    )

    /** 已安装更新版的版本记录（core-update/version.txt）。 */
    data class VersionInfo(
        val tag: String,
        val clashSha: String,
        val jniSha: String
    )

    companion object {
        /**
         * 当前内置版：AAR v0.3.23，内含 mihomo v1.19.36。
         * v2.4.2：这份是咱们自己重编的（去掉 no_tailscale，带
         * Tailscale 出站），不是官方原样发布的那个；官方原版
         * 编译时带了 no_tailscale，Tailscale 出站是关掉的。
         */
        const val CURRENT_WRAPPER = "v0.3.23"
        const val CURRENT_CORE = "v1.19.36"

        /** 必须与 AAR 里 Clash facade 的 EXPECTED_BRIDGE_ABI 一致。 */
        const val EXPECTED_BRIDGE_ABI = 4

        const val REPO = "oviron/libmihomo-android"

        /** GitHub Pages 镜像 host（jcgo-downloads 仓库的 Pages 站）。 */
        const val PAGES_HOST = "chendiedie95.github.io"

        /** Vercel 镜像 host（jcgo-downloads 仓库的 Vercel 站）。 */
        const val VERCEL_HOST = "jcgo-downloads.vercel.app"

        /** GitHub Pages 镜像根地址（文件在 jcgo-downloads 仓库根目录）。 */
        const val PAGES_BASE = "https://$PAGES_HOST/jcgo-downloads"

        /** Vercel 镜像根地址。 */
        const val VERCEL_BASE = "https://$VERCEL_HOST"

        /** App 私有目录里放更新版 .so 的子目录名。 */
        const val UPDATE_DIR = "core-update"

        @JvmStatic
        fun latestRedirectUrl(): String = "https://github.com/$REPO/releases/latest"

        @JvmStatic
        fun metadataUrl(tag: String): String =
            "https://github.com/$REPO/releases/download/$tag/libmihomo-android-$tag.metadata.json"

        @JvmStatic
        fun aarUrl(tag: String): String =
            "https://github.com/$REPO/releases/download/$tag/libmihomo-android-$tag.aar"

        @JvmStatic
        fun aarName(tag: String): String = "libmihomo-android-$tag.aar"

        /** 一个下载源：界面/报错里写的人话名 + 地址。 */
        data class Source(val label: String, val url: String)

        /**
         * metadata.json 的下载源：GitHub Pages → GitHub 官方 → Vercel。
         * 镜像文件名与官方一致（libmihomo-android-{tag}.metadata.json）。
         */
        @JvmStatic
        fun metadataSources(tag: String): List<Source> = listOf(
            Source("GitHub Pages", "$PAGES_BASE/libmihomo-android-$tag.metadata.json"),
            Source("GitHub", metadataUrl(tag)),
            Source("Vercel", "$VERCEL_BASE/libmihomo-android-$tag.metadata.json")
        )

        /**
         * AAR 的下载源：GitHub Pages → GitHub 官方 → Vercel。
         * 镜像文件名与官方一致（libmihomo-android-{tag}.aar）。
         */
        @JvmStatic
        fun aarSources(tag: String): List<Source> = listOf(
            Source("GitHub Pages", "$PAGES_BASE/libmihomo-android-$tag.aar"),
            Source("GitHub", aarUrl(tag)),
            Source("Vercel", "$VERCEL_BASE/libmihomo-android-$tag.aar")
        )

        /**
         * 按顺序试下载源：第一个成功的留下；下载失败才试下一个。
         * 全部失败时抛一个把每个源的失败原因都写明的异常。
         * NetGuard 的白名单拦截（BlockedException）不回落，直接
         * 原样抛出——白名单拦下是安全拦截，换个源再下不能解决，
         * 也不该悄悄绕过去。
         * download 动作里包含该源的校验（metadata 格式、AAR 哈希），
         * 校验失败也算这个源失败、记原因试下一个源。
         * 与 AppUpdate.downloadWithFallback 同一套写法。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun downloadWithFallback(
            sources: List<Source>,
            download: (Source) -> Unit
        ) {
            val errors = ArrayList<String>()
            for (src in sources) {
                try {
                    download(src)
                    return
                } catch (e: NetGuard.BlockedException) {
                    throw e
                } catch (e: Exception) {
                    errors.add("${src.label}（${e.message ?: "下载失败"}）")
                }
            }
            throw Exception("全部下载源都失败：" + errors.joinToString("；"))
        }

        /**
         * 从 /releases/latest 的跳转地址里取版本号，
         * 如 https://github.com/oviron/libmihomo-android/releases/tag/v0.3.23 → v0.3.23。
         */
        @JvmStatic
        fun tagFromLatestLocation(location: String?): String? {
            if (location == null) return null
            val m = Regex("/releases/tag/(v[0-9]+\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.]+)?)")
                .find(location)
            return m?.groupValues?.get(1)
        }

        /** 语义版本比较：latest 是否比 current 新。预发布后缀同号算旧。 */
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
            if (nums.size != 3) return null
            val n = IntArray(3)
            for (i in 0..2) {
                n[i] = nums[i].toIntOrNull() ?: return null
            }
            return Ver(n, parts.size > 1)
        }

        /** 解析官方 metadata.json；字段缺了或格式不对返回 null。 */
        @JvmStatic
        fun parseMetadata(json: String): Metadata? {
            return try {
                val root = Json.parse(json) as? Map<*, *> ?: return null
                val wrapper = root["wrapper"] as? String ?: return null
                val core = root["core"] as? Map<*, *> ?: return null
                val coreVersion = core["version"] as? String ?: return null
                val abi = (root["bridgeABI"] as? Number)?.toInt() ?: return null
                val sha = root["sha256"] as? String ?: return null
                Metadata(wrapper, coreVersion, abi, sha)
            } catch (e: Exception) {
                null
            }
        }

        /** 更新版目录（filesDir/core-update），两个 .so 与 version.txt 齐了才算有。 */
        @JvmStatic
        fun installedDir(filesDir: File): File? {
            val dir = File(filesDir, UPDATE_DIR)
            return if (File(dir, "libclash.so").exists() &&
                File(dir, "libmihomo-jni.so").exists() &&
                File(dir, "version.txt").exists()
            ) dir else null
        }

        /** 读 version.txt（tag= / clashSha256= / jniSha256= 三行）。 */
        @JvmStatic
        fun readVersion(dir: File): VersionInfo? {
            val f = File(dir, "version.txt")
            if (!f.exists()) return null
            return try {
                val map = mutableMapOf<String, String>()
                for (line in f.readLines()) {
                    val i = line.indexOf('=')
                    if (i > 0) map[line.substring(0, i).trim()] = line.substring(i + 1).trim()
                }
                val tag = map["tag"] ?: return null
                val clash = map["clashSha256"] ?: return null
                val jni = map["jniSha256"] ?: return null
                VersionInfo(tag, clash, jni)
            } catch (e: Exception) {
                null
            }
        }

        /** 写 version.txt。 */
        @JvmStatic
        fun writeVersion(dir: File, info: VersionInfo) {
            File(dir, "version.txt").writeText(
                "tag=${info.tag}\n" +
                    "clashSha256=${info.clashSha}\n" +
                    "jniSha256=${info.jniSha}\n",
                Charsets.UTF_8
            )
        }

        /** 校验更新版目录里的两个 .so 是否与 version.txt 记的哈希一致。 */
        @JvmStatic
        fun verifyInstalled(dir: File, clashSha: String, jniSha: String): Boolean {
            val c = File(dir, "libclash.so")
            val j = File(dir, "libmihomo-jni.so")
            if (!c.exists() || !j.exists()) return false
            return CoreVerify.sha256Hex(c) == clashSha.lowercase() &&
                CoreVerify.sha256Hex(j) == jniSha.lowercase()
        }

        /**
         * 从 AAR 里解出 arm64 的两个 .so 到 outDir；两个都齐了才返回 true。
         * AAR 里缺任何一个就返回 false（调用方删掉 outDir 即可回滚）。
         */
        @JvmStatic
        fun extractSos(aarFile: File, outDir: File): Boolean {
            return try {
                outDir.mkdirs()
                ZipFile(aarFile).use { zip ->
                    val names = listOf(
                        "jni/arm64-v8a/libclash.so",
                        "jni/arm64-v8a/libmihomo-jni.so"
                    )
                    for (name in names) {
                        val entry = zip.getEntry(name) ?: return false
                        val out = File(outDir, name.substringAfterLast('/'))
                        zip.getInputStream(entry).use { inp ->
                            FileOutputStream(out).use { o -> inp.copyTo(o) }
                        }
                        if (out.length() == 0L) return false
                    }
                }
                true
            } catch (e: Exception) {
                false
            }
        }

        /** 删掉更新版目录（回滚到内置版）。 */
        @JvmStatic
        fun clearInstalled(filesDir: File) {
            File(filesDir, UPDATE_DIR).deleteRecursively()
        }
    }
}
