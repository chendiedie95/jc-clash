package com.jcclash

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Geo 分流数据库（geosite.dat + geoip.metadb）的准备。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。Android 侧（MainActivity /
 * SubUpdateService）只负责从 assets 里 open 两个文件流传进来。
 *
 * 来源：MetaCubeX/meta-rules-dat 的最新 release，随 APK 打包在
 * app/assets/ 里（构建时校验过 sha256，内容确实包含 CN、PRIVATE、
 * CATEGORY-ADS-ALL）。v2.3.8 起内置的是精简版（geoip-lite.metadb
 * 约 0.4MB + geosite-jcgo-lite.dat 约 0.2MB，与 Windows v2.3.7
 * 同款；完整版由每天的规则更新自动拉回）。启动时代理前把文件拷
 * 到 home 目录（mihomo 的 home-dir，也就是放 config.yaml 的目
 * 录），核心启动时自动从那里读。
 *
 * 校验规则：文件存在且大小不小于 MIN_SIZE 才算有效，防止截断/损坏的
 * 文件让核心起不来。缺了或坏了就拷一份；还不行就返回 false，调用方
 * 用保底规则（只有 MATCH,PROXY）生成配置，核心照样能起来。
 *
 * 由 GeoData.java 迁移而来：类名、包名、公开接口不变。
 */
class GeoData private constructor() {

    companion object {
        /** mihomo 在 home 目录里找的文件名（写死，不可改）。 */
        const val GEOSITE_FILE = "geosite.dat"
        const val GEOIP_FILE = "geoip.metadb"

        /** 小于该值视为截断/损坏（v2.3.8 起内置精简版：geosite.dat 约 0.2MB、geoip.metadb 约 0.4MB；完整版约 4.2MB/8.1MB，由规则更新拉回）。 */
        const val MIN_SIZE = 100 * 1024L

        /** 文件存在且大小够才算有效。 */
        @JvmStatic
        fun isValid(f: File?): Boolean {
            return f != null && f.isFile && f.length() >= MIN_SIZE
        }

        /**
         * 目标文件有效就直接返回 true（不读输入流）；
         * 否则把输入流完整拷过去，拷完再校验一次。
         * 输入流由调用方负责打开和关闭。
         */
        @JvmStatic
        fun copyIfNeeded(input: InputStream?, dest: File): Boolean {
            if (isValid(dest)) return true
            if (input == null) return false
            try {
                val parent = dest.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                copyStream(input, dest)
            } catch (e: Exception) {
                return false
            }
            return isValid(dest)
        }

        /**
         * 两个数据库都就绪才返回 true。任一失败都返回 false，
         * 调用方用保底规则生成配置。
         * 注意用 and 不用 &&：两个文件都要拷，不能第一个失败就跳过第二个。
         */
        @JvmStatic
        fun ensureFiles(geositeIn: InputStream?, geoipIn: InputStream?, homeDir: File): Boolean {
            var ok = true
            ok = ok and copyIfNeeded(geositeIn, File(homeDir, GEOSITE_FILE))
            ok = ok and copyIfNeeded(geoipIn, File(homeDir, GEOIP_FILE))
            return ok
        }

        /** 把输入流完整拷到目标文件（覆盖写）。 */
        @JvmStatic
        @Throws(IOException::class)
        fun copyStream(input: InputStream, dest: File) {
            FileOutputStream(dest).use { out: OutputStream ->
                val buf = ByteArray(8192)
                var n: Int
                while (input.read(buf).also { n = it } != -1) {
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        }
    }
}
