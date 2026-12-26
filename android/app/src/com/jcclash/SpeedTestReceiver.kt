package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 定时自动测速的闹钟接收器（v2.3.5）：
 * 闹钟到点 → 启动 SpeedTestService 跑测速（跑完服务自己排下一次）；
 * 开机完成 → 重新排闹钟（闹钟重启后会丢）。
 */
class SpeedTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        if (Intent.ACTION_BOOT_COMPLETED == intent.action) {
            SpeedTestScheduler.schedule(context)
            return
        }
        if (SpeedTestScheduler.ACTION_SPEED_TEST == intent.action) {
            val service = Intent(context, SpeedTestService::class.java)
            // minSdk 26：不用再分 O 上下，一律 startForegroundService
            //（闹钟广播触发的接收器在系统临时白名单里，可以起前台服务，
            // 与订阅自动更新的 SubUpdateReceiver 是同一套做法）。
            context.startForegroundService(service)
        }
    }
}
