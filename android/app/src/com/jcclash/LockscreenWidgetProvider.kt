package com.jcclash

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.Build

/**
 * 锁屏小组件（v2.3.4，条件实现）：
 * 只在安卓 16（API 36）+ 上生效；V20 是安卓 12（API 31），
 * 系统不支持第三方锁屏组件，低于 API 36 时 onUpdate 直接返回，
 * 不注册、不报错、不占资源。桌面小组件仍走 ProxyWidgetProvider，
 * 这里只复用它的 updateAll（ProxyWidgetProvider 是 final 类，不能继承）。
 * Manifest 里的 receiver 与 res/xml/lockscreen_widget_info.xml 配套。
 */
class LockscreenWidgetProvider : android.appwidget.AppWidgetProvider() {

    companion object {
        /** 本机系统支不支持锁屏小组件（API 36+ 才支持）。 */
        @JvmStatic
        fun supported(): Boolean {
            return Build.VERSION.SDK_INT >= 36
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        if (!supported()) return
        ProxyWidgetProvider.updateAll(context)
    }
}
