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

        /** 撤销切备的 intent action（通知上的“撤销切备”按钮用）。 */
        const val ACTION_REVERT_FAILOVER = "com.jcclash.REVERT_FAILOVER"

        /** 切备通知：点开回主界面。 */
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

        /**
         * v2.8.0：切备后验证新节点不通、已自动回滚原节点的通知。
         * 带“切回原节点”操作（其实已回滚，点开回主界面确认状态）。
         */
        @JvmStatic
        fun notifyRollback(ctx: Context, fromNode: String, toNode: String) {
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
            val n = nb.setContentTitle("JCGo · 切备已回滚")
                .setContentText("节点“$toNode”验证不通，已切回“$fromNode”")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        }

        /**
         * v2.8.0：切备成功的通知（带“撤销切备”操作：点一下切回原节点）。
         * 撤销走 MainActivity 的 REVERT_FAILOVER intent。
         */
        @JvmStatic
        fun notifyWithRevert(ctx: Context, fromNode: String, toNode: String) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
            val open = Intent(ctx, MainActivity::class.java)
            val openPi = PendingIntent.getActivity(
                ctx, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val revert = Intent(ctx, MainActivity::class.java)
            revert.action = ACTION_REVERT_FAILOVER
            val revertPi = PendingIntent.getActivity(
                ctx, 1, revert,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val nb: Notification.Builder = Notification.Builder(ctx, CHANNEL_ID)
            val n = nb.setContentTitle("JCGo · 已自动切节点")
                .setContentText("节点“$fromNode”不通，已切到“$toNode”")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(openPi)
                .addAction(
                    Notification.Action.Builder(null, "撤销切备", revertPi).build()
                )
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        }
    }
}
