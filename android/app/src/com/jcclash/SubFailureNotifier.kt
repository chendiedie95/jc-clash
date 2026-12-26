package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 订阅拉取失败提醒的系统通知（SubUpdateService 用）。
 * 一天同一个订阅最多报一次（节流在调用方），点开回主界面。
 */
class SubFailureNotifier private constructor() {

    companion object {
        private const val CHANNEL_ID = "jc_clash_subfail"
        private const val CHANNEL_NAME = "订阅拉取失败"
        private const val NOTIF_ID = 14

        @JvmStatic
        fun notify(ctx: Context, subName: String, reason: String) {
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
            val n = nb.setContentTitle("JCGo · 订阅拉取失败")
                .setContentText("“$subName”拉取失败：$reason")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, n)
        }

        /**
         * 拉取失败上报：原因按错误信息分类（401 / 404 / 解析失败等），
         * 一天同一个订阅最多报一次；已经报过的当天不再刷屏。
         */
        @JvmStatic
        fun reportFailure(ctx: Context, subName: String?, url: String?, message: String?) {
            try {
                val prefs = ctx.getSharedPreferences(
                    MainActivity.PREFS, Context.MODE_PRIVATE
                )
                val key = SubFailureAlert.subKey(subName, url)
                val day = SubFailureAlert.dayOf(System.currentTimeMillis())
                val notified = prefs.getStringSet(
                    SubFailureAlert.PREF_NOTIFIED, emptySet()
                ) ?: emptySet()
                if (!SubFailureAlert.shouldNotify(notified, key, day)) return
                val next = HashSet(notified)
                next.add(SubFailureAlert.notifyKey(key, day))
                prefs.edit().putStringSet(
                    SubFailureAlert.PREF_NOTIFIED,
                    SubFailureAlert.prune(next, day)
                ).apply()
                notify(
                    ctx,
                    subName ?: SubStore.nameForUrl(url, 1),
                    SubFailureAlert.reasonFor(message)
                )
            } catch (ignored: Exception) {
            }
        }

        /** 拉成功了：今天的失败提醒标记清掉，下次失败重新报。 */
        @JvmStatic
        fun clearToday(ctx: Context, subName: String?, url: String?) {
            try {
                val prefs = ctx.getSharedPreferences(
                    MainActivity.PREFS, Context.MODE_PRIVATE
                )
                val key = SubFailureAlert.subKey(subName, url)
                val day = SubFailureAlert.dayOf(System.currentTimeMillis())
                val notified = prefs.getStringSet(
                    SubFailureAlert.PREF_NOTIFIED, emptySet()
                ) ?: emptySet()
                if (!notified.contains(SubFailureAlert.notifyKey(key, day))) return
                val next = HashSet(notified)
                next.remove(SubFailureAlert.notifyKey(key, day))
                prefs.edit().putStringSet(SubFailureAlert.PREF_NOTIFIED, next).apply()
            } catch (ignored: Exception) {
            }
        }
    }
}
