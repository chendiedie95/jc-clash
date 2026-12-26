package com.jcclash

/**
 * 长按图标快捷方式（v2.3.4 追加⑩）：安卓 App Shortcuts。
 *
 * 长按桌面图标弹出：
 * - 静态（res/xml/shortcuts.xml，随 App 安装就有）：
 *   “开关代理”（走 ProxyToggleReceiver）、“切换节点”（打开主界面
 *   并弹出节点列表）；
 * - 动态（ShortcutManager，运行时更新，最多 3 条）：
 *   最近用过的节点，点一下直接切过去（不用进 App 选）。
 *
 * 本文件只放纯逻辑（定义与最近节点列表算法）；真正往
 * ShortcutManager 里写的操作在 MainActivity（Android API，
 * 不进 JVM 单测编译）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class AppShortcuts private constructor() {

    /** 一条动态快捷方式。 */
    class Dynamic(
        /** id：node_<hash>，换节点时旧的要删掉重建。 */
        @JvmField val id: String,
        /** 显示文字，如“切到：圣何塞”。 */
        @JvmField val label: String,
        @JvmField val node: String
    )

    companion object {
        /** 静态快捷方式 id（与 res/xml/shortcuts.xml 一致）。 */
        const val ID_TOGGLE = "shortcut_toggle"
        const val ID_SWITCH = "shortcut_switch"

        /** 动态快捷方式最多几条。 */
        const val MAX_DYNAMIC = 3

        /** 静态快捷方式的 intent action（MainActivity 里接）。 */
        const val ACTION_TOGGLE = "com.jcclash.SHORTCUT_TOGGLE"
        const val ACTION_SWITCH = "com.jcclash.SHORTCUT_SWITCH"
        const val ACTION_NODE = "com.jcclash.SHORTCUT_NODE"
        const val EXTRA_NODE = "node"

        /**
         * 由最近用过的节点（按最近在前）生成动态快捷方式：
         * 去重、去掉“自动选择”（它不是具体节点）、最多 3 条。
         */
        @JvmStatic
        fun buildDynamic(recentNodes: List<String>?): List<Dynamic> {
            val out = ArrayList<Dynamic>()
            if (recentNodes == null) return out
            val seen = HashSet<String>()
            for (n in recentNodes) {
                val name = n.trim()
                if (name.isEmpty()) continue
                if (name == ConfigGen.AUTO_GROUP_NAME) continue
                if (!seen.add(name)) continue
                out.add(
                    Dynamic(
                        "node_" + (name.hashCode() and 0x7fffffff),
                        "切到：" + name,
                        name
                    )
                )
                if (out.size >= MAX_DYNAMIC) break
            }
            return out
        }

        /** 记一次用过的节点：放最前面、去重、最多留 10 条（存 prefs）。 */
        @JvmStatic
        fun recordRecent(recent: List<String>?, node: String?): List<String> {
            val out = ArrayList<String>()
            val n = node?.trim() ?: ""
            if (n.isNotEmpty() && n != ConfigGen.AUTO_GROUP_NAME) out.add(n)
            if (recent != null) {
                for (r in recent) {
                    if (r != n && out.size < 10) out.add(r)
                }
            }
            return out
        }

        /** 最近节点存取（prefs 文本，逗号分隔，节点名里的逗号写时去掉）。 */
        @JvmStatic
        fun parseRecent(text: String?): List<String> {
            if (text.isNullOrBlank()) return emptyList()
            return text.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        }

        @JvmStatic
        fun recentToStored(recent: List<String>): String {
            return recent.joinToString(",") { it.replace(",", "") }
        }
    }
}
