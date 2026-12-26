package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 流量提醒的通知发送（要 Context；纯判定逻辑在 TrafficAlert 里）。
 * 点开通知回到主界面。
 */
class TrafficAlertNotifier private constructor() {

    companion object {
        private const val CHANNEL_ID = "jc_clash_alert"
        private const val NOTIF_ID = 3

        @JvmStatic
        fun notify(ctx: Context, text: String) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID, "流量提醒", NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
            val i = Intent(ctx, MainActivity::class.java)
            val pi = PendingIntent.getActivity(
                ctx, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val nb: Notification.Builder = Notification.Builder(ctx, CHANNEL_ID)
            val n = nb.setContentTitle("JCGo · 流量提醒")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        }
    }
}
