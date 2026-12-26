package com.jcclash

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.security.SecureRandom

/**
 * 配置云同步的调用方（v2.3.5）：
 *
 * 之前 WebDAV 只有校验与加解密，没有调用方。现在接上：
 * 上传 / 下载都走 WebdavSync（HttpTransport，PUT / GET + Basic 认证），
 * 上传前校验（地址必须是 https、同步内容必须含订阅与设置两段），
 * 下载后校验（解密 + 结构校验），不通过就拒绝覆盖本地。
 * 账号密码存在 prefs；WebDAV 密码本身用 BackupCrypto 加密后存，
 * 密钥是一台机器一个的随机串，放在 App 私有目录的 webdav-key.txt
 * 里（不上传、不进同步内容）。
 * 上传 / 下载都在后台线程跑，回调回主线程由调用方处理。
 */
object WebdavSyncRunner {

    private const val PREF_URL = "webdav_url"
    private const val PREF_USER = "webdav_user"
    private const val PREF_PASS_ENC = "webdav_pass_enc"
    private const val KEY_FILE = "webdav-key.txt"

    /** 存一份 WebDAV 账号（地址 + 账号明文存 prefs，密码加密存）。 */
    @JvmStatic
    fun saveCreds(ctx: Context, url: String, user: String, password: String) {
        val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val key = deviceKey(ctx.filesDir)
        val enc = BackupCrypto.encrypt(password, key)
        prefs.edit()
            .putString(PREF_URL, url.trim())
            .putString(PREF_USER, user.trim())
            .putString(PREF_PASS_ENC, enc)
            .apply()
    }

    /** 读 WebDAV 账号：Triple（地址，账号，密码），没存过返回空。 */
    @JvmStatic
    fun loadCreds(ctx: Context): Triple<String?, String?, String?> {
        val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val url = prefs.getString(PREF_URL, null)
        val user = prefs.getString(PREF_USER, null)
        val enc = prefs.getString(PREF_PASS_ENC, null)
        if (url.isNullOrBlank() || user.isNullOrBlank() || enc.isNullOrBlank()) {
            return Triple(url, user, null)
        }
        val pass = try {
            BackupCrypto.decrypt(enc, deviceKey(ctx.filesDir))
        } catch (e: Exception) {
            null
        }
        return Triple(url, user, pass)
    }

    /** 本机同步 JSON：订阅（名 + 链接）+ 设置（模式 + 当前节点）。 */
    @JvmStatic
    fun buildSyncJson(prefs: SharedPreferences): String {
        val subs = SubStore.list(prefs)
        val sb = StringBuilder()
        sb.append("{\"subs\":[")
        for ((i, s) in subs.withIndex()) {
            if (i > 0) sb.append(",")
            sb.append("{\"name\":").append(jsonStr(s.name))
                .append(",\"url\":").append(jsonStr(s.url)).append("}")
        }
        sb.append("],\"settings\":{")
        sb.append("\"mode\":").append(
            jsonStr(RoutingRules.normalizeMode(prefs.getString("mode", null)))
        )
        sb.append(",\"selected_node\":").append(
            jsonStr(prefs.getString("selected_node", null) ?: "")
        )
        sb.append("}}")
        return sb.toString()
    }

    /** 从下载回来的同步 JSON 里取订阅列表（名 + 链接）；解析失败返回空。 */
    @JvmStatic
    fun parseSubs(json: String?): List<SubStore.Sub> {
        val out = ArrayList<SubStore.Sub>()
        if (json.isNullOrBlank()) return out
        try {
            val root = Json.obj(Json.parse(json)) ?: return out
            val arr = Json.arr(root["subs"]) ?: return out
            for (item in arr) {
                val m = Json.obj(item) ?: continue
                val name = Json.str(m, "name", "")
                val url = Json.str(m, "url", "")
                if (url.isBlank()) continue
                out.add(SubStore.Sub(if (name.isBlank()) "同步的订阅" else name, url))
            }
        } catch (ignored: Exception) {
        }
        return out
    }

    /** 从下载回来的同步 JSON 里取设置（模式 / 当前节点）。 */
    @JvmStatic
    fun parseSettings(json: String?): Map<String, String> {
        val out = HashMap<String, String>()
        if (json.isNullOrBlank()) return out
        try {
            val root = Json.obj(Json.parse(json)) ?: return out
            val settings = Json.obj(root["settings"]) ?: return out
            for ((k, v) in settings) {
                if (v is String) out[k] = v
            }
        } catch (ignored: Exception) {
        }
        return out
    }

    /** 后台上传：结果回调在调用方指定的线程（调用方自己切回主线程）。 */
    @JvmStatic
    fun uploadAsync(
        ctx: Context, syncPassword: String,
        onResult: (WebdavSync.Result) -> Unit
    ) {
        Thread {
            val (url, user, pass) = loadCreds(ctx)
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val result = WebdavSync.upload(
                WebdavSync.HttpTransport(), url, user, pass,
                buildSyncJson(prefs), syncPassword
            )
            onResult(result)
        }.start()
    }

    /** 后台下载：结果回调在调用方指定的线程（调用方自己切回主线程）。 */
    @JvmStatic
    fun downloadAsync(
        ctx: Context, syncPassword: String,
        onResult: (WebdavSync.Result) -> Unit
    ) {
        Thread {
            val (url, user, pass) = loadCreds(ctx)
            val result = WebdavSync.download(
                WebdavSync.HttpTransport(), url, user, pass, syncPassword
            )
            onResult(result)
        }.start()
    }

    /** 一台机器一个的随机密钥（App 私有目录，不上传）。 */
    private fun deviceKey(filesDir: File): String {
        val f = File(filesDir, KEY_FILE)
        try {
            if (f.exists()) {
                val saved = f.readText(Charsets.UTF_8).trim()
                if (saved.length >= 32) return saved
            }
            val rnd = SecureRandom()
            val bytes = ByteArray(24)
            rnd.nextBytes(bytes)
            val key = bytes.joinToString("") { "%02x".format(it) }
            f.writeText(key, Charsets.UTF_8)
            return key
        } catch (e: Exception) {
            // 私有目录写不进去时退回固定盐（仍比明文存强，本机文件本身就是私有的）
            return "jcgo-webdav-fallback-key"
        }
    }

    private fun jsonStr(s: String?): String {
        if (s == null) return "\"\""
        val out = StringBuilder()
        out.append('"')
        for (c in s) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> out.append(c)
            }
        }
        out.append('"')
        return out.toString()
    }
}
