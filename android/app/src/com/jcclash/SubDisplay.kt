package com.jcclash

import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 订阅下拉菜单与节点卡片的纯展示逻辑（JVM 可单测）。
 *
 * 订阅名：按 host 认自家订阅（圣何塞 / 云悠 / TT / 家宽 / 机场），
 * 不认的直接用存下来的名字。
 * 链接：只在确认删除这类地方展示，且账号密码那段打码（****），
 * 只显域名和路径；下拉菜单的行里根本不显示链接。
 * 剩余流量 / 到期日：取订阅服务器回的 subscription-userinfo 头
 * （upload/download/total/expire），服务器不给就显示“未提供”——
 * 自家订阅服务器不发这个头，只有机场这类标准订阅后端会发，
 * 不编数字。
 * 上次更新时间：订阅文件 sub_<i>.yaml 的修改时间。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SubDisplay private constructor() {

    /** subscription-userinfo 头解析结果（字节数；expire 为秒级时间戳，0=没有）。 */
    class UserInfo(
        @JvmField val upload: Long,
        @JvmField val download: Long,
        @JvmField val total: Long,
        @JvmField val expire: Long
    )

    companion object {
        /** 自家订阅 host → 菜单里显示的名字。 */
        private val KNOWN_NAMES: Map<String, String> = mapOf(
            "sanjose.jian.loc.cc" to "圣何塞订阅",
            "yunyoo.jian.loc.cc" to "云悠订阅",
            "tt.jian.loc.cc" to "TT订阅",
            "aged-field-h8bstb4p.sin.unikraft.app" to "家宽订阅",
            "dl.7800000.xyz" to "机场订阅"
        )

        /** 订阅名：先按链接的 host 认自家订阅，不认的用存下来的名字。 */
        @JvmStatic
        fun displayName(storedName: String?, url: String?): String {
            if (!url.isNullOrEmpty()) {
                try {
                    val host = URL(url).host?.lowercase(Locale.US)
                    val known = KNOWN_NAMES[host]
                    if (known != null) return known
                } catch (ignored: Exception) {
                }
            }
            if (!storedName.isNullOrEmpty()) return storedName
            return "订阅"
        }

        /**
         * 链接打码：有账号密码（userinfo）时那段换成 ****，只留
         * 域名和路径；本来就没账号密码的原样返回；解析失败的按
         * 正则把 "://...@" 那段盖掉，绝不明文摆出来。
         */
        @JvmStatic
        fun maskUrl(url: String?): String {
            if (url.isNullOrEmpty()) return ""
            try {
                val u = URL(url)
                if (u.userInfo.isNullOrEmpty()) return url
                val sb = StringBuilder()
                sb.append(u.protocol).append("://****@").append(u.host)
                if (u.port != -1) sb.append(":").append(u.port)
                sb.append(u.path)
                if (u.query != null) sb.append("?").append(u.query)
                return sb.toString()
            } catch (e: Exception) {
                return url.replace(Regex("://[^/@]+@"), "://****@")
            }
        }

        /**
         * 解析 subscription-userinfo 头：
         * "upload=123; download=456; total=789; expire=1700000000"。
         * 头为空、一个键都不认时返回 null；缺的字段按 0 算。
         */
        @JvmStatic
        fun parseUserInfo(header: String?): UserInfo? {
            if (header.isNullOrBlank()) return null
            var upload = 0L
            var download = 0L
            var total = 0L
            var expire = 0L
            var seen = false
            for (part in header.split(";")) {
                val kv = part.trim().split("=", limit = 2)
                if (kv.size != 2) continue
                val v = kv[1].trim().toLongOrNull() ?: continue
                when (kv[0].trim().lowercase(Locale.US)) {
                    "upload" -> { upload = v; seen = true }
                    "download" -> { download = v; seen = true }
                    "total" -> { total = v; seen = true }
                    "expire" -> { expire = v; seen = true }
                }
            }
            return if (seen) UserInfo(upload, download, total, expire) else null
        }

        /** 剩余流量文案：total>0 才有，否则返回 null（调用方不显示这一段）。 */
        @JvmStatic
        fun remainingText(info: UserInfo?): String? {
            if (info == null || info.total <= 0) return null
            val left = info.total - info.upload - info.download
            return "剩余 " + formatGb(if (left < 0) 0 else left)
        }

        /** 到期日文案：expire>0 才有，否则返回 null。 */
        @JvmStatic
        fun expireText(info: UserInfo?): String? {
            if (info == null || info.expire <= 0) return null
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            return "到期 " + fmt.format(Date(info.expire * 1000))
        }

        /** 字节数 → GB 文案：10GB 以上取整（如 642GB），以下留一位小数。 */
        @JvmStatic
        fun formatGb(bytes: Long): String {
            val gb = bytes / 1024.0 / 1024.0 / 1024.0
            return if (gb >= 10) {
                String.format(Locale.US, "%.0fGB", gb)
            } else {
                var s = String.format(Locale.US, "%.1fGB", gb)
                if (s.endsWith(".0GB")) s = s.substring(0, s.length - 4) + "GB"
                s
            }
        }

        /** 上次更新的相对时间：刚刚 / X 分钟前 / X 小时前 / MM-dd HH:mm。 */
        @JvmStatic
        fun relativeUpdateTime(mtimeMs: Long, nowMs: Long): String {
            val diff = nowMs - mtimeMs
            if (diff < 60_000L) return "刚刚"
            if (diff < 3_600_000L) return "${diff / 60_000L} 分钟前"
            if (diff < 86_400_000L) return "${diff / 3_600_000L} 小时前"
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)
            return fmt.format(Date(mtimeMs))
        }

        /**
         * 下拉菜单里一行的小字：
         * “4 个节点 · 剩余 206GB · 2 小时前更新”
         * “25 个节点 · 到期 2027-01-01 · 2 小时前更新”
         * “10 个节点 · 12-21 09:00 更新”（服务器没给流量头时）
         * mtimeMs<=0（没更新过）时不带更新时间那段。
         */
        @JvmStatic
        fun buildSubLine(
            nodeCount: Int,
            info: UserInfo?,
            mtimeMs: Long,
            nowMs: Long
        ): String {
            val parts = ArrayList<String>()
            parts.add("$nodeCount 个节点")
            remainingText(info)?.let { parts.add(it) }
            expireText(info)?.let { parts.add(it) }
            if (mtimeMs > 0) {
                parts.add(relativeUpdateTime(mtimeMs, nowMs) + "更新")
            }
            return parts.joinToString(" · ")
        }

        /**
         * 节点卡片的副标题：按名字识别出的地区（如 美国 / 新加坡）；
         * 认不出来返回 ""（调用方隐藏副标题那行，不编 IP、不编流量）。
         */
        @JvmStatic
        fun nodeSubtitle(name: String): String {
            return RegionUtil.detect(name)?.label ?: ""
        }
    }
}
