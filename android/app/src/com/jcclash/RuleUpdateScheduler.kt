package com.jcclash

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * 规则订阅自动更新的定时器（v2.3.5）：
 * 每天检查一次（SyncShare.shouldCheckGeo 的 24 小时口径），
 * 到点发广播给 RuleUpdateReceiver，由它起 RuleUpdateService
 * 跑下载。非精确重复闹钟（省电，不用申请精确闹钟权限，
 * 一天一次晚几分钟没关系）；重启后由开机广播重新排。
 * 与订阅自动更新（SubUpdateScheduler）是同一套做法。
 */
class RuleUpdateScheduler private constructor() {

    companion object {
        const val ACTION_RULE_UPDATE = "com.jcclash.ACTION_RULE_UPDATE"

        /** 每天检查一次。 */
        const val INTERVAL_MS = 24 * 3600 * 1000L

        /** 排一次每天的闹钟。重启后由开机广播重新排。 */
        @JvmStatic
        fun schedule(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am == null) return
            val pi = pendingIntent(ctx)
            am.cancel(pi)
            am.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + INTERVAL_MS, INTERVAL_MS, pi
            )
        }

        @JvmStatic
        fun cancel(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am != null) am.cancel(pendingIntent(ctx))
        }

        private fun pendingIntent(ctx: Context): PendingIntent {
            val i = Intent(ctx, RuleUpdateReceiver::class.java)
                .setAction(ACTION_RULE_UPDATE)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            // requestCode 用 5，与订阅自动更新（0）、有人用节点提醒（1）、
            // 定时开关（1/2）、定时测速（3）、时间段换节点（4）区分开。
            return PendingIntent.getBroadcast(ctx, 5, i, flags)
        }
    }
}
