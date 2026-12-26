package com.jcclash

import android.content.Context
import android.content.Intent

/**
 * 换节点的共用帮手（v2.3.5，SpeedTestService / SlotSwitchReceiver 共用）：
 * 改选中节点、清掉自动切备记下的原节点、刷新小组件；代理在跑就
 * 停 800ms 再起，让新节点生效（和订阅更新后重启、通知栏换节点
 * 是同一套节奏）。
 */
object NodeSwitcher {

    /** 切到指定节点（节点名不存在时调用方自己先校验，这里只管切）。 */
    @JvmStatic
    fun switch(ctx: Context, node: String) {
        val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString("selected_node", node).apply()
        // 手动 / 自动换节点：清掉自动切备记下的原节点（已经选了新的，就不再惦记切回去）
        prefs.edit().remove("failover_original").apply()
        ProxyWidgetProvider.updateAll(ctx)
        if (!MiniVpnService.running) return
        Thread {
            try {
                ctx.stopService(Intent(ctx, MiniVpnService::class.java))
                Thread.sleep(800)
                val i = Intent(ctx, MiniVpnService::class.java)
                i.putExtra("node", node)
                // minSdk 26：不用再分 O 上下，一律 startForegroundService
                ctx.startForegroundService(i)
            } catch (ignored: Exception) {
            }
        }.start()
    }
}
