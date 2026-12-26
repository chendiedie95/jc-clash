package com.jcclash

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 定时开关：用户设开启/关闭时间，到点自动开、到点自动关。
 *
 * 设置存在 prefs（sched_enabled / sched_on_min / sched_off_min，
 * 时间是当天 0–1439 分钟）。跨夜时段也支持（比如 22:00 开、07:00 关）。
 * 闹钟用 AlarmManager：Android 12+ 有精确闹钟权限就用
 * setExactAndAllowWhileIdle，没权限就降级成 setAndAllowWhileIdle
 * （可能晚几分钟，界面上会说明，不假装可靠）。
 * 时间计算在 ScheduleLogic 里（纯逻辑，可 JVM 单测）。
 */
class ScheduleManager private constructor() {

    companion object {
        const val ACTION_SCHED_ON = "com.jcclash.ACTION_SCHED_ON"
        const val ACTION_SCHED_OFF = "com.jcclash.ACTION_SCHED_OFF"

        /** 按当前设置排下一次闹钟；开关关了就取消。 */
        @JvmStatic
        fun schedule(ctx: Context) {
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean("sched_enabled", false)) {
                cancel(ctx)
                return
            }
            val onMin = prefs.getInt("sched_on_min", 8 * 60)
            val offMin = prefs.getInt("sched_off_min", 23 * 60)
            val nowMs = System.currentTimeMillis()
            val (isOn, delayMin) = ScheduleLogic.nextEventAfter(
                ScheduleLogic.minutesOfDay(nowMs), onMin, offMin
            )
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am == null) return
            val action = if (isOn) ACTION_SCHED_ON else ACTION_SCHED_OFF
            val pi = pendingIntent(ctx, action)
            val triggerAt = nowMs + delayMin * 60 * 1000L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !am.canScheduleExactAlarms()
            ) {
                // 没精确闹钟权限：降级成非精确（可能晚几分钟）
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                } catch (e: SecurityException) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            }
        }

        /** 取消定时开关的闹钟。 */
        @JvmStatic
        fun cancel(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am == null) return
            am.cancel(pendingIntent(ctx, ACTION_SCHED_ON))
            am.cancel(pendingIntent(ctx, ACTION_SCHED_OFF))
        }

        private fun pendingIntent(ctx: Context, action: String): PendingIntent {
            val code = if (action == ACTION_SCHED_ON) 1 else 2
            val i = Intent(ctx, ScheduleReceiver::class.java).setAction(action)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(ctx, code, i, flags)
        }
    }
}
