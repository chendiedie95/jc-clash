package com.jcclash

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * 桌面小部件（1x1 开关）：显示 JC Clash 开/关状态，点一下切换代理。
 * 状态与 MiniVpnService 同步：切换时 ProxyToggleReceiver 刷新，
 * 代理状态变化时 MiniVpnService.sendState() 刷新。
 * 真机上的小部件外观与点击效果沙箱里验证不了，需真机实测。
 */
class ProxyWidgetProvider : AppWidgetProvider() {

    companion object {
        @JvmStatic
        fun label(running: Boolean): String {
            return if (running) "已开启" else "已关闭"
        }

        @JvmStatic
        fun updateAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(
                ComponentName(ctx, ProxyWidgetProvider::class.java)
            )
            for (id in ids) updateOne(ctx, mgr, id)
        }

        private fun updateOne(ctx: Context, mgr: AppWidgetManager, id: Int) {
            val views = RemoteViews(ctx.packageName, R.layout.widget_proxy)
            views.setTextViewText(
                R.id.tv_widget_state,
                "JCGo\n" + label(MiniVpnService.running)
            )
            val pi = PendingIntent.getBroadcast(
                ctx, 0,
                Intent(ctx, ProxyToggleReceiver::class.java)
                    .setAction(ProxyToggleReceiver.ACTION_TOGGLE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pi)
            mgr.updateAppWidget(id, views)
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) updateOne(context, appWidgetManager, id)
    }
}
