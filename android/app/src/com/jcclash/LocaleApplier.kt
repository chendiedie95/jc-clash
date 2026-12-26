package com.jcclash

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/**
 * 语言生效：attachBaseContext 里按语言设置包一层 context。
 *
 * 用法（每个 Activity 的 attachBaseContext）：
 *     super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
 * 顺序：先 ThemeMode.wrap（深色），再 LocaleApplier.wrap（语言），
 * 两层 createConfigurationContext 互不干扰。
 *
 * 读 prefs 里的 app_language（默认跟随系统），按 LanguageKit.resolve
 * 算出 zh/en，Configuration.setLocale 后 createConfigurationContext。
 * 算出的语言与系统当前语言一致时直接返回原 context，不多包一层。
 *
 * 注意：这只是启动时生效；设置里改了语言要 recreate() 才会换，
 * MoreActivity 里切语言后直接 recreate()，与深色模式同一套做法。
 */
class LocaleApplier private constructor() {

    companion object {
        /** 按语言设置包一层 context；不用改语言时返回原 context。 */
        @JvmStatic
        fun wrap(base: Context): Context {
            val prefs = base.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val pref = prefs.getString(LanguageKit.PREF_LANGUAGE, LanguageKit.DEFAULT_LANG)
            return wrap(base, pref, Locale.getDefault().toLanguageTag())
        }

        /** 可注入的版本（给单测留口子；生产走上面的 wrap(base)）。 */
        @JvmStatic
        fun wrap(base: Context, pref: String?, systemTag: String?): Context {
            val lang = LanguageKit.resolve(pref, systemTag)
            val current = base.resources.configuration.locales.get(0)
            val target = Locale.forLanguageTag(LanguageKit.localeTag(lang))
            if (current.language == target.language) return base
            val config = Configuration(base.resources.configuration)
            config.setLocale(target)
            return base.createConfigurationContext(config)
        }
    }
}
