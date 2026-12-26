package com.jcclash

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 浏览器验证后拿到的 Cookie（主要是 Cloudflare 的 cf_clearance）
 * 的加密存放：实现 BrowserSubImport.CookieStore，按 host 存一条
 * Cookie 请求头。
 *
 * 存法：私有 SharedPreferences（文件 cf_cookies，MODE_PRIVATE）里
 * 只放 base64(IV 12 字节 + AES/GCM 密文），密钥在 AndroidKeyStore
 * 里（别名 jcgo_cf_cookie，AES/GCM/NoPadding，调用方不用管密码）；
 * 不落明文、不进备份（Manifest 里 allowBackup=false）、不进日志。
 * 解密失败（密钥被清、数据被改）按“没有 cookie”处理，调用方会
 * 走正常的 403 → 重新验证流程，不报错。
 *
 * 注意：WebView 自带的 CookieManager 里也会留一份验证 cookie
 * （这是任何内嵌浏览器的正常行为）；导入成功后 Activity 会清掉
 * WebView 的缓存与全部 Cookie，只留这里加密的一份，之后自动刷新
 * 走 SubFetcher 时从这里取。
 */
class CfCookieStore(ctx: Context) : BrowserSubImport.CookieStore {

    private val prefs: SharedPreferences =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun get(host: String): String? {
        val enc = prefs.getString(key(host), null) ?: return null
        return decrypt(enc)
    }

    override fun put(host: String, cookieHeader: String) {
        val enc = encrypt(cookieHeader) ?: return
        prefs.edit().putString(key(host), enc).apply()
    }

    override fun remove(host: String) {
        prefs.edit().remove(key(host)).apply()
    }

    private fun key(host: String): String {
        return "cookie_" + host.lowercase(Locale.US)
    }

    private fun encrypt(plain: String): String? {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val out = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, out, 0, iv.size)
            System.arraycopy(ct, 0, out, iv.size, ct.size)
            Base64.encodeToString(out, Base64.NO_WRAP)
        } catch (e: Exception) {
            null
        }
    }

    private fun decrypt(encoded: String): String? {
        return try {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            if (data.size <= IV_LEN) return null
            val iv = data.copyOfRange(0, IV_LEN)
            val ct = data.copyOfRange(IV_LEN, data.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, getOrCreateKey(),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    /** 取 KeyStore 里的密钥，没有就生成一把（只存 KeyStore 里）。 */
    @Throws(Exception::class)
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        val existing = ks.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(spec)
        return gen.generateKey()
    }

    companion object {
        const val PREFS_NAME = "cf_cookies"
        private const val KEY_ALIAS = "jcgo_cf_cookie"
        private const val IV_LEN = 12
        private const val GCM_TAG_BITS = 128
    }
}
