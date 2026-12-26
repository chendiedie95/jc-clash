package com.jcclash

/**
 * 收藏节点：节点长按收藏，收藏的置顶显示。
 *
 * 收藏状态只存本机（prefs 的 fav_nodes 字符串集合，记节点名）。
 * “自动选择”永远排第一，不能收藏；收藏节点按原顺序置顶，
 * 其余节点保持原顺序；按延迟排序开时，同组内按延迟排（没测过的最后）。
 * 纯逻辑，可 JVM 单测；界面长按与 prefs 读写在 MainActivity。
 */
class FavoriteNodes private constructor() {

    /** 排序用的一行：名字、是否自动选择、是否收藏、延迟（null=未测）。 */
    class Entry(
        val name: String,
        val isAuto: Boolean,
        val isFavorite: Boolean,
        val delayMs: Long?
    )

    companion object {
        /**
         * 排好序的一份拷贝：自动选择第一；收藏置顶（原顺序）；
         * sortByDelay 开时同组内按延迟排（未测最后），关时保持原顺序。
         */
        @JvmStatic
        fun sort(entries: List<Entry>, sortByDelay: Boolean): List<Entry> {
            val indexed = entries.mapIndexed { idx, e -> idx to e }
            val sorted = indexed.sortedWith(Comparator { (ia, a), (ib, b) ->
                if (a.isAuto != b.isAuto) {
                    return@Comparator if (a.isAuto) -1 else 1
                }
                val fa = if (a.isFavorite) 0 else 1
                val fb = if (b.isFavorite) 0 else 1
                if (fa != fb) return@Comparator fa - fb
                if (sortByDelay) {
                    val da = a.delayMs ?: Long.MAX_VALUE
                    val db = b.delayMs ?: Long.MAX_VALUE
                    if (da != db) return@Comparator da.compareTo(db)
                }
                ia - ib
            })
            return sorted.map { it.second }
        }

        /** 长按切换收藏：已收藏就取消，没收藏就加上（返回新集合）。 */
        @JvmStatic
        fun toggle(favorites: Set<String>, name: String): Set<String> {
            val out = HashSet(favorites)
            if (!out.remove(name)) out.add(name)
            return out
        }
    }
}
