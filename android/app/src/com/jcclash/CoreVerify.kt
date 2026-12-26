package com.jcclash

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 核心验真：启动核心前校验内嵌的 libclash.so 的 SHA256。
 *
 * 官方哈希的来源：构建时 build.sh 先校验 AAR 文件本身的 SHA256
 * （与 oviron/libmihomo-android v0.3.23 官方 release 公布的哈希比对，
 * 对不上直接失败），再从这个已验真的 AAR 里取出 arm64 的 libclash.so
 * 算出哈希，写进随 App 打包的 core-sha256.txt。运行时拿
 * nativeLibraryDir 里的 libclash.so 再算一次，比对不上就拒绝启动核心。
 * 这样能发现安装后被替换/篡改的核心文件；但它验的是“和构建时打包的
 * 那个文件一致”，AAR 构建链本身的信任来自官方 release 的哈希。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 由 CoreVerify.java 迁移而来：类名、包名、公开接口不变。
 */
class CoreVerify private constructor() {

    companion object {
        /** 算一个文件的 SHA256（小写十六进制），读不到返回 null。 */
        @JvmStatic
        fun sha256Hex(f: File?): String? {
            if (f == null || !f.exists()) return null
            return try {
                val md = MessageDigest.getInstance("SHA-256")
                BufferedInputStream(FileInputStream(f)).use { input ->
                    val buf = ByteArray(8192)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) md.update(buf, 0, n)
                }
                val sb = StringBuilder()
                for (b in md.digest()) sb.append("%02x".format(b.toInt() and 0xff))
                sb.toString()
            } catch (e: Exception) {
                null
            }
        }

        /** 从 core-sha256.txt 里读官方哈希（取第一个空白分隔的词）。 */
        @JvmStatic
        fun readExpected(input: InputStream?): String? {
            if (input == null) return null
            return try {
                BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { br ->
                    val line = br.readLine() ?: return null
                    val parts = line.trim().split("\\s+".toRegex())
                    if (parts.isEmpty() || parts[0].isEmpty()) return null
                    parts[0].lowercase()
                }
            } catch (e: Exception) {
                null
            }
        }

        /** 校验：文件存在且 SHA256 与官方哈希一致（忽略大小写）。 */
        @JvmStatic
        fun verify(soFile: File?, expectedHex: String?): Boolean {
            if (soFile == null || expectedHex == null || expectedHex.isEmpty()) return false
            val actual = sha256Hex(soFile)
            return actual != null && actual.equals(expectedHex, ignoreCase = true)
        }
    }
}
