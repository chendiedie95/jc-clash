package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 快捷开关：通知栏常驻开关与桌面小部件点一下就到这里。
 * 在跑就停，没跑就开；开不起来（没授权 / 没订阅）时打开主界面，
 * 让用户在主界面点开启（授权只能在前台弹）。
 * 切换后刷新桌面小部件的显示。
 */
class ProxyToggleReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_TOGGLE = "com.jcclash.ACTION_TOGGLE_PROXY"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        // 在跑或在启动都算“开着”：点关先记一笔（取消已排队的延迟重起），
        // 再发显式停（服务里先停 TUN、写 running=false），stopService 兜底。
        // 只认 running 会漏掉“启动中途点关”（running 还是 false）。
        if (MiniVpnService.lifecycle.isAlive()) {
            MiniVpnService.lifecycle.noteUserStop()
            // 用户主动点关（通知栏开关 / 桌面小部件）：播关音
            ToggleSoundPlayer.play(context, false)
            val stop = Intent(context, MiniVpnService::class.java)
            stop.action = MiniVpnService.ACTION_STOP
            try {
                context.startService(stop)
            } catch (ignored: Exception) {
            }
            context.stopService(Intent(context, MiniVpnService::class.java))
        } else {
            if (!ProxyStarter.start(context)) {
                val i = Intent(context, MainActivity::class.java)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
            } else {
                // 用户主动点开且后台启动成功：播开音
                ToggleSoundPlayer.play(context, true)
            }
        }
        ProxyWidgetProvider.updateAll(context)
    }
}
