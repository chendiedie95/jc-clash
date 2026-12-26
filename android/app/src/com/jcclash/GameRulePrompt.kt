package com.jcclash

/**
 * 游戏启动时提示加直连规则（v2.3.4 追加⑭）。
 *
 * 打开游戏就问一句：要不要给这个游戏加一条直连规则
 * （PROCESS-NAME,包名,DIRECT），游戏流量不走代理、延迟最低；
 * 点“加”就把规则写进自建规则（custom_rules），重启代理生效；
 * 点“不加”或“不再问”就记下来，这个游戏以后不再弹。
 *
 * 游戏判定复用 GameBoost 的思路（按包名识别）；真正“检测到
 * 游戏启动”要 UsageStats 权限（PACKAGE_USAGE_STATS，用户要去
 * 设置里手动开），没开权限时不弹、只在“更多”里手动给游戏加
 * 直连规则——没权限不硬弹、不编检测结果。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class GameRulePrompt private constructor() {
    companion object {
        /** prefs 键：已提示过（不再弹）的游戏包名（逗号分隔）。 */
        const val PREF_PROMPTED = "game_prompted_pkgs"

        /** prefs 键：点了“不再问”的游戏包名（逗号分隔）。 */
        const val PREF_MUTED = "game_muted_pkgs"

        /** 常见手游包名前缀（识别用；不是白名单，只是提示候选）。 */
        private val GAME_PREFIXES = listOf(
            "com.tencent.", "com.netease.", "com.miHoYo.",
            "com.hypergryph.", "com.pubg.", "com.activision.",
            "com.riotgames.", "com.supercell.", "com.garena.",
            "com.moonton.", "com.dts.", "com.kurogame."
        )

        /** 包名像不像游戏（前缀匹配）。 */
        @JvmStatic
        fun looksLikeGame(pkg: String?): Boolean {
            if (pkg.isNullOrBlank()) return false
            val p = pkg.trim()
            return GAME_PREFIXES.any { p.startsWith(it) }
        }

        /**
         * 该不该弹提示：是游戏、没提示过、没点过“不再问”。
         * usageStatsGranted=false 时一律不弹（没权限检测不到启动）。
         */
        @JvmStatic
        fun shouldPrompt(
            pkg: String?, prompted: Set<String>, muted: Set<String>,
            usageStatsGranted: Boolean
        ): Boolean {
            if (!usageStatsGranted) return false
            if (!looksLikeGame(pkg)) return false
            if (muted.contains(pkg)) return false
            if (prompted.contains(pkg)) return false
            return true
        }

        /** 给游戏生成的直连规则（PROCESS-NAME，包名就是进程名）。 */
        @JvmStatic
        fun directRuleFor(pkg: String?): String? {
            if (pkg.isNullOrBlank()) return null
            val p = pkg.trim()
            if (p.contains(" ") || p.contains(",")) return null
            return "PROCESS-NAME,$p,DIRECT"
        }

        /** 提示文本（中文）。 */
        @JvmStatic
        fun promptText(pkg: String?): String {
            return "检测到游戏「" + (pkg ?: "") + "」启动了，要不要给它加一条直连规则？直连不走代理，延迟最低；不加就走现在的分流规则"
        }

        /** 解析存着的包名集合（逗号分隔）。 */
        @JvmStatic
        fun parsePkgs(text: String?): Set<String> {
            if (text.isNullOrBlank()) return emptySet()
            return text.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }

        @JvmStatic
        fun pkgsToStored(pkgs: Set<String>): String {
            return pkgs.joinToString(",")
        }
    }
}
