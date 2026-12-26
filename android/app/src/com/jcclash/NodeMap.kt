package com.jcclash

/**
 * 节点地图 + 拖拽规则编辑器（v2.3.4 新加⑧）——数据层。
 *
 * ⚠️ 效果图门控：用户让先看效果图。视觉实现（地图画布、
 * 拖拽手势、规则连线）等效果图通过再动手；这里只做数据层：
 * - 节点地图模型：节点按国家码取经纬度（复用 GlobeMath），
 *   分组（策略组）归属，节点在图上的相对位置（由经纬度算，
 *   不依赖具体画布大小）；
 * - 规则编辑器模型：规则列表（有序），拖动一条规则换位置
 *   （优先级跟着变），增/删/改一条规则，校验后写回 custom_rules。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class NodeMap private constructor() {

    /** 地图上的一个节点。 */
    class MapNode(
        @JvmField val name: String,
        /** 国家码（画图钉位置用）。 */
        @JvmField val countryCode: String?,
        /** 所属策略组（没有为 null）。 */
        @JvmField val group: String?,
        /** 经纬度（没有为 null，画的时候放默认位置）。 */
        @JvmField val latLon: Pair<Double, Double>?
    )

    /** 规则编辑器里的一条规则。 */
    class RuleItem(
        /** 完整规则文本，如 DOMAIN-SUFFIX,example.com,节点A。 */
        @JvmField val rule: String,
        /** 规则类型（DOMAIN-SUFFIX / IP-CIDR …）。 */
        @JvmField val type: String,
        /** 匹配内容。 */
        @JvmField val match: String,
        /** 目标（节点名 / DIRECT / REJECT）。 */
        @JvmField val target: String
    )

    companion object {
        /** 节点列表转地图模型（国家码从节点名猜，策略组从分组定义取）。 */
        @JvmStatic
        fun buildMapNodes(
            names: List<String>,
            groups: List<ProxyGroups.GroupDef>
        ): List<MapNode> {
            val groupOf = HashMap<String, String>()
            for (g in groups) {
                for (m in g.members) groupOf[m] = g.name
            }
            val out = ArrayList<MapNode>()
            for (n in names) {
                val code = RegionUtil.codeFor(n).takeIf { it.isNotEmpty() }
                out.add(MapNode(n, code, groupOf[n], GlobeMath.latLonFor(code)))
            }
            return out
        }

        /** 地图上有坐标的节点占比（没坐标的放默认位置，不丢）。 */
        @JvmStatic
        fun locatedPct(nodes: List<MapNode>): Int {
            if (nodes.isEmpty()) return 0
            val located = nodes.count { it.latLon != null }
            return located * 100 / nodes.size
        }

        /** 解析一条规则文本成编辑器模型（解析失败返回 null）。 */
        @JvmStatic
        fun parseRule(rule: String?): RuleItem? {
            if (rule.isNullOrBlank()) return null
            val parts = rule.trim().split(",")
            if (parts.size != 3) return null
            if (ConnRuleBuilder.validateRule(rule) != null) return null
            return RuleItem(rule.trim(), parts[0].trim(), parts[1].trim(), parts[2].trim())
        }

        /** 规则列表解析（坏行跳过）。 */
        @JvmStatic
        fun parseRules(rules: List<String>?): List<RuleItem> {
            val out = ArrayList<RuleItem>()
            if (rules == null) return out
            for (r in rules) {
                val item = parseRule(r)
                if (item != null) out.add(item)
            }
            return out
        }

        /** 拖动一条规则换位置（优先级跟着变），返回新顺序。 */
        @JvmStatic
        fun moveRule(rules: List<RuleItem>, from: Int, to: Int): List<RuleItem> {
            if (from < 0 || from >= rules.size) return rules
            if (to < 0 || to >= rules.size) return rules
            if (from == to) return rules
            val out = ArrayList(rules)
            val item = out.removeAt(from)
            out.add(to, item)
            return out
        }

        /** 编辑器模型写回规则文本列表。 */
        @JvmStatic
        fun rulesToText(rules: List<RuleItem>): List<String> {
            return rules.map { it.rule }
        }
    }
}
