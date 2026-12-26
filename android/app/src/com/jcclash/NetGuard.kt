package com.jcclash

import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本 App 自身联网守卫：白名单 + 联网记录。
 *
 * 只管本 App 自己发起的联网（安卓上管不了别的 App）：
 * 订阅更新、Geo 数据库、测延迟、出口查询、一键诊断。
 * 白名单里的地址才能连；白名单之外的地址一律拦下来，记一条
 * [已拦截]，界面上能看到。记录只存本机文件 netlog.txt，
 * 最多保留 200 条，不上传。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 由 NetGuard.java 迁移而来：类名、包名、公开接口不变。
 */
class NetGuard private constructor() {

    /** 白名单里的地址被拦下时抛这个异常，调用方按“已拦截”处理。 */
    class BlockedException(host: String?) : Exception("不在白名单，已拦截：$host")

    companion object {
        /** 固定白名单（小写 host）。订阅地址的 host 是用户输入的，动态放行。 */
        private val FIXED_HOSTS: Set<String> = setOf(
            // 测延迟：本机外部控制接口
            "127.0.0.1",
            "localhost",
            // 出口查询
            "ipinfo.io",
            // 出口 IP 归属多源回落（v2.3.7，照 FlClash 的 6 个源）
            "ip-api.com",
            "api.country.is",
            "api.ip.sb",
            "api.ipapi.is",
            "api.ipquery.io",
            "get.geojs.io",
            // 一键诊断用的网站
            "www.google.com",
            "www.youtube.com",
            "github.com",
            "www.cloudflare.com",
            "www.baidu.com",
            "www.netflix.com",
            "www.disneyplus.com",
            "speed.cloudflare.com",
            // Geo 数据库下载（目前内置不下载，留着备用）
            "objects.githubusercontent.com",
            // 核心更新镜像源（GitHub Pages 与 Vercel，jcgo-downloads 仓库）
            "chendiedie95.github.io",
            "jcgo-downloads.vercel.app",
            // 应用内自动更新：GitHub release 下载跳到这个地址
            "release-assets.githubusercontent.com",
            // 应用内自动更新：优先走自己域名下 APK
            "jian.loc.cc",
            // 应用内自动更新：首选下载源 jsDelivr
            "cdn.jsdelivr.net",
            "release.metacubex.one"
        )

        /** 当前订阅地址的 host（用户输入的才放行），由 SubFetcher 下载时登记。 */
        @Volatile
        private var subscriptionHost: String? = null

        /** 联网记录文件名与最多保留条数。 */
        const val LOG_FILE = "netlog.txt"
        const val KEEP_LINES = 200

        /** 登记当前订阅地址的 host（只放行用户自己输入的那一个）。 */
        @JvmStatic
        fun setSubscriptionHost(host: String?) {
            subscriptionHost = host?.lowercase(Locale.US)
        }

        /** 这个 host 在不在白名单里。 */
        @JvmStatic
        fun isAllowed(host: String?): Boolean {
            if (host == null || host.isEmpty()) return false
            var h = host.lowercase(Locale.US)
            if (h.startsWith("[")) h = h.substring(1)
            if (h.endsWith("]")) h = h.substring(0, h.length - 1)
            if (FIXED_HOSTS.contains(h)) return true
            return subscriptionHost != null && subscriptionHost == h
        }

        /** 检查一个 host，不在白名单就抛 BlockedException。 */
        @JvmStatic
        @Throws(BlockedException::class)
        fun check(host: String?) {
            if (!isAllowed(host)) throw BlockedException(host)
        }

        /** 记一条联网记录（dir 为 null 时不写盘）。 */
        @JvmStatic
        @Synchronized
        fun record(dir: File?, category: String, host: String, note: String?) {
            if (dir == null) return
            try {
                if (!dir.exists()) dir.mkdirs()
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val line = ts + " " + category + " " + host +
                    if (note.isNullOrEmpty()) "" else " " + note
                val f = File(dir, LOG_FILE)
                val lines = readAll(f).toMutableList()
                lines.add(line)
                while (lines.size > KEEP_LINES) lines.removeAt(0)
                val sb = StringBuilder()
                for (l in lines) sb.append(l).append("\n")
                FileOutputStream(f).use { fos ->
                    fos.write(sb.toString().toByteArray(Charsets.UTF_8))
                }
            } catch (ignored: Exception) {
                // 记录失败不影响联网本身
            }
        }

        /** 记一条拦截记录。 */
        @JvmStatic
        fun recordBlocked(dir: File?, category: String, host: String) {
            record(dir, category, host, "[已拦截]不在白名单")
        }

        /** 读最近 n 条记录（时间正序）。 */
        @JvmStatic
        @Synchronized
        fun readRecent(dir: File?, n: Int): List<String> {
            val all = readAll(if (dir == null) null else File(dir, LOG_FILE))
            if (all.size <= n) return all
            return ArrayList(all.subList(all.size - n, all.size))
        }

        /** 被拦截过的次数。 */
        @JvmStatic
        @Synchronized
        fun countBlocked(dir: File?): Int {
            var c = 0
            for (l in readAll(if (dir == null) null else File(dir, LOG_FILE))) {
                if (l.contains("[已拦截]")) c++
            }
            return c
        }

        /** 白名单说明（供界面显示）。 */
        @JvmStatic
        fun whitelistText(): String {
            return "只允许：你输入的订阅地址、出口查询（ipinfo.io 与 " +
                "ip-api.com、api.country.is、api.ip.sb、api.ipapi.is、" +
                "api.ipquery.io、get.geojs.io 六个备用源）、" +
                "诊断用的网站（Google/YouTube/GitHub/Cloudflare/百度/" +
                "Netflix/Disney+）、核心更新查 github.com、新版信息与核心文件" +
                "按 GitHub Pages、GitHub、Vercel 三个源回落、应用更新查 " +
                "github.com 并从 release-assets.githubusercontent.com 下载、" +
                "127.0.0.1（本机测延迟）。" +
                "其他地址一律拦截并记在这里。只管本 App 自己的联网，" +
                "管不了别的 App。"
        }

        private fun readAll(f: File?): List<String> {
            val lines = ArrayList<String>()
            try {
                if (f == null || !f.exists()) return lines
                // 显式 UTF-8：记录里有中文，不能跟 JVM 默认编码
                f.bufferedReader(Charsets.UTF_8).useLines { seq ->
                    lines.addAll(seq)
                }
            } catch (ignored: Exception) {
            }
            return lines
        }
    }
}
