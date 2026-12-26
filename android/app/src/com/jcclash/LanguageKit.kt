package com.jcclash

/**
 * 语言设置（v2.3.7 多语言）。
 *
 * 支持四种语言：中文、英文、日语、西班牙语。
 * 默认行为（用户 2026-12-22 定）：开 App 跟随系统语言自动切换——
 * 系统是中文就显示中文，英文就英文，日语就日语，西班牙语就西班牙语；
 * 系统是其他语言（德文、法文……）时默认显示中文。设置里可以手动指定
 * （跟随系统 / 中文 / 英文 / 日语 / 西班牙语五档），手动选了就按手动
 * 的来，下次打开还是那个。
 *
 * 实现方式：Activity 的 attachBaseContext 里用 LocaleApplier.wrap()
 * 按这里算出的语言包一层 context（Configuration.setLocale +
 * createConfigurationContext），resources 随后按该 locale 取
 * res/values（中文默认）、res/values-en、res/values-ja、
 * res/values-es 的字符串。系统语言变化时：跟随系统档下次启动自动
 * 跟上；手动档不受影响。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * Android 侧的 Context 包装在 LocaleApplier。
 */
class LanguageKit private constructor() {

    companion object {
        /** prefs 键：语言设置。 */
        const val PREF_LANGUAGE = "app_language"

        /** 五档取值。 */
        const val LANG_SYSTEM = "system"
        const val LANG_ZH = "zh"
        const val LANG_EN = "en"
        const val LANG_JA = "ja"
        const val LANG_ES = "es"

        /** 默认档：跟随系统。 */
        const val DEFAULT_LANG = LANG_SYSTEM

        /** 界面支持的语言（语言码）。 */
        @JvmField
        val SUPPORTED: Set<String> = setOf(LANG_ZH, LANG_EN, LANG_JA, LANG_ES)

        /**
         * 按设置 + 系统语言算出本次生效的语言码（"zh" / "en" / "ja" / "es"）。
         * - 手动中文 → zh；手动英文 → en；手动日语 → ja；手动西语 → es；
         * - 跟随系统（或非法值）：系统语言是中文（zh 开头，含 zh-CN /
         *   zh-TW / zh-HK）→ zh；英文（en 开头）→ en；日语（ja 开头）
         *   → ja；西班牙语（es 开头）→ es；其他语言（de / fr / …）
         *   → 默认中文 zh。
         * systemTag 是 Locale.toLanguageTag() 的结果，如 "zh-CN"、"en-US"、
         * "ja-JP"、"es-ES"。
         */
        @JvmStatic
        fun resolve(pref: String?, systemTag: String?): String {
            when (pref?.trim()?.lowercase()) {
                LANG_ZH -> return LANG_ZH
                LANG_EN -> return LANG_EN
                LANG_JA -> return LANG_JA
                LANG_ES -> return LANG_ES
            }
            return systemLanguage(systemTag)
        }

        /** 只看系统语言：中文→zh，英文→en，日语→ja，西语→es，其他→默认中文 zh。 */
        @JvmStatic
        fun systemLanguage(systemTag: String?): String {
            val t = systemTag?.trim()?.lowercase() ?: ""
            if (t.startsWith("zh")) return LANG_ZH
            if (t.startsWith("en")) return LANG_EN
            if (t.startsWith("ja")) return LANG_JA
            if (t.startsWith("es")) return LANG_ES
            return LANG_ZH
        }

        /** 生效语言对应的 BCP 47 标签（给 Configuration.setLocale 用）。 */
        @JvmStatic
        fun localeTag(lang: String): String {
            return when (lang) {
                LANG_EN -> "en-US"
                LANG_JA -> "ja-JP"
                LANG_ES -> "es-ES"
                else -> "zh-CN"
            }
        }

        /** 设置值是不是合法档位（非法值按跟随系统处理）。 */
        @JvmStatic
        fun isValidPref(pref: String?): Boolean {
            return pref == LANG_SYSTEM || pref == LANG_ZH || pref == LANG_EN ||
                pref == LANG_JA || pref == LANG_ES
        }

        /** 五档在设置里的显示 key（界面用字符串资源拼，不直接拼中文）。 */
        @JvmStatic
        fun prefLabelKey(pref: String?): String {
            return when (pref) {
                LANG_ZH -> "zh"
                LANG_EN -> "en"
                LANG_JA -> "ja"
                LANG_ES -> "es"
                else -> "system"
            }
        }
    }
}
