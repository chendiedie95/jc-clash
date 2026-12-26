package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 自动更新的广播接收器：闹钟到点 → 启动 SubUpdateService 拉订阅；
 * 开机完成 → 重新排闹钟（闹钟重启后会丢）。
 * 由 SubUpdateReceiver.java 迁移而来：类名、包名、行为不变。
 */
class SubUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (Intent.ACTION_BOOT_COMPLETED == action) {
            SubUpdateScheduler.schedule(context)
            // 开机自启（用户在第二屏打开了开关才启动）
            BootStart.maybeStart(context)
            return
        }
        val service = Intent(context, SubUpdateService::class.java)
        // minSdk 26：不用再分 O 上下，一律 startForegroundService
        context.startForegroundService(service)
    }
}
