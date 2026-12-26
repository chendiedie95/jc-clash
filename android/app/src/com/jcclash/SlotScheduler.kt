package com.jcclash

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/**
 * 按时间段换节点的闹钟（v2.3.5）：
 *
 * 之前按时间段换节点靠 MainActivity 的 1 秒轮询 + 1 分钟节流，
 * 主界面一关就停了。现在改走 AlarmManager：下一次切换边界由
 * SlotAlarm.nextBoundary 算（从当前分钟往后扫，找到对应节点
 * 第一次变化的那一分钟）；有精确闹钟权限就用
 * setExactAndAllowWhileIdle，没权限就降级成 setAndAllowWhileIdle
 * （可能晚几分钟，编辑时间段的对话框里会说明，不假装准时）。
 * 到点发广播给 SlotSwitchReceiver，由它切节点并排下一次。
 * 时间段存在 prefs（time_slots，一行一个“开始分钟-结束分钟|节点名”）；
 * 没设时间段就不排闹钟。重启后由 SlotSwitchReceiver 的开机广播重新排。
 */
class SlotScheduler private constructor() {

    companion object {
        const val ACTION_SLOT_SWITCH = "com.jcclash.ACTION_SLOT_SWITCH"

        /** 按当前时间段排下一次切换闹钟；没设时间段 / 当天没边界就取消。 */
        @JvmStatic
        fun schedule(ctx: Context) {
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am == null) return
            val pi = pendingIntent(ctx)
            am.cancel(pi)
            val slots = SlotAlarm.parseSlots(prefs.getString("time_slots", null))
            if (slots.isEmpty()) return
            val cal = Calendar.getInstance()
            val nowMinute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val triggerAt = SlotAlarm.nextTriggerMs(
                slots, nowMinute, System.currentTimeMillis()
            )
            if (triggerAt <= 0) return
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

        /** 取消按时间段换节点的闹钟。 */
        @JvmStatic
        fun cancel(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am != null) am.cancel(pendingIntent(ctx))
        }

        private fun pendingIntent(ctx: Context): PendingIntent {
            val i = Intent(ctx, SlotSwitchReceiver::class.java)
                .setAction(ACTION_SLOT_SWITCH)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            // requestCode 用 4，与订阅自动更新（0）、有人用节点提醒（1）、
            // 定时开关（1/2）、定时测速（3）区分开，别互相顶掉。
            return PendingIntent.getBroadcast(ctx, 4, i, flags)
        }
    }
}
