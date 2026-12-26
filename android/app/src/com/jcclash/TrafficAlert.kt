package com.jcclash

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 流量提醒：本月流量用到阈值就提醒一次。
 *
 * 分母是用户自己设的本月流量上限（GB），阈值默认 80%，都存在
 * SharedPreferences（traffic_cap_gb / traffic_threshold_pct）。
 * 同一个月只提醒一次（traffic_alerted_month 记 "yyyy-MM"），
 * 提醒只在 App 内 + 通知栏，不上传。
 * 纯 Kotlin，不依赖 Android API，可 JVM 单测；发通知在
 * TrafficAlertNotifier 里（要 Context）。
 */
class TrafficAlert private constructor() {

    companion object {
        /** 默认阈值：用到上限的 80% 就提醒。 */
        const val DEFAULT_THRESHOLD_PCT = 80

        /** 本月已用占比（0..100+，取整）；capBytes <= 0 表示没设上限，返回 -1。 */
        @JvmStatic
        fun percentUsed(monthBytes: Long, capBytes: Long): Int {
            if (capBytes <= 0) return -1
            if (monthBytes <= 0) return 0
            return ((monthBytes * 100L) / capBytes).toInt()
        }

        /** 是否该提醒：设了上限、本月还没提醒过、已到阈值。 */
        @JvmStatic
        fun shouldAlert(
            monthBytes: Long,
            capBytes: Long,
            thresholdPct: Int,
            alertedMonth: String?,
            currentMonth: String
        ): Boolean {
            if (capBytes <= 0) return false
            if (alertedMonth != null && alertedMonth == currentMonth) return false
            val pct = percentUsed(monthBytes, capBytes)
            return pct >= thresholdPct
        }

        /** 月份键 "yyyy-MM"（提醒去重用）。 */
        @JvmStatic
        fun monthKey(nowMs: Long): String {
            return SimpleDateFormat("yyyy-MM", Locale.US).format(Date(nowMs))
        }

        /** GB → 字节（上限输入是 GB，内部按字节算）。 */
        @JvmStatic
        fun gbToBytes(gb: Double): Long {
            if (gb <= 0) return 0
            return (gb * 1024 * 1024 * 1024).toLong()
        }
    }
}
