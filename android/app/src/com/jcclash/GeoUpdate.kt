package com.jcclash

import java.io.File

/**
 * 地理数据库内置 + 自动更新（v2.3.7，第 3 项；照 FlClash 的做法）。
 *
 * FlClash 的做法：GEOIP.metadb + GEOSITE.dat 直接打进 APK
 * （约 14MB）开箱即用，再从 MetaCubeX/meta-rules-dat 的
 * releases/download/latest/ 后台自动更新。
 *
 * JCGo 的现状（诚实记录）：这套接线 v2.3.4/v2.3.5 已经搭好了，
 * 本版不是从零新建，而是补齐门面 + 校验口子：
 * - 内置：app/assets/geosite.dat（精简版约 0.2MB）+ geoip.metadb
 *   （精简版约 0.4MB）随 APK 打包，构建时校验存在 + 大小 + sha256
 *   （build.sh 的 geo data check）；启动时 GeoData.ensureFiles
 *   拷到 home 目录，核心启动自动读。精简版与 Windows v2.3.7 同款：
 *   geoip-lite.metadb 是 MetaCubeX 官方 lite（哈希与发布页的
 *   geoip-lite.metadb.sha256sum 一致），geosite-jcgo-lite.dat 是
 *   官方 geosite-lite.dat + 从完整版补的 CATEGORY-ADS-ALL；
 *   完整版由每天的规则更新自动拉回（哈希比对、不一样才下载）。
 * - 自动更新：每天一次定时检查已接线（MainActivity 启动时
 *   RuleUpdateScheduler.schedule → 每天 AlarmManager →
 *   RuleUpdateService → RuleUpdate.update），按当前规则源
 *   （默认 MetaCubeX/meta-rules-dat）拉 latest release，
 *   用上游 .sha256sum 比对、不一样才下载，下载完再验一次哈希，
 *   失败保留旧文件、绝不拿半截文件顶上去。
 *
 * 本文件是这套接线的门面：源地址、检查间隔、该不该查、
 * 内置文件状态，都从这里取，界面/诊断不用再去翻 RuleSources
 * 和 RuleUpdate 的内部常量。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class GeoUpdate private constructor() {

    /** 一次更新检查的计划：要拉哪几个文件。 */
    class FilePlan(
        @JvmField val name: String,
        @JvmField val url: String,
        @JvmField val shaUrl: String
    )

    companion object {
        /** 地理数据库的上游（与 FlClash 同源）。 */
        const val META_REPO = "MetaCubeX/meta-rules-dat"

        /** latest release 的下载基址（FlClash 用的就是这个形式）。 */
        const val LATEST_BASE =
            "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/"

        /** 检查间隔：每天一次（与 RuleUpdateScheduler 一致）。 */
        const val CHECK_INTERVAL_MS = 24 * 3600 * 1000L

        /** geosite.dat 的下载地址。 */
        @JvmStatic
        fun geositeUrl(): String = LATEST_BASE + GeoData.GEOSITE_FILE

        /** geoip.metadb 的下载地址。 */
        @JvmStatic
        fun geoipUrl(): String = LATEST_BASE + GeoData.GEOIP_FILE

        /** 某个文件的 .sha256sum 地址（上游公布的哈希文件）。 */
        @JvmStatic
        fun shaUrlFor(fileName: String): String = LATEST_BASE + fileName + ".sha256sum"

        /** 这个地址是不是 meta-rules-dat 的 latest 下载地址。 */
        @JvmStatic
        fun isMetaRulesDatUrl(url: String?): Boolean {
            if (url == null) return false
            return url.startsWith(LATEST_BASE)
        }

        /** 本次要检查的两个文件（geosite.dat + geoip.metadb）。 */
        @JvmStatic
        fun filePlans(): List<FilePlan> {
            return listOf(
                FilePlan(
                    GeoData.GEOSITE_FILE, geositeUrl(),
                    shaUrlFor(GeoData.GEOSITE_FILE)
                ),
                FilePlan(
                    GeoData.GEOIP_FILE, geoipUrl(),
                    shaUrlFor(GeoData.GEOIP_FILE)
                )
            )
        }

        /** 该不该查一次更新（24 小时口径，复用 SyncShare 的判定）。 */
        @JvmStatic
        fun shouldCheck(lastCheckMs: Long, nowMs: Long): Boolean {
            return SyncShare.shouldCheckGeo(lastCheckMs, nowMs)
        }

        /** 内置文件（assets 拷到 home 目录后）的状态说明。 */
        @JvmStatic
        fun bundledStatus(homeDir: File?): String {
            if (homeDir == null) return "内置地理数据库：未就绪（目录未知）"
            val geoOk = GeoData.isValid(File(homeDir, GeoData.GEOSITE_FILE))
            val ipOk = GeoData.isValid(File(homeDir, GeoData.GEOIP_FILE))
            return when {
                geoOk && ipOk -> "内置地理数据库：就绪（geosite.dat + geoip.metadb）"
                !geoOk && !ipOk -> "内置地理数据库：缺失，分流规则用保底规则"
                !geoOk -> "内置地理数据库：geosite.dat 缺失或损坏"
                else -> "内置地理数据库：geoip.metadb 缺失或损坏"
            }
        }

        /** 自动更新的状态说明（诊断页显示）。 */
        @JvmStatic
        fun autoUpdateStatus(lastCheckMs: Long, nowMs: Long): String {
            if (lastCheckMs <= 0L) return "地理数据库自动更新：还没检查过，下次启动时代理前检查"
            if (shouldCheck(lastCheckMs, nowMs)) return "地理数据库自动更新：到检查时间了"
            val hours = (CHECK_INTERVAL_MS - (nowMs - lastCheckMs)) / 3600000L
            return "地理数据库自动更新：每天检查一次，约 ${hours} 小时后下次检查"
        }
    }
}
