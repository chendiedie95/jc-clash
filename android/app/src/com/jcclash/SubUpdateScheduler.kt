package com.jcclash

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock

/**
 * 自动更新订阅的定时器：AlarmManager 非精确重复闹钟（省电，不用申请
 * 精确闹钟权限），到点发广播给 SubUpdateReceiver。
 *
 * 间隔档位存在 SharedPreferences：0=关闭，6 / 12 / 24 小时。
 * 由 SubUpdateScheduler.java 迁移而来：类名、包名、公开接口不变。
 * 数组字段加了 @JvmField：Java 调用方直接用 INTERVALS_HOURS[i] /
 * INTERVAL_LABELS[i]。
 */
class SubUpdateScheduler private constructor() {

    companion object {
        const val ACTION_AUTO_UPDATE = "com.jcclash.ACTION_AUTO_UPDATE"

        /** 下拉框的四档（小时），与界面顺序一致。 */
        @JvmField
        val INTERVALS_HOURS = intArrayOf(0, 6, 12, 24, 168)

        @JvmField
        val INTERVAL_LABELS = arrayOf(
            "关闭自动更新", "每 6 小时", "每 12 小时", "每 24 小时", "每 7 天"
        )

        /** 按当前设置排一次闹钟；设成关闭就取消。重启后由开机广播重新排。 */
        @JvmStatic
        fun schedule(ctx: Context) {
            val prefs: SharedPreferences =
                ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            // 默认每天（24 小时）：没设过的用户按每天自动更新订阅。
            val hours = prefs.getInt("auto_interval_hours", 24)
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am == null) return
            val pi = pendingIntent(ctx)
            am.cancel(pi)
            if (hours <= 0) return
            val interval = hours * 3600000L
            am.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + interval, interval, pi
            )
        }

        @JvmStatic
        fun cancel(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am != null) am.cancel(pendingIntent(ctx))
        }

        private fun pendingIntent(ctx: Context): PendingIntent {
            val i = Intent(ctx, SubUpdateReceiver::class.java).setAction(ACTION_AUTO_UPDATE)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(ctx, 0, i, flags)
        }
    }
}
