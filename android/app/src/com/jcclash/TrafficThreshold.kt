package com.jcclash

/**
 * 按流量阈值自动切节点（v2.3.4 追加⑦）。
 *
 * 当前节点今天用了超过阈值（比如 500MB）就自动换下一个节点，
 * 免得单个节点流量跑爆被限速；与 AutoOps/定时测速联动：
 * 定时测速轮到时顺便检查一次阈值，到了就切（切完记一笔，
 * 当天同一节点只切一次，不来回跳）。
 *
 * 用量来源：NodeTraffic.Tracker.today（按节点看流量，当天累计）。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class TrafficThreshold private constructor() {
    companion object {
        /** prefs 键：阈值（MB，0 = 不启用）。 */
        const val PREF_THRESHOLD_MB = "node_traffic_threshold_mb"

        /** 默认阈值（MB；0 表示默认不开，用户在“更多”里设）。 */
        const val DEFAULT_THRESHOLD_MB = 0L

        /** 阈值上限（MB，避免手滑填个天文数字）。 */
        const val MAX_THRESHOLD_MB = 102400L

        @JvmStatic
        fun clampThresholdMb(mb: Long): Long {
            return when {
                mb < 0 -> 0L
                mb > MAX_THRESHOLD_MB -> MAX_THRESHOLD_MB
                else -> mb
            }
        }

        /** MB 转字节。 */
        @JvmStatic
        fun mbToBytes(mb: Long): Long = clampThresholdMb(mb) * 1024L * 1024L

        /**
         * 该不该切：阈值开了、且当前节点今天用量（上行+下行）达到阈值。
         * todayBytes 是 NodeTraffic 当天该节点的上行+下行。
         */
        @JvmStatic
        fun shouldSwitch(todayBytes: Long, thresholdMb: Long): Boolean {
            if (thresholdMb <= 0) return false
            return todayBytes >= mbToBytes(thresholdMb)
        }

        /**
         * 挑下一个节点：用量最少的那个（排除当前节点与“自动选择”）；
         * 没用量数据的挑第一个；都没有返回 null（不切）。
         */
        @JvmStatic
        fun pickNext(
            current: String,
            todayByNode: Map<String, Long>
        ): String? {
            var best: String? = null
            var bestBytes = Long.MAX_VALUE
            for ((name, bytes) in todayByNode) {
                if (name == current || name == ConfigGen.AUTO_GROUP_NAME) continue
                if (bytes < bestBytes) { best = name; bestBytes = bytes }
            }
            return best
        }

        /** 阈值显示文本（中文）。 */
        @JvmStatic
        fun thresholdText(thresholdMb: Long): String {
            if (thresholdMb <= 0) return "未开启（设个 MB 数就启用）"
            return if (thresholdMb >= 1024) {
                "单个节点每天用满 %.1f GB 自动换下一个".format(thresholdMb / 1024.0)
            } else {
                "单个节点每天用满 $thresholdMb MB 自动换下一个"
            }
        }

        /** 切节点通知文本。 */
        @JvmStatic
        fun switchText(from: String, to: String, usedBytes: Long): String {
            return "节点「$from」今天已用 " + TrafficStats.formatBytes(usedBytes) +
                "，达到阈值，已自动换到「$to」"
        }
    }
}
