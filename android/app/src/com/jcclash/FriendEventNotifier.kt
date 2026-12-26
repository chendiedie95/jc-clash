package com.jcclash

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * “有人用节点”的系统通知：新事件一条通知，点开回主界面。
 * 通知权限（Android 13+ 的 POST_NOTIFICATIONS）没给时发不出来，
 * 调用前用 areNotificationsEnabled 判断，界面里引导用户去开。
 */
class FriendEventNotifier private constructor() {

    companion object {
        private const val CHANNEL_ID = "jc_clash_friend"
        const val CHANNEL_NAME = "有人用节点"

        /** 系统通知权限有没有（Android 13 以下没有运行时权限，算有）。 */
        @JvmStatic
        fun areNotificationsEnabled(ctx: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }

        @JvmStatic
        fun notify(ctx: Context, event: FriendEvents.Event) {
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
            val n = nb.setContentTitle("JCGo · " + FriendEvents.typeText(event.type))
                .setContentText(FriendEvents.describe(event))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            // 一个事件一个通知位（id 从事件 id 来，不会互相顶掉）。
            nm.notify(event.id.hashCode(), n)
        }
    }
}
