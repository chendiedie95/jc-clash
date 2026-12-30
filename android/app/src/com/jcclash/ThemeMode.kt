package com.jcclash

import android.content.Context
import android.content.res.Configuration

/**
 * 深色模式：深色（默认，与永远深色的主页一致），也可手动切浅色 / 跟随系统。
 * v2.7.1 改默认：以前默认浅色，主页深、更多页浅，对不上；
 * 没存过 theme_mode 的用户直接跟主页一样深，已手动选过浅色/
 * 跟随系统的用户不受影响（自己的选择优先于默认）。
 * 设置存在 prefs（theme_mode：system / light / dark）。
 * 实现：attachBaseContext 里按设置包一层 context（强制 uiMode），
 * values-night/colors.xml 里的夜色资源随之生效；圆形开关、节点卡片、
 * 延迟颜色在深色下都加亮过，保证看得清。改设置后当前页 recreate()
 * 立即生效，主界面回前台时检查到变了也会重建。
 * 注意：状态栏与系统弹窗仍跟系统走，不由 App 控制。
 */
class ThemeMode private constructor() {

    companion object {
        const val MODE_SYSTEM = "system"
        const val MODE_LIGHT = "light"
        const val MODE_DARK = "dark"

        @JvmStatic
        fun currentMode(ctx: Context): String {
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            return prefs.getString("theme_mode", MODE_DARK) ?: MODE_DARK
        }

        /** 按设置包一层 context：手动档强制 uiMode，system 档原样返回。 */
        @JvmStatic
        fun wrap(base: Context): Context {
            val mode = currentMode(base)
            if (mode == MODE_SYSTEM) return base
            val config = Configuration(base.resources.configuration)
            val nightBit = if (mode == MODE_DARK) Configuration.UI_MODE_NIGHT_YES
            else Configuration.UI_MODE_NIGHT_NO
            config.uiMode =
                (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightBit
            return base.createConfigurationContext(config)
        }

        /** 当前生效的是否是夜间模式（代码里设颜色时用）。 */
        @JvmStatic
        fun isNight(ctx: Context): Boolean {
            return (ctx.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }
}
