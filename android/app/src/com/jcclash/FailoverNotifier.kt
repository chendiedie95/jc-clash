package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 断线自动切备的系统通知：当前节点挂了自动切到下一个能用的，
 * 发一条通知告诉用户从哪个切到哪个。点开回主界面。
 */
class FailoverNotifier private constructor() {

    companion object {
        private const val CHANNEL_ID = "jc_clash_failover"
        private const val CHANNEL_NAME = "自动切备"
        private const val NOTIF_ID = 12

        @JvmStatic
        fun notify(ctx: Context, fromNode: String, toNode: String) {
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
            val n = nb.setContentTitle("JCGo · 已自动切节点")
                .setContentText("节点“$fromNode”不通，已切到“$toNode”")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        }
    }
}
