package com.jcclash

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import java.util.Calendar

/**
 * 分应用流量排行的系统数据来源（v2.3.5）：
 *
 * 用系统 NetworkStatsManager 按 UID 查各应用今天的上行/下行：
 * - 需要用量访问权限（PACKAGE_USAGE_STATS）：走系统授权流程，
 *   在设置里由用户自己开；没开时明确提示，不编数字；
 * - Wi-Fi 与 VPN 走 null subscriberId 查；移动网络要 subscriberId，
 *   拿不到（没电话权限）就跳过移动明细，并在说明里写清，
 *   不把 Wi-Fi 的数当成全部；
 * - 多个包共用一个 UID 时按 UID 合并，显示名用第一个包的，
 *   后面注明“等 N 个应用”，不重复算；
 * - 只统计本机各应用自己的流量，不看别人的、不上传、不联网。
 *
 * 注意：TrafficStats.getUidRxBytes 只能查 App 自身 UID，
 * 查别的 UID 一律返回 -1，所以必须走 NetworkStatsManager。
 */
class PerAppTrafficReader private constructor() {

    companion object {
        /** 有没有用量访问权限（AppOpsManager 的 GET_USAGE_STATS 开关）。 */
        @JvmStatic
        fun hasUsageAccess(ctx: Context): Boolean {
            return try {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
                val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager?
                    ?: return false
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(), ctx.packageName
                ) == AppOpsManager.MODE_ALLOWED
            } catch (e: Exception) {
                false
            }
        }

        /** 跳去系统设置开用量访问权限的 Intent（由用户自己点、自己开）。 */
        @JvmStatic
        fun usageAccessIntent(): Intent {
            return Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
        }

        /** 查今天各应用的流量排行（后台线程调用，阻塞式）。 */
        @JvmStatic
        fun readToday(ctx: Context): PerAppTraffic.Result {
            if (!hasUsageAccess(ctx)) {
                return PerAppTraffic.Result(
                    PerAppTraffic.State.NO_PERMISSION, emptyList(), ""
                )
            }
            return try {
                val nsm = ctx.getSystemService(Context.NETWORK_STATS_SERVICE)
                    as NetworkStatsManager? ?: return PerAppTraffic.Result(
                    PerAppTraffic.State.UNSUPPORTED, emptyList(), ""
                )
                val pm = ctx.packageManager
                val cal = Calendar.getInstance()
                cal.set(Calendar.HOUR_OF_DAY, 0)
                cal.set(Calendar.MINUTE, 0)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                val start = cal.timeInMillis
                val end = System.currentTimeMillis()
                // 包名 → UID（多包共用 UID 时后面合并）
                val apps = try {
                    pm.getInstalledApplications(PackageManager.GET_META_DATA)
                } catch (e: Exception) {
                    emptyList<ApplicationInfo>()
                }
                val uidToPkgs = HashMap<Int, MutableList<ApplicationInfo>>()
                for (app in apps) {
                    if (app.uid < 0) continue
                    uidToPkgs.getOrPut(app.uid) { ArrayList() }.add(app)
                }
                val subscriberId = cellularSubscriberId(ctx)
                var cellularSkipped = subscriberId == null
                val rows = ArrayList<PerAppTraffic.AppUsage>()
                for ((uid, pkgs) in uidToPkgs) {
                    var up = 0L
                    var down = 0L
                    var any = false
                    // Wi-Fi
                    val wifi = queryUid(nsm, ConnectivityManager.TYPE_WIFI, null, start, end, uid)
                    if (wifi != null) {
                        up += wifi[0]; down += wifi[1]; any = true
                    }
                    // VPN（走代理的流量会记在这里）
                    val vpn = queryUid(nsm, ConnectivityManager.TYPE_VPN, null, start, end, uid)
                    if (vpn != null) {
                        up += vpn[0]; down += vpn[1]; any = true
                    }
                    // 移动网络（subscriberId 拿不到就跳过，并注明）
                    if (subscriberId != null) {
                        val cell = queryUid(
                            nsm, ConnectivityManager.TYPE_MOBILE,
                            subscriberId, start, end, uid
                        )
                        if (cell != null) {
                            up += cell[0]; down += cell[1]; any = true
                        }
                    }
                    if (!any || (up <= 0 && down <= 0)) continue
                    val first = pkgs[0]
                    val label = try {
                        pm.getApplicationLabel(first).toString()
                    } catch (e: Exception) {
                        first.packageName
                    }
                    val shown = if (pkgs.size > 1) label + " 等 " + pkgs.size + " 个应用" else label
                    rows.add(
                        PerAppTraffic.AppUsage(
                            first.packageName, shown, uid, up, down
                        )
                    )
                }
                val ranked = PerAppTraffic.rank(rows, PerAppTraffic.DEFAULT_LIMIT)
                if (ranked.isEmpty()) {
                    PerAppTraffic.Result(PerAppTraffic.State.EMPTY, emptyList(), "")
                } else {
                    val note = if (cellularSkipped) {
                        "（移动网络明细未包含：拿不到手机卡标识，只统计了 Wi-Fi 与代理流量）"
                    } else ""
                    PerAppTraffic.Result(PerAppTraffic.State.READY, ranked, note)
                }
            } catch (e: SecurityException) {
                PerAppTraffic.Result(
                    PerAppTraffic.State.NO_PERMISSION, emptyList(), ""
                )
            } catch (e: Exception) {
                PerAppTraffic.Result(
                    PerAppTraffic.State.UNSUPPORTED, emptyList(), ""
                )
            }
        }

        /** 查一个 UID 在某个网络类型、时间段内的上行/下行；查不到返回 null。 */
        private fun queryUid(
            nsm: NetworkStatsManager, networkType: Int, subscriberId: String?,
            start: Long, end: Long, uid: Int
        ): LongArray? {
            var stats: NetworkStats? = null
            return try {
                stats = nsm.queryDetailsForUid(networkType, subscriberId, start, end, uid)
                var up = 0L
                var down = 0L
                var any = false
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    val rx = bucket.rxBytes
                    val tx = bucket.txBytes
                    if (rx > 0) down += rx
                    if (tx > 0) up += tx
                    any = true
                }
                if (!any) null else longArrayOf(up, down)
            } catch (e: Exception) {
                null
            } finally {
                try {
                    stats?.close()
                } catch (ignored: Exception) {
                }
            }
        }

        /** 移动网络的 subscriberId；拿不到（没权限 / 双卡异常）返回 null。 */
        private fun cellularSubscriberId(ctx: Context): String? {
            return try {
                val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE)
                    as android.telephony.TelephonyManager?
                tm?.subscriberId
            } catch (e: Exception) {
                null
            }
        }
    }
}
