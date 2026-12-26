package com.jcclash

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 订阅拉取失败提醒（纯逻辑；通知在 SubUpdateService 发）。
 *
 * 订阅自动更新失败（拉不到、401、解析失败）时发一条通知，告诉用户
 * 是哪个订阅失败了、什么原因；连续失败不刷屏，一天同一个订阅最多
 * 报一次（调用方把“订阅 key + 日期”记进 prefs 的集合里）。
 * 成功一次后当天的失败标记由调用方清掉（下次失败重新提醒）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SubFailureAlert private constructor() {

    companion object {
        /** prefs 里记“今天已提醒过”的集合 key。 */
        const val PREF_NOTIFIED = "sub_fail_notified"

        /** 今天的日期字符串（yyyy-MM-dd）。 */
        @JvmStatic
        fun dayOf(nowMs: Long): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
        }

        /** 订阅的去重 key：名字（没有名字就用链接的 host 部分）。 */
        @JvmStatic
        fun subKey(name: String?, url: String?): String {
            if (!name.isNullOrBlank()) return name
            if (url.isNullOrBlank()) return "订阅"
            return try {
                java.net.URL(url).host
            } catch (e: Exception) {
                url.take(40)
            }
        }

        /** “订阅 key + 日期”的标记。 */
        @JvmStatic
        fun notifyKey(subKey: String, day: String): String = "$subKey|$day"

        /** 今天这个订阅还没提醒过 → 该发通知。 */
        @JvmStatic
        fun shouldNotify(notified: Set<String>, subKey: String, day: String): Boolean {
            return !notified.contains(notifyKey(subKey, day))
        }

        /** 只留今天的标记（集合越攒越大之前先清掉旧日期的）。 */
        @JvmStatic
        fun prune(notified: Set<String>, today: String): Set<String> {
            val out = HashSet<String>()
            for (k in notified) {
                if (k.endsWith("|$today")) out.add(k)
            }
            return out
        }

        /**
         * 失败原因 → 人话（按 SubFetcher / SubParser 抛出的信息分类）。
         * 401/403/404 直接报状态码；域名解析失败、连接超时、解析失败
         * 各归一类；认不出来的原样兜底。
         */
        @JvmStatic
        fun reasonFor(message: String?): String {
            val m = message ?: ""
            return when {
                m.contains("401") -> "账号密码不对（401）"
                m.contains("403") -> "没有权限（403）"
                m.contains("404") -> "订阅不存在（404）"
                m.contains("UnknownHost") || m.contains("Unable to resolve") ->
                    "域名解析失败（网络不通）"
                m.contains("SocketTimeout") || m.contains("timed out") ||
                    m.contains("连接超时") -> "连接超时"
                m.contains("ConnectException") || m.contains("Connection refused") ||
                    m.contains("Network is unreachable") -> "连不上订阅服务器"
                m.contains("没有可用节点") -> "订阅里没有可用节点"
                m.contains("解析") -> "订阅解析失败"
                m.isBlank() -> "拉取失败"
                else -> "拉取失败：$m"
            }
        }
    }
}
