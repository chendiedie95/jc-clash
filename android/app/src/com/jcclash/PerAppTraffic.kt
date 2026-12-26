package com.jcclash

/**
 * 分应用流量排行（v2.3.5，纯逻辑）：
 *
 * 之前“分应用流量排行”只有排序与文本（HistoryReports.rankApps /
 * rankText），数据来源没接线——TrafficStats 只记 App 自身 UID
 * 的流量，各应用的量根本拿不到。现在接上系统统计：
 * Android 侧 PerAppTrafficReader 用 NetworkStatsManager 按 UID
 * 查各应用今天的上行/下行（需要用量访问权限，走系统授权流程），
 * 这里只做排行 + 文本 + 权限状态说明。
 *
 * 规矩：
 * - 拿不到用量访问权限时明确提示去系统设置里开，不编数字、
 *   不拿“本机总量按比例猜”之类假数据顶上去；
 * - 只统计本机各应用自己的流量（UID 口径），不看别人的、
 *   不上传、不联网；
 * - 读不到某个应用（系统没返回、UID 对不上包名）就跳过，
 *   不写 0 充数，排行里只放真实读到的数。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class PerAppTraffic private constructor() {

    /** 一个应用今天的流量（上行 + 下行都是系统 UID 计数的累计增量）。 */
    class AppUsage(
        /** 包名。 */
        @JvmField val pkg: String,
        /** 显示名（读不到就用包名）。 */
        @JvmField val label: String,
        /** Linux UID（多个包可能共用一个 UID）。 */
        @JvmField val uid: Int,
        @JvmField val up: Long,
        @JvmField val down: Long
    ) {
        fun total(): Long = up + down

        fun displayName(): String = if (label.isBlank()) pkg else label
    }

    /** 读取状态：就绪 / 没给用量访问权限 / 系统不支持 / 读到了但没数据。 */
    enum class State { READY, NO_PERMISSION, UNSUPPORTED, EMPTY }

    /** 一次读取的结果。 */
    class Result(
        @JvmField val state: State,
        /** 按总量倒序排好的应用（READY 时才有内容）。 */
        @JvmField val rows: List<AppUsage>,
        /** 给界面显示的说明（没权限 / 没数据时用）。 */
        @JvmField val note: String
    )

    companion object {
        /** 排行默认取前几名。 */
        const val DEFAULT_LIMIT = 10

        /** 按总量从大到小排，取前 limit 名；0 或负数的跳过（读不到不充数）。 */
        @JvmStatic
        fun rank(usage: List<AppUsage>, limit: Int): List<AppUsage> {
            val sorted = usage.filter { it.total() > 0 }
                .sortedByDescending { it.total() }
            val n = if (limit <= 0) DEFAULT_LIMIT else limit
            return if (sorted.size <= n) sorted else sorted.subList(0, n)
        }

        /** 排行显示文本（中文，一行一个应用）。 */
        @JvmStatic
        fun rankText(rows: List<AppUsage>): String {
            if (rows.isEmpty()) return emptyText()
            val sb = StringBuilder()
            var i = 1
            for (r in rows) {
                sb.append(i).append(". ").append(r.displayName()).append("：")
                    .append("上行 ").append(TrafficStats.formatBytes(r.up))
                    .append(" · 下行 ").append(TrafficStats.formatBytes(r.down))
                    .append("\n")
                i++
            }
            return sb.toString()
        }

        /** 没给用量访问权限时的提示（只说明去哪开，不编数字）。 */
        @JvmStatic
        fun noPermissionText(): String {
            return "需要用量访问权限才能统计各应用流量：请在系统设置里允许 " +
                "JCGo 查看应用用量，之后回来点刷新。统计只读本机用量，不上传。"
        }

        /** 读到了但今天还没产生流量的提示。 */
        @JvmStatic
        fun emptyText(): String {
            return "今天各应用还没产生可统计的流量"
        }

        /** 系统不支持时的提示（用量统计接口不可用）。 */
        @JvmStatic
        fun unsupportedText(): String {
            return "这台手机不支持按应用统计流量（系统接口不可用）"
        }

        /** 按读取状态拼最终展示文本。 */
        @JvmStatic
        fun displayText(result: Result): String {
            return when (result.state) {
                State.READY -> rankText(result.rows)
                State.NO_PERMISSION -> noPermissionText()
                State.UNSUPPORTED -> unsupportedText()
                State.EMPTY -> emptyText()
            }
        }
    }
}
