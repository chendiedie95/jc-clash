package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 开机自启（可选，默认关闭）。
 *
 * 开关在第二屏“开机自启”里（prefs 的 boot_auto_start）。
 * 开机广播里调用：开关开、有订阅、有已选节点、VPN 已授权过时
 * 启动代理。没授权过时后台弹不出授权框，只能等用户手动开一次；
 * Android 12+ 后台启动前台服务被系统拦住时，发一条通知让用户点一下
 * 启动，不崩溃、不假装成功。
 */
class BootStart private constructor() {

    companion object {
        private const val CHANNEL_ID = "jc_clash_boot"
        private const val NOTIF_ID = 4

        @JvmStatic
        fun maybeStart(ctx: Context) {
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean("boot_auto_start", false)) return
            if (!ProxyStarter.start(ctx)) {
                // 没授权过 / 后台启动被拦：发通知让用户点一下启动
                notifyTapToStart(ctx, "开机自启未成功，点一下打开主界面启动代理")
            }
        }

        /** 发一条“点一下启动代理”的通知（开机自启、定时开关共用）。 */
        @JvmStatic
        fun notifyTapToStart(ctx: Context, text: String) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID, "开机自启", NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
            val i = Intent(ctx, MainActivity::class.java)
            val pi = PendingIntent.getActivity(
                ctx, 0, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val nb: Notification.Builder = Notification.Builder(ctx, CHANNEL_ID)
            val n = nb.setContentTitle("JCGo")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        }
    }
}
