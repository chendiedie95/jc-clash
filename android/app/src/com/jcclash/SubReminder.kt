package com.jcclash

/**
 * 订阅到期 / 流量提醒（纯逻辑；通知在 SubUpdateService / MainActivity 发）。
 *
 * 订阅信息来自 subscription-userinfo 头（SubFetcher 下载时取、
 * SubStore 按订阅记下）：`upload=…; download=…; total=…; expire=…`
 * （upload/download/total 是字节数，expire 是 Unix 秒）。
 * - 到期前 3 天提醒一次；
 * - 剩余流量不到 10% 提醒一次；
 * - 没有这些信息的订阅不提醒，别瞎报。
 * “各提醒一次”靠调用方把已提醒的标记（到期日 / 总流量值）存进
 * prefs，下次同一订阅、同一到期日/总量不再重复提醒；续费/换套餐
 * 后值变了，标记对不上就重新提醒。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SubReminder private constructor() {

    /** 解析出的订阅用量信息（total/expire 为 -1 表示头里没有）。 */
    class Userinfo(
        /** 总流量字节（-1 = 未知）。 */
        @JvmField val total: Long,
        /** 已用流量字节（upload + download）。 */
        @JvmField val used: Long,
        /** 到期 Unix 秒（-1 = 未知）。 */
        @JvmField val expireSec: Long
    )

    /** 检查结果：哪项该提醒 + 展示用的剩余量。 */
    class Check(
        /** 到期提醒该不该发。 */
        @JvmField val expireDue: Boolean,
        /** 流量提醒该不该发。 */
        @JvmField val trafficDue: Boolean,
        /** 到期还剩多少毫秒（null = 未知；<=0 = 已到期）。 */
        @JvmField val expireRemainingMs: Long?,
        /** 剩余流量比例（null = 未知）。 */
        @JvmField val remainingPct: Double?
    )

    companion object {
        /** 到期前多少毫秒开始提醒：3 天。 */
        const val EXPIRE_WARN_MS = 3L * 24 * 3600 * 1000

        /** 剩余流量不到这个比例提醒：10%。 */
        const val TRAFFIC_WARN_REMAIN = 0.10

        /**
         * 解析 subscription-userinfo 头；头为空、解析不出 total 与
         * expire 任何一个时返回 null（调用方不提醒）。
         */
        @JvmStatic
        fun parseUserinfo(header: String?): Userinfo? {
            if (header.isNullOrBlank()) return null
            var total = -1L
            var up = -1L
            var down = -1L
            var expire = -1L
            for (part in header.split(";")) {
                val kv = part.split("=", limit = 2)
                if (kv.size != 2) continue
                val v = kv[1].trim().toLongOrNull() ?: continue
                when (kv[0].trim().lowercase()) {
                    "total" -> total = v
                    "upload" -> up = v
                    "download" -> down = v
                    "expire" -> expire = v
                }
            }
            if (total < 0 && expire < 0) return null
            val used = maxOf(0L, up) + maxOf(0L, down)
            return Userinfo(total, used, expire)
        }

        /** 按当前时间算哪项该提醒（去重标记由调用方管）。 */
        @JvmStatic
        fun check(info: Userinfo?, nowMs: Long): Check {
            if (info == null) return Check(false, false, null, null)
            val expRem = if (info.expireSec > 0) info.expireSec * 1000 - nowMs else null
            val expireDue = expRem != null && expRem <= EXPIRE_WARN_MS
            val remainPct = if (info.total > 0) {
                (info.total - info.used).toDouble() / info.total
            } else {
                null
            }
            val trafficDue = remainPct != null && remainPct < TRAFFIC_WARN_REMAIN
            return Check(expireDue, trafficDue, expRem, remainPct)
        }

        /** 到期提醒文案：已到期 / 还剩 X 天（向上取整，最少 1 天）。 */
        @JvmStatic
        fun expireText(remainingMs: Long): String {
            if (remainingMs <= 0) return "已到期"
            val days = (remainingMs + 24 * 3600 * 1000 - 1) / (24 * 3600 * 1000)
            return "还有 $days 天到期"
        }

        /** 流量提醒文案：剩余百分比取整。 */
        @JvmStatic
        fun trafficText(remainingPct: Double): String {
            val pct = (remainingPct * 100).toInt()
            return "剩余流量不足 10%（还剩 $pct%）"
        }
    }
}
