package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * 通知栏快捷切模式：常驻通知里点“切模式”，规则 → 全局 → 直连循环切一次。
 * 写法照 NodeSwitchReceiver：只改 prefs 里的 mode，代理在跑就停 800ms
 * 再起、让新模式生效（服务启动时从 prefs 读 mode）；没跑就只换选项，
 * 下次启动生效。切完刷新桌面小部件。
 */
class ModeSwitchReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_CYCLE_MODE = "com.jcclash.ACTION_CYCLE_MODE"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_CYCLE_MODE) return
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val cur = RoutingRules.normalizeMode(prefs.getString("mode", null))
        val next = when (cur) {
            ConfigGen.MODE_RULE -> ConfigGen.MODE_GLOBAL
            ConfigGen.MODE_GLOBAL -> ConfigGen.MODE_DIRECT
            else -> ConfigGen.MODE_RULE
        }
        prefs.edit().putString("mode", next).apply()
        Toast.makeText(context, "已切换到" + RoutingRules.label(next), Toast.LENGTH_SHORT).show()
        ProxyWidgetProvider.updateAll(context)
        if (!MiniVpnService.running) return
        // 代理在跑：停掉再起，让新模式生效（后台线程等 800ms 再起，
        // 和通知栏换节点是同一套节奏）
        val pending = goAsync()
        Thread {
            try {
                context.stopService(Intent(context, MiniVpnService::class.java))
                Thread.sleep(800)
                context.startForegroundService(Intent(context, MiniVpnService::class.java))
            } catch (ignored: Exception) {
            } finally {
                pending.finish()
            }
        }.start()
    }
}
