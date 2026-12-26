package com.jcclash

/**
 * Bento 自由拼卡片主页（v2.3.4 新加⑦）——数据层 + 视觉层已落地
 * （BentoActivity 按 jcgo-bento-2.3.4.html 效果图画：2 列网格、
 * 卡片自由显隐/排序/换大小、长按拖动）。
 *
 * 卡片：开关、流量今日、实时速度、当前节点、延迟、订阅信息、
 * 测速、诊断、本地网络、内存。默认全显，顺序即注册顺序；用户
 * 在卡片主页里长按拖动改顺序、点“编辑卡片”改显隐/大小，
 * 存在 prefs（bento_cards，一行一个“卡片id|显隐|顺序|大小”，
 * 大小 0=普通 1=宽卡；旧的 3 字段格式照样读，缺大小默认 0）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class BentoHome private constructor() {

    /** 一张卡片。 */
    class Card(
        /** 卡片 id（稳定不变，存 prefs 用）。 */
        @JvmField val id: String,
        /** 中文标题。 */
        @JvmField val title: String,
        /** 默认显不显示。 */
        @JvmField val defaultVisible: Boolean,
        /** 是不是宽卡（占 2 列）。 */
        @JvmField var wide: Boolean = false
    )

    companion object {
        /** prefs 键：卡片偏好。 */
        const val PREF_CARDS = "bento_cards"

        /** 注册表：能上主页的卡片（顺序即默认顺序）。 */
        @JvmStatic
        fun registry(): List<Card> {
            return listOf(
                Card("switch", "开关", true),
                Card("traffic_today", "今日流量", true),
                Card("speed", "实时速度", true),
                Card("node", "当前节点", true),
                Card("delay", "延迟", true),
                Card("sub", "订阅信息", true),
                Card("speedtest", "测速", false),
                Card("diagnosis", "诊断", false),
                Card("netinfo", "本地网络", false),
                Card("memory", "内存", false)
            )
        }

        /**
         * 按偏好算出主页卡片顺序（只留显示的，按顺序排）：
         * prefs 文本一行一个“卡片id|1/0|顺序号|大小（0/1）”；
         * 旧的 3 字段格式照样读（大小默认 0）；没写的卡按
         * 注册表默认处理；id 不在注册表里的行跳过。
         * 效果图默认宽卡：实时速度、健康卡（这里用“当前节点”
         * 当宽卡位）——宽卡默认只给 speed 一张，其余用户自己改。
         */
        @JvmStatic
        fun visibleCards(prefsText: String?): List<Card> {
            val reg = registry()
            val byId = reg.associateBy { it.id }
            val vis = HashMap<String, Boolean>()
            val order = HashMap<String, Int>()
            val wide = HashMap<String, Boolean>()
            if (!prefsText.isNullOrBlank()) {
                for (line in prefsText.split("\n")) {
                    val parts = line.split("|")
                    if (parts.size < 3 || parts.size > 4) continue
                    val id = parts[0].trim()
                    if (!byId.containsKey(id)) continue
                    vis[id] = parts[1].trim() == "1"
                    order[id] = parts[2].trim().toIntOrNull() ?: 999
                    if (parts.size == 4) {
                        wide[id] = parts[3].trim() == "1"
                    }
                }
            }
            val out = ArrayList<Card>()
            for ((index, card) in reg.withIndex()) {
                val v = vis[card.id] ?: card.defaultVisible
                if (v) {
                    val c = Card(card.id, card.title, card.defaultVisible)
                    c.wide = wide[card.id] ?: (card.id == "speed")
                    out.add(c)
                }
            }
            out.sortBy { order[it.id] ?: reg.indexOfFirst { r -> r.id == it.id } }
            return out
        }

        /** 偏好存回 prefs 的格式（4 字段，含大小）。 */
        @JvmStatic
        fun prefsToStored(
            visible: Map<String, Boolean>,
            order: Map<String, Int>,
            wide: Map<String, Boolean> = emptyMap()
        ): String {
            val sb = StringBuilder()
            val reg = registry()
            for ((index, card) in reg.withIndex()) {
                val v = visible[card.id] ?: card.defaultVisible
                // 注意：registry() 每次都 new 新实例，indexOf 靠对象 identity
                // 会返回 -1；必须按 id 找下标（之前这里写 registry().indexOf(card)
                // 存出来全是 -1，读回顺序全乱）。
                val o = order[card.id] ?: index
                val w = wide[card.id] ?: (card.id == "speed")
                sb.append(card.id).append("|").append(if (v) "1" else "0")
                    .append("|").append(o)
                    .append("|").append(if (w) "1" else "0").append("\n")
            }
            return sb.toString().trim()
        }

        /** 全部卡片（含隐藏的）按偏好排好，供编辑页用。 */
        @JvmStatic
        fun allCards(prefsText: String?): List<Card> {
            val reg = registry()
            val vis = HashMap<String, Boolean>()
            val order = HashMap<String, Int>()
            val wide = HashMap<String, Boolean>()
            if (!prefsText.isNullOrBlank()) {
                for (line in prefsText.split("\n")) {
                    val parts = line.split("|")
                    if (parts.size < 3 || parts.size > 4) continue
                    vis[parts[0].trim()] = parts[1].trim() == "1"
                    order[parts[0].trim()] =
                        parts[2].trim().toIntOrNull() ?: 999
                    if (parts.size == 4) {
                        wide[parts[0].trim()] = parts[3].trim() == "1"
                    }
                }
            }
            val out = reg.map { card ->
                val c = Card(card.id, card.title, card.defaultVisible)
                c.wide = wide[card.id] ?: (card.id == "speed")
                c
            }.toMutableList()
            out.sortBy { order[it.id] ?: reg.indexOfFirst { r -> r.id == it.id } }
            return out
        }

        /** 拖动改顺序：把 from 位置的卡移到 to 位置。 */
        @JvmStatic
        fun move(cards: List<Card>, from: Int, to: Int): List<Card> {
            if (from < 0 || from >= cards.size) return cards
            if (to < 0 || to >= cards.size) return cards
            if (from == to) return cards
            val out = ArrayList(cards)
            val item = out.removeAt(from)
            out.add(to, item)
            return out
        }
    }
}
