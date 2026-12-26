package com.jcclash

/**
 * 分应用走不同节点（纯逻辑；设置在“更多”→按应用分流里，配置由
 * ConfigGen 把规则拼进 config.yaml）。
 *
 * 每个应用可以指定走哪个节点（比如 X 走云悠、视频走圣何塞），
 * 不指定的走当前选中的节点。安卓用包名认应用。
 * 存储：一行一条 `包名=节点名`（prefs 的 per_app_nodes 字符串），
 * 拼进配置时生成 PROCESS-NAME 规则（放其他规则前面，先匹配）：
 *   PROCESS-NAME,com.example.app,节点名
 * 节点名含逗号的跳过（mihomo 规则按逗号切，含逗号会劈坏规则）；
 * 指定的节点不在当前订阅里也跳过。
 * 注意：已在“不走代理”列表里的 App 根本不进隧道，指定节点对它
 * 不生效（界面上会提示）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class PerAppNodes private constructor() {

    companion object {
        /** prefs 里存映射的 key（一行一条 `包名=节点名`）。 */
        const val PREF_KEY = "per_app_nodes"

        /** `包名=节点名` 文本 → 映射（空行/坏行跳过，同包名后写的为准）。 */
        @JvmStatic
        fun parse(text: String?): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            if (text.isNullOrBlank()) return out
            for (line in text.split("\n")) {
                val t = line.trim()
                if (t.isEmpty()) continue
                val i = t.indexOf('=')
                if (i <= 0) continue
                val pkg = t.substring(0, i).trim()
                val node = t.substring(i + 1).trim()
                if (pkg.isEmpty() || node.isEmpty()) continue
                out[pkg] = node
            }
            return out
        }

        /** 映射 → `包名=节点名` 文本（按包名排序，写盘稳定）。 */
        @JvmStatic
        fun serialize(map: Map<String, String>): String {
            val sb = StringBuilder()
            for (pkg in map.keys.sorted()) {
                val node = map[pkg] ?: continue
                if (node.isEmpty()) continue
                sb.append(pkg).append("=").append(node).append("\n")
            }
            return sb.toString()
        }

        /** 这个包指定走哪个节点；没指定返回 null（走当前选中节点）。 */
        @JvmStatic
        fun nodeFor(pkg: String?, map: Map<String, String>): String? {
            if (pkg.isNullOrEmpty()) return null
            return map[pkg]
        }

        /**
         * 映射 → mihomo 规则（放 rules 最前面）：
         * `PROCESS-NAME,包名,节点名`。节点不在当前订阅里、或节点名
         * 含逗号的跳过（配不出来，不如不配）。
         */
        @JvmStatic
        fun rulesFor(map: Map<String, String>, validNodes: Set<String>): List<String> {
            val out = ArrayList<String>()
            for (pkg in map.keys.sorted()) {
                val node = map[pkg] ?: continue
                if (node.isEmpty() || node.contains(",")) continue
                if (!validNodes.contains(node)) continue
                out.add("PROCESS-NAME,$pkg,$node")
            }
            return out
        }
    }
}
