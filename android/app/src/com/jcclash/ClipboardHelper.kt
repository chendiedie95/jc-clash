package com.jcclash

/**
 * 剪贴板识别订阅：打开 App 时检查剪贴板，里面有订阅链接就问用户要不要导入。
 *
 * 只找 https:// 开头的链接（订阅只走 HTTPS 的规则不变）；用户点了才导；
 * 同一条链接只问一次（MainActivity 用 prefs 的 clip_prompted_url 去重）。
 * 纯 Kotlin，不依赖 Android API，可 JVM 单测。
 */
class ClipboardHelper private constructor() {

    companion object {
        private val URL_RE = Regex("https://[^\\s\"'<>]+")

        /** 从文字里找第一条 https:// 链接；没有返回 null。 */
        @JvmStatic
        fun extractSubscription(text: String?): String? {
            if (text.isNullOrEmpty()) return null
            val m = URL_RE.find(text) ?: return null
            var url = m.value
            // 粘过来的链接末尾常带标点（比如右括号、句号），去掉
            while (url.isNotEmpty() && url.last() in ".,);]，。；、！") {
                url = url.dropLast(1)
            }
            return if (url.length > "https://".length) url else null
        }
    }
}
