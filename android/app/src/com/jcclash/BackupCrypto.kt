package com.jcclash

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份文件用的密码加密（纯逻辑；文件格式在 BackupFile）。
 *
 * AES-256/CBC/PKCS5Padding，密钥用 PBKDF2WithHmacSHA1 从用户密码
 * 派生（迭代 10000 次，盐 16 字节随机）。注意：SHA1 版不是写错——
 * v2.3.1 是按 minSdk 21 选的 SHA1，但已发出去的 .jcgo 备份文件
 * 都是 SHA1 派生的密钥，改成 SHA256 会让老备份解不出来，所以
 * 就算 minSdk 已提到 26 也保持 SHA1，不动它。
 * 输出是标准 base64 的 `盐(16字节) + IV(16字节) + 密文`，恢复时
 * 密码不对就解不出来（填充校验失败返回 null，调用方按“密码不对
 * 或文件损坏”提示）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class BackupCrypto private constructor() {

    companion object {
        private const val ITERATIONS = 10000
        private const val KEY_BITS = 256
        private const val SALT_LEN = 16
        private const val IV_LEN = 16

        /** 加密明文 → base64(盐 + IV + 密文)。 */
        @JvmStatic
        fun encrypt(plain: String, password: String): String {
            val salt = ByteArray(SALT_LEN)
            SecureRandom().nextBytes(salt)
            val iv = ByteArray(IV_LEN)
            SecureRandom().nextBytes(iv)
            val key = deriveKey(password, salt)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val out = ByteArray(SALT_LEN + IV_LEN + ct.size)
            System.arraycopy(salt, 0, out, 0, SALT_LEN)
            System.arraycopy(iv, 0, out, SALT_LEN, IV_LEN)
            System.arraycopy(ct, 0, out, SALT_LEN + IV_LEN, ct.size)
            return base64Encode(out)
        }

        /** 解密；密码不对或数据损坏返回 null。 */
        @JvmStatic
        fun decrypt(encoded: String, password: String): String? {
            return try {
                val data = base64Decode(encoded) ?: return null
                if (data.size <= SALT_LEN + IV_LEN) return null
                val salt = data.copyOfRange(0, SALT_LEN)
                val iv = data.copyOfRange(SALT_LEN, SALT_LEN + IV_LEN)
                val ct = data.copyOfRange(SALT_LEN + IV_LEN, data.size)
                val key = deriveKey(password, salt)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(iv))
                String(cipher.doFinal(ct), Charsets.UTF_8)
            } catch (e: Exception) {
                null
            }
        }

        private fun deriveKey(password: String, salt: ByteArray): SecretKeySpec {
            val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS)
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
            return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        }

        // ---- base64：minSdk 26 起有 java.util.Base64（标准实现，
        // 与之前手写版输出一致；解码前先去空白，容错行为不变） ----

        @JvmStatic
        fun base64Encode(data: ByteArray): String {
            return java.util.Base64.getEncoder().encodeToString(data)
        }

        @JvmStatic
        fun base64Decode(s: String): ByteArray? {
            return try {
                val clean = s.replace("\\s".toRegex(), "")
                if (clean.isEmpty() || clean.length % 4 != 0) return null
                java.util.Base64.getDecoder().decode(clean)
            } catch (e: Exception) {
                null
            }
        }
    }
}
