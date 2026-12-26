package com.jcclash

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 定时自动测速的闹钟（v2.3.5）：
 *
 * 之前定时测速靠 MainActivity 的 1 秒轮询 + 1 分钟节流，
 * 主界面一关（进程被杀）就停了。现在改走 AlarmManager：
 * 触发时间由 SpeedTestAlarm.plan 算（上次跑完 + 间隔，
 * 过期了 1 分钟后补跑）；有精确闹钟权限就用
 * setExactAndAllowWhileIdle（Doze 下也能醒），没权限就
 * 降级成 setAndAllowWhileIdle（可能晚几分钟，界面上会说明，
 * 不假装准时）。到点发广播给 SpeedTestReceiver，由它起
 * SpeedTestService 跑测速；跑完服务自己排下一次。
 * 间隔档位存在 prefs（speedtest_interval_h，默认 1 小时）；
 * 开关（speedtest_on）关了就不排闹钟。
 * 重启后由 SpeedTestReceiver 的开机广播重新排。
 */
class SpeedTestScheduler private constructor() {

    companion object {
        const val ACTION_SPEED_TEST = "com.jcclash.ACTION_SPEED_TEST"

        /** 按当前设置排一次闹钟；开关关了就取消。重启后由开机广播重新排。 */
        @JvmStatic
        fun schedule(ctx: Context) {
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am == null) return
            val pi = pendingIntent(ctx)
            am.cancel(pi)
            if (!prefs.getBoolean("speedtest_on", false)) return
            val lastRun = prefs.getLong("last_speedtest_ms", 0L)
            val intervalH = prefs.getInt("speedtest_interval_h", 1)
            val nowMs = System.currentTimeMillis()
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                am.canScheduleExactAlarms()
            val plan = SpeedTestAlarm.plan(
                lastRun, intervalH, nowMs, canExact,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            )
            if (plan.exact) {
                try {
                    am.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, plan.triggerAtMs, pi
                    )
                } catch (e: SecurityException) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, plan.triggerAtMs, pi)
                }
            } else {
                // 没精确闹钟权限：降级成非精确（可能晚几分钟）
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, plan.triggerAtMs, pi)
            }
        }

        /** 取消定时测速的闹钟。 */
        @JvmStatic
        fun cancel(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am != null) am.cancel(pendingIntent(ctx))
        }

        private fun pendingIntent(ctx: Context): PendingIntent {
            val i = Intent(ctx, SpeedTestReceiver::class.java)
                .setAction(ACTION_SPEED_TEST)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            // requestCode 用 3，与订阅自动更新（0）、有人用节点提醒（1）、
            // 定时开关（1/2）区分开，别互相顶掉。
            return PendingIntent.getBroadcast(ctx, 3, i, flags)
        }
    }
}
