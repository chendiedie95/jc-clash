package com.jcclash

/**
 * SSID 自动开关（v2.3.4 追加⑩）：到家连 Wi-Fi 自动关，出门自动开。
 *
 * 规则（用户在“更多”里设家里 Wi-Fi 名字，可填多个）：
 * - 连上家里 Wi-Fi → 自动关代理（家里网络不用代理）；
 * - 离开家里 Wi-Fi（连上别的 Wi-Fi 或用流量）→ 自动开代理；
 * - 没连 Wi-Fi（纯流量）时也算“出门”，自动开；
 * - 两个开关各自独立：只开了“到家关”，出门不自动开；反之亦然；
 * - 用户 10 分钟内手动点过开关就不自动动（刚手动点的别马上
 *   被自动逻辑翻回去）。
 *
 * SSID 读取：Android 10+ 拿当前 Wi-Fi SSID 要位置权限
 * （ACCESS_FINE_LOCATION）；没给权限时读不到 SSID，本功能
 * 不可用，界面上明确说，不静默失效。
 * 桌面长按开关：走 App Shortcuts（AppShortcuts.kt），长按图标
 * 出“开关代理 / 切换节点”，与本功能是同一套开关入口。
 *
 * 纯 Kotlin（判定逻辑），可在 JVM 上单测；读 SSID 在 MainActivity。
 */
class SsidAuto private constructor() {
    companion object {
        /** prefs 键：家里 Wi-Fi 名字（逗号分隔，可填多个）。 */
        const val PREF_HOME_SSIDS = "home_ssids"

        /** prefs 键：到家自动关。 */
        const val PREF_HOME_OFF = "ssid_home_off"

        /** prefs 键：出门自动开。 */
        const val PREF_AWAY_ON = "ssid_away_on"

        /** 手动点过开关后多久内不自动动（毫秒）。 */
        const val MANUAL_COOLDOWN_MS = 10L * 60 * 1000

        /**
         * 判定想要的开关状态：
         * @param ssid 当前 Wi-Fi SSID（没连 Wi-Fi 或读不到为 null）
         * @param homeSsids 家里 Wi-Fi 名字列表
         * @param proxyOn 代理当前开着没有
         * @param lastManualMs 用户上次手动点开关的时间戳（0 = 没点过）
         * @return true=该开，false=该关，null=不用动
         */
        @JvmStatic
        fun desiredState(
            ssid: String?, homeSsids: List<String>,
            homeOff: Boolean, awayOn: Boolean,
            proxyOn: Boolean, lastManualMs: Long, nowMs: Long
        ): Boolean? {
            if (homeSsids.isEmpty()) return null
            if (lastManualMs > 0 && nowMs - lastManualMs < MANUAL_COOLDOWN_MS) {
                return null // 刚手动点过，别马上翻回去
            }
            val cleanSsid = ssid?.trim()?.removeSurrounding("\"") ?: ""
            val atHome = cleanSsid.isNotEmpty() && homeSsids.any {
                it.trim().equals(cleanSsid, ignoreCase = true)
            }
            if (atHome) {
                if (homeOff && proxyOn) return false
                return null
            }
            // 不在家（别的 Wi-Fi 或流量）：出门自动开
            if (awayOn && !proxyOn) return true
            return null
        }

        /** 家里 SSID 存取（prefs 文本，逗号分隔）。 */
        @JvmStatic
        fun parseSsids(text: String?): List<String> {
            if (text.isNullOrBlank()) return emptyList()
            return text.split(",").map { it.trim().removeSurrounding("\"") }
                .filter { it.isNotEmpty() }
        }

        @JvmStatic
        fun ssidsToStored(ssids: List<String>): String {
            return ssids.joinToString(",") { it.replace(",", "").trim() }
        }
    }
}
