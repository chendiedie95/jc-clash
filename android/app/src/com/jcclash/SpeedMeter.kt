package com.jcclash

/**
 * 通知栏实时速度（v2.3.4 追加⑨，安卓端对应 Windows 托盘实时速度）。
 *
 * Windows 端托盘实时速度是 Windows 版的功能；安卓端对应做通知栏
 * 常驻通知里的实时速度：上下行分开显示，如“↑ 12 KB/s ↓ 340 KB/s”。
 *
 * 做法：每 2 秒取一次累计流量（核心 getTraffic / 系统累计），
 * 本类算出每秒速率并做平滑（EMA，新采样占 40%），抖动大的瞬间
 * 不会让通知数字乱跳；通知本身仍由 MiniVpnService 每 2 秒刷新。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SpeedMeter() {

    /** 平滑后的实时速率（字节/秒）。 */
    class Rates(
        @JvmField val upBps: Long,
        @JvmField val downBps: Long
    ) {
        /** 通知栏显示文本：上下行分开。 */
        fun displayText(): String {
            return "↑ " + formatRate(upBps) + " ↓ " + formatRate(downBps)
        }
    }

    companion object {
        /** 平滑系数：新采样占 40%。 */
        const val SMOOTH_ALPHA = 0.4

        /** 速率格式化：B/s、KB/s、MB/s。 */
        @JvmStatic
        fun formatRate(bps: Long): String {
            if (bps < 0) return "0 B/s"
            return when {
                bps < 1024 -> "$bps B/s"
                bps < 1024 * 1024 -> "%.1f KB/s".format(bps / 1024.0)
                else -> "%.2f MB/s".format(bps / 1024.0 / 1024.0)
            }
        }

        /**
         * 由两次累计值算速率（纯函数，可单测）：
         * 累计倒退（核心重启）时按当前值当新增量，不算负数。
         */
        @JvmStatic
        fun rateFrom(
            prevUp: Long, prevDown: Long, prevMs: Long,
            up: Long, down: Long, nowMs: Long
        ): Rates {
            if (nowMs <= prevMs) return Rates(0, 0)
            val dt = (nowMs - prevMs) / 1000.0
            val dUp = if (up >= prevUp) up - prevUp else up
            val dDown = if (down >= prevDown) down - prevDown else down
            return Rates((dUp / dt).toLong(), (dDown / dt).toLong())
        }

        /** EMA 平滑：旧值 60% + 新值 40%。 */
        @JvmStatic
        fun smooth(prev: Long, cur: Long): Long {
            if (prev < 0) return cur
            return (prev * (1 - SMOOTH_ALPHA) + cur * SMOOTH_ALPHA).toLong()
        }
    }

    private var prevUp = -1L
    private var prevDown = -1L
    private var prevMs = -1L
    private var smoothUp = -1L
    private var smoothDown = -1L

    /** 喂一次累计值，返回平滑后的实时速率。 */
    @Synchronized
    fun sample(upTotal: Long, downTotal: Long, nowMs: Long): Rates {
        if (prevMs < 0) {
            prevUp = upTotal
            prevDown = downTotal
            prevMs = nowMs
            smoothUp = 0
            smoothDown = 0
            return Rates(0, 0)
        }
        val r = rateFrom(prevUp, prevDown, prevMs, upTotal, downTotal, nowMs)
        prevUp = upTotal
        prevDown = downTotal
        prevMs = nowMs
        smoothUp = smooth(smoothUp, r.upBps)
        smoothDown = smooth(smoothDown, r.downBps)
        return Rates(smoothUp, smoothDown)
    }

    @Synchronized
    fun reset() {
        prevUp = -1L
        prevDown = -1L
        prevMs = -1L
        smoothUp = -1L
        smoothDown = -1L
    }
}
