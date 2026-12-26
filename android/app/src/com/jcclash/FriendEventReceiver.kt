package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * “有人用节点”的广播接收器：闹钟到点 → 启动 FriendEventService 拉一次；
 * 开机完成 → 重新排闹钟（闹钟重启后会丢）。
 */
class FriendEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        if (Intent.ACTION_BOOT_COMPLETED == intent.action) {
            FriendEventScheduler.schedule(context)
            return
        }
        if (FriendEventPoller.ACTION_FRIEND_EVENTS == intent.action) {
            val service = Intent(context, FriendEventService::class.java)
            // minSdk 26：不用再分 O 上下，一律 startForegroundService
            context.startForegroundService(service)
        }
    }
}
