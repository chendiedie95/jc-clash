package com.jcclash

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/**
 * “有人用节点”轮询的定时器：AlarmManager 非精确重复闹钟（15 分钟，
 * 省电），到点发广播给 FriendEventReceiver。
 *
 * 为什么不用 WorkManager：本项目是裸 aapt2 构建，没有 Gradle、没有
 * androidx 依赖；WorkManager 要手工拉 work-runtime 及一串传递依赖的
 * AAR，还要手工补 manifest 合并（初始化 Provider、各 Service），脆。
 * 订阅自动更新用的就是同一套 AlarmManager + 广播 + 服务，行为一样
 * （15 分钟省电闹钟、重启后开机广播重排），直接复用这套。
 *
 * 开关关着就不排闹钟；重启后由开机广播重新排。
 */
class FriendEventScheduler private constructor() {

    companion object {
        /** 15 分钟（安卓周期任务的下限档位，闹钟非精确、省电）。 */
        const val INTERVAL_MS = 15 * 60 * 1000L

        /** 按当前设置排一次闹钟；开关关着就取消。重启后由开机广播重新排。 */
        @JvmStatic
        fun schedule(ctx: Context) {
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager?
            if (am == null) return
            val pi = pendingIntent(ctx)
            am.cancel(pi)
            if (!FriendEventPoller.isEnabled(prefs)) return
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
            val i = Intent(ctx, FriendEventReceiver::class.java)
                .setAction(FriendEventPoller.ACTION_FRIEND_EVENTS)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            // requestCode 用 1，与订阅自动更新（0）区分开，别互相顶掉。
            return PendingIntent.getBroadcast(ctx, 1, i, flags)
        }
    }
}
