package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Tasker / MacroDroid / adb 自动化动作（v2.6.0，照 FlClash 的公开 Action）：
 * 不用开 App 就能开关代理。
 * - `com.jcclash.action.START`：没跑就开（没授权 / 没订阅时打开主界面，
 *   授权只能在前台弹）；已在跑就不动。
 * - `com.jcclash.action.STOP`：在跑就停，没跑就不动。
 * - `com.jcclash.action.TOGGLE`：在跑就停，没跑就开（与通知栏快捷开关同逻辑）。
 *
 * 用法（adb）：`adb shell am broadcast -a com.jcclash.action.TOGGLE`
 * Tasker 里建 Task → System → Send Intent，Action 填上面三个之一即可。
 * 自动化触发不播开关音（安静执行）；用户主动点关的代数照样记，
 * 已排队的延迟重起（restartProxy / 自重启）会被作废，不会又拉起来。
 */
class ProxyActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_START = "com.jcclash.action.START"
        const val ACTION_STOP = "com.jcclash.action.STOP"
        const val ACTION_TOGGLE = "com.jcclash.action.TOGGLE"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_START -> startProxy(context)
            ACTION_STOP -> stopProxy(context)
            ACTION_TOGGLE -> {
                if (MiniVpnService.lifecycle.isAlive()) stopProxy(context)
                else startProxy(context)
            }
            else -> return
        }
        ProxyWidgetProvider.updateAll(context)
    }

    private fun startProxy(context: Context) {
        if (MiniVpnService.lifecycle.isAlive()) return
        if (!ProxyStarter.start(context)) {
            // 没授权过 / 没订阅：打开主界面，让用户在主界面点开启
            //（授权只能在前台弹）。
            val i = Intent(context, MainActivity::class.java)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
        }
    }

    private fun stopProxy(context: Context) {
        if (!MiniVpnService.lifecycle.isAlive()) return
        MiniVpnService.lifecycle.noteUserStop()
        val stop = Intent(context, MiniVpnService::class.java)
        stop.action = MiniVpnService.ACTION_STOP
        try {
            context.startService(stop)
        } catch (ignored: Exception) {
        }
        context.stopService(Intent(context, MiniVpnService::class.java))
    }
}
