package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * 后台拉事件接口的服务（闹钟触发）。
 *
 * 流程：拉一次 → 有新事件就各发一条通知 → 自己停掉。
 * 前台服务 + 短时 WakeLock，保证手机休眠时也能把这几秒的活干完。
 * 拉取失败不弹任何东西，下次闹钟再试。
 */
class FriendEventService : Service() {

    companion object {
        private const val NOTIF_ID = 4
        private const val CHANNEL_ID = "jc_clash_friend"
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager?
        if (nm != null) {
            val ch = NotificationChannel(
                CHANNEL_ID, FriendEventNotifier.CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
        }
        val pm = getSystemService(POWER_SERVICE) as PowerManager?
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JCClash:FriendEvents")
            wakeLock?.acquire(60 * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("正在检查节点使用情况…"))
        Thread {
            try {
                val fresh = FriendEventPoller.pollOnce(this@FriendEventService)
                for (e in fresh) FriendEventNotifier.notify(this@FriendEventService, e)
            } catch (ignored: Exception) {
            } finally {
                stopSelf()
            }
        }.start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            wakeLock?.release()
        } catch (ignored: Exception) {
        }
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        val nb: Notification.Builder = Notification.Builder(this, CHANNEL_ID)
        return nb.setContentTitle("JCGo")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
    }
}
