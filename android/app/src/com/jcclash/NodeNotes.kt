package com.jcclash

/**
 * 节点收藏 / 备注 / 搜索 + 故障转移组拖拽优先级（v2.3.4 追加⑫）。
 *
 * 收藏复用 FavoriteNodes（长按节点收藏/取消收藏，收藏的置顶）；
 * 这里补三样：
 * - 备注：给节点写一句话备注（如“晚上快”“备用”），存在 prefs
 *  （node_notes，一行一个“节点名\t备注”）；
 * - 搜索：按名字或备注筛节点（主界面节点列表的筛框用）；
 * - 故障转移组拖拽优先级：fallback 组的成员顺序就是优先级
 *   （排前面的先试）；拖动改顺序后存回 custom_groups，
 *   下次生成配置时按新顺序写 proxies。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class NodeNotes private constructor() {
    companion object {
        /** prefs 键：节点备注（一行一个“节点名\t备注”）。 */
        const val PREF_NOTES = "node_notes"

        /** 解析备注文本（坏行跳过）。 */
        @JvmStatic
        fun parseNotes(text: String?): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            if (text.isNullOrBlank()) return out
            for (line in text.split("\n")) {
                val parts = line.split("\t")
                if (parts.size != 2) continue
                val name = parts[0].trim()
                val note = parts[1].trim()
                if (name.isEmpty() || note.isEmpty()) continue
                out[name] = note
            }
            return out
        }

        /** 备注存回 prefs 的格式。 */
        @JvmStatic
        fun notesToStored(notes: Map<String, String>): String {
            return notes.entries.joinToString("\n") { (k, v) ->
                k.replace("\t", "").replace("\n", "") + "\t" +
                    v.replace("\t", " ").replace("\n", " ")
            }
        }

        /** 给一个节点写备注（空备注 = 删掉这条）。 */
        @JvmStatic
        fun setNote(notes: Map<String, String>, node: String, note: String): Map<String, String> {
            val out = LinkedHashMap(notes)
            if (note.isBlank()) out.remove(node) else out[node] = note.trim()
            return out
        }

        /**
         * 搜索节点：query 为空返回全部；否则名字或备注包含 query
         * （忽略大小写）才留下来。返回节点名列表（保持原顺序）。
         */
        @JvmStatic
        fun search(
            names: List<String>, notes: Map<String, String>, query: String?
        ): List<String> {
            val q = query?.trim()?.lowercase() ?: ""
            if (q.isEmpty()) return ArrayList(names)
            return names.filter { n ->
                n.lowercase().contains(q) ||
                    (notes[n]?.lowercase()?.contains(q) == true)
            }
        }

        /**
         * 拖拽改优先级：把 from 位置的成员移到 to 位置（其余顺序不动），
         * 返回新顺序；下标越界返回原列表。
         */
        @JvmStatic
        fun movePriority(members: List<String>, from: Int, to: Int): List<String> {
            if (from < 0 || from >= members.size) return members
            if (to < 0 || to >= members.size) return members
            if (from == to) return members
            val out = ArrayList(members)
            val item = out.removeAt(from)
            out.add(to, item)
            return out
        }

        /** 节点显示文本：名字 + 备注（有备注才跟一句）。 */
        @JvmStatic
        fun displayText(name: String, notes: Map<String, String>): String {
            val note = notes[name]
            return if (note.isNullOrBlank()) name else "$name（$note）"
        }
    }
}
