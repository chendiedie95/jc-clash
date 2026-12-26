package com.jcclash

import android.content.SharedPreferences
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 匿名使用统计（第 2.6 步，opt-in，自愿上报）。
 *
 * - 开关默认关闭（[PREF_ENABLED] 缺省 false）。只有用户在“更多”设置里手动打开后
 *   才上报；关闭时不发送任何请求。
 * - 上报字段只有 5 个：app_version（App 版本）、core（mihomo / jc-core）、
 *   protocol（当前节点协议）、device_id（本地生成的随机匿名 UUID，不关联任何身份）、
 *   ts（Unix 秒时间戳）。不上报节点地址、订阅内容、浏览记录。
 * - 频率：每天一次（按 UTC 日期去重）；打开开关当天立即补发一次，之后每天启动时
 *   检查一次。网络失败不记日期，下次启动再试。
 * - 接收端：https://usage-stats.jccio.com/report（云悠自建，不用第三方统计服务）。
 *
 * 可测性：上报逻辑只依赖 [Store]（键值存储）与可注入的 post/时钟，不直接碰
 * Android 框架；[maybeReport] 的网络调用方必须在后台线程执行。
 */
object UsageStats {

    const val REPORT_URL = "https://usage-stats.jccio.com/report"

    /** 开关（默认关闭）。 */
    const val PREF_ENABLED = "usage_stats_enabled"

    /** 本地随机匿名设备 ID（首次上报时生成一次，之后不变）。 */
    const val PREF_DEVICE_ID = "usage_stats_device_id"

    /** 上次上报成功的 UTC 日期（yyyy-MM-dd），用于每天一次去重。 */
    const val PREF_LAST_REPORT_DATE = "usage_stats_last_report_date"

    /** 协议白名单：服务端只接受这些值；未知类型一律归为 "other"。 */
    private val KNOWN_PROTOCOLS = setOf("vless", "hy2", "vmess", "trojan", "ss", "tuic")

    /** 键值存储抽象：App 侧用 SharedPreferences，单测用内存实现。 */
    interface Store {
        fun getBoolean(key: String, def: Boolean): Boolean
        fun getString(key: String, def: String?): String?
        fun putBoolean(key: String, value: Boolean)
        fun putString(key: String, value: String)
    }

    /** App 侧的 [Store] 实现。 */
    class SharedPrefsStore(private val prefs: SharedPreferences) : Store {
        override fun getBoolean(key: String, def: Boolean): Boolean =
            prefs.getBoolean(key, def)

        override fun getString(key: String, def: String?): String? =
            prefs.getString(key, def)

        override fun putBoolean(key: String, value: Boolean) {
            prefs.edit().putBoolean(key, value).apply()
        }

        override fun putString(key: String, value: String) {
            prefs.edit().putString(key, value).apply()
        }
    }

    enum class Outcome { DISABLED, ALREADY_REPORTED, REPORTED, FAILED }

    fun isEnabled(store: Store): Boolean = store.getBoolean(PREF_ENABLED, false)

    /** 取匿名设备 ID：没有就生成一个随机 UUID 存下来（不含任何身份信息）。 */
    fun deviceId(store: Store): String {
        val saved = store.getString(PREF_DEVICE_ID, null)
        if (!saved.isNullOrEmpty()) return saved
        val id = UUID.randomUUID().toString()
        store.putString(PREF_DEVICE_ID, id)
        return id
    }

    /** 把节点 type 归一化到服务端白名单：已知协议照写，未知 → "other"，没选节点 → "none"。 */
    fun normalizeProtocol(rawType: String?): String {
        if (rawType.isNullOrBlank()) return "none"
        val t = rawType.trim().lowercase(Locale.US)
        return when (t) {
            "vless" -> "vless"
            "hysteria2", "hy2" -> "hy2"
            "vmess" -> "vmess"
            "trojan" -> "trojan"
            "shadowsocks", "ss" -> "ss"
            "tuic" -> "tuic"
            else -> if (KNOWN_PROTOCOLS.contains(t)) t else "other"
        }
    }

    /** 今天的 UTC 日期（yyyy-MM-dd）。 */
    fun todayUtc(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    /** 拼上报 JSON。字段全是受控字符，仍做最小转义（引号/反斜杠）以防万一。 */
    fun buildPayload(
        appVersion: String,
        core: String,
        protocol: String,
        deviceId: String,
        tsSec: Long,
    ): String {
        fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
        return "{\"app_version\":\"${esc(appVersion)}\"," +
            "\"core\":\"${esc(core)}\"," +
            "\"protocol\":\"${esc(protocol)}\"," +
            "\"device_id\":\"${esc(deviceId)}\"," +
            "\"ts\":$tsSec}"
    }

    /** 真实上报：POST JSON，返回 HTTP 状态码（网络异常时抛给调用方处理）。 */
    fun postJson(url: String, body: String): Int {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.doOutput = true
            conn.outputStream.use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
            }
            return conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 按规则上报一次（每天一次）。
     * - 开关关 → [Outcome.DISABLED]，不发任何请求；
     * - 今天已报过 → [Outcome.ALREADY_REPORTED]；
     * - 2xx → 记下今天日期，[Outcome.REPORTED]；
     * - 非 2xx 或网络异常 → [Outcome.FAILED]，不记日期，下次再试。
     * 必须在后台线程调用（内部做网络 I/O）。
     */
    fun maybeReport(
        store: Store,
        appVersion: String,
        core: String,
        protocol: String,
        today: String = todayUtc(),
        nowSec: Long = System.currentTimeMillis() / 1000,
        post: (String, String) -> Int = ::postJson,
    ): Outcome {
        if (!isEnabled(store)) return Outcome.DISABLED
        if (store.getString(PREF_LAST_REPORT_DATE, null) == today) {
            return Outcome.ALREADY_REPORTED
        }
        val body = buildPayload(
            appVersion, core, normalizeProtocol(protocol), deviceId(store), nowSec
        )
        val code = try {
            post(REPORT_URL, body)
        } catch (_: Exception) {
            return Outcome.FAILED
        }
        if (code in 200..299) {
            store.putString(PREF_LAST_REPORT_DATE, today)
            return Outcome.REPORTED
        }
        return Outcome.FAILED
    }
}
