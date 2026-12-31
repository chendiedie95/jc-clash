package com.jcclash

import android.content.Context
import android.content.res.Configuration

/**
 * 深色模式：跟随系统（默认），也可手动切浅色 / 深色。
 * v2.7.2 改默认：以前默认深色（MODE_DARK），主页深、更多页浅，
 * 对不上；现在没存过 theme_mode 的用户默认跟随系统——系统浅色
 * 就浅色、深色就深色，读不到系统偏好时回落浅色（wrap 里只在
 * 手动档才强制 uiMode，system 档原样返回，见下）。
 * 已存过 theme_mode 的用户不受影响（自己的选择优先于默认）。
 * 设置存在 prefs（theme_mode：system / light / dark）。
 * 实现：attachBaseContext 里按设置包一层 context（强制 uiMode），
 * values-night/colors.xml 里的夜色资源随之生效；圆形开关、节点卡片、
 * 延迟颜色在深色下都加亮过，保证看得清。改设置后当前页 recreate()
 * 立即生效，主界面回前台时检查到变了也会重建。
 * 深浅判定唯一入口是 isNight()（皮肤只管主色，不管深浅，见
 * SkinApplier）；注意：状态栏与系统弹窗仍跟系统走，不由 App 控制。
 */
class ThemeMode private constructor() {

    companion object {
        const val MODE_SYSTEM = "system"
        const val MODE_LIGHT = "light"
        const val MODE_DARK = "dark"

        /** 首次安装的默认值：跟随系统（不是固定浅色、不是固定深色）。 */
        const val DEFAULT_MODE = MODE_SYSTEM

        /** 存过的值为空 / 非法时回落到默认值（纯逻辑，可单测）。 */
        @JvmStatic
        fun resolveMode(stored: String?): String = when (stored) {
            MODE_LIGHT, MODE_DARK, MODE_SYSTEM -> stored
            else -> DEFAULT_MODE
        }

        @JvmStatic
        fun currentMode(ctx: Context): String {
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            return resolveMode(prefs.getString("theme_mode", null))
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

        /** 当前生效的是否是夜间模式（代码里设颜色时用，唯一深浅判定）。 */
        @JvmStatic
        fun isNight(ctx: Context): Boolean {
            return (ctx.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }
}
