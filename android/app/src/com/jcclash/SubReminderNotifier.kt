package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 订阅到期 / 流量提醒的系统通知（SubUpdateService 与 MainActivity 共用）。
 * 点开回主界面。
 */
class SubReminderNotifier private constructor() {

    companion object {
        private const val CHANNEL_ID = "jc_clash_sub"
        private const val CHANNEL_NAME = "订阅提醒"
        private const val NOTIF_ID = 13

        @JvmStatic
        fun notify(ctx: Context, subName: String, text: String) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
            val i = Intent(ctx, MainActivity::class.java)
            val pi = PendingIntent.getActivity(
                ctx, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val nb: Notification.Builder = Notification.Builder(ctx, CHANNEL_ID)
            val n = nb.setContentTitle("JCGo · 订阅提醒")
                .setContentText("“$subName”$text")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        }

        /**
         * 检查全部订阅的到期 / 剩余流量，该提醒的发一条通知。
         * 到期与流量各提醒一次：标记存在 prefs（key 里带到期日 / 总量，
         * 续费换套餐后值变了就重新提醒）；没有 userinfo 的订阅不提醒。
         * 到期与流量同时到期只发一条（文案拼在一起）。
         */
        @JvmStatic
        fun checkAll(ctx: Context) {
            try {
                val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
                val subs = SubStore.list(prefs)
                val now = System.currentTimeMillis()
                val editor = prefs.edit()
                var changed = false
                for (i in subs.indices) {
                    val header = SubStore.userinfo(prefs, i) ?: continue
                    val info = SubReminder.parseUserinfo(header) ?: continue
                    val c = SubReminder.check(info, now)
                    val parts = ArrayList<String>()
                    if (c.expireDue && info.expireSec > 0) {
                        val key = "sub_remind_expire_" + i + "_" + info.expireSec
                        if (!prefs.getBoolean(key, false)) {
                            editor.putBoolean(key, true)
                            changed = true
                            parts.add(SubReminder.expireText(c.expireRemainingMs ?: 0))
                        }
                    }
                    if (c.trafficDue && info.total > 0) {
                        val key = "sub_remind_traffic_" + i + "_" + info.total
                        if (!prefs.getBoolean(key, false)) {
                            editor.putBoolean(key, true)
                            changed = true
                            parts.add(SubReminder.trafficText(c.remainingPct ?: 0.0))
                        }
                    }
                    if (parts.isNotEmpty()) {
                        notify(ctx, subs[i].name, parts.joinToString("；"))
                    }
                }
                if (changed) editor.apply()
            } catch (ignored: Exception) {
            }
        }
    }
}
