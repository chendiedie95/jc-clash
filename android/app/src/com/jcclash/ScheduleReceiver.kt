package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 定时开关的闹钟接收器：到点开就启动代理（ProxyStarter），
 * 到点关就停掉代理；处理完排下一次闹钟。
 * 启动失败（没授权 / 后台被拦）时发一条通知让用户点一下手动开，
 * 不假装成功。
 */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ScheduleManager.ACTION_SCHED_ON -> {
                if (!ProxyStarter.start(context)) {
                    BootStart.notifyTapToStart(
                        context,
                        "定时开关到点开代理失败，点一下打开主界面启动"
                    )
                }
                ScheduleManager.schedule(context)
            }
            ScheduleManager.ACTION_SCHED_OFF -> {
                context.stopService(Intent(context, MiniVpnService::class.java))
                ScheduleManager.schedule(context)
            }
        }
    }
}
