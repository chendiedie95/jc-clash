package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 规则订阅自动更新的广播接收器（v2.3.5）：
 * 闹钟到点 → 启动 RuleUpdateService 拉规则；开机完成 → 重新排闹钟。
 */
class RuleUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        if (Intent.ACTION_BOOT_COMPLETED == intent.action) {
            RuleUpdateScheduler.schedule(context)
            return
        }
        val service = Intent(context, RuleUpdateService::class.java)
        // minSdk 26：不用再分 O 上下，一律 startForegroundService
        //（与订阅自动更新的 SubUpdateReceiver 是同一套做法）。
        context.startForegroundService(service)
    }
}
