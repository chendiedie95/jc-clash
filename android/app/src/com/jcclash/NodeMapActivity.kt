package com.jcclash

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Bundle
import android.view.DragEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 节点地图（v2.3.4 视觉层，按 jcgo-nodemap-2.3.4.html 效果图）。
 *
 * 效果图要素：
 * - 浅色玻璃底；三列：订阅（96px）/ 策略组（104px）/ 节点（110px），
 *   列标中文；chip 玻璃圆角 12、小字说明，选中蓝边 2px；
 * - 策略组 chip 蓝底、可用节点绿底、备用灰底；
 * - 列间贝塞尔连线：订阅→策略组蓝线、策略组→节点绿/蓝线，选中线更实；
 * - 图例：正在用蓝 / 可用绿 / 备用灰；右上 “拖拽编辑”；
 * - 注脚 “拖动连线改策略组 · 点节点直接切换”。
 *
 * 交互（全部真实）：
 * - 点节点 chip：运行中不断流切换（SeamlessSwitch），没开则只选定；
 * - 长按节点 chip 拖到策略组 chip 上：把节点划进该组，写回
 *   custom_groups 偏好（下次启动代理生效）；
 * - 下方规则编辑器：自定义规则列表，长按拖动换优先级，写回
 *   custom_rules 偏好。
 *
 * 连线画在覆盖全图的 WiresView（Canvas 贝塞尔），chip 是普通
 * TextView；布局完成后 post 一次算 chip 中心点画线。
 */
class NodeMapActivity : Activity() {

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var wires: WiresView
    private lateinit var colSub: LinearLayout
    private lateinit var colGroup: LinearLayout
    private lateinit var colNode: LinearLayout
    private lateinit var mapArea: ViewGroup

    private var mapNodes: List<NodeMap.MapNode> = emptyList()
    private var groups: List<ProxyGroups.GroupDef> = emptyList()
    private var subs: List<SubStore.Sub> = emptyList()
    private var selectedNode: String? = null

    /** 一条连线（贝塞尔）：起点/终点 + 颜色 + 粗细。 */
    class Wire(
        @JvmField var x1: Float, @JvmField var y1: Float,
        @JvmField var x2: Float, @JvmField var y2: Float,
        @JvmField var color: Int, @JvmField var width: Float
    )

    class WiresView(context: Context) : View(context) {
        var wires: List<Wire> = emptyList()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            for (w in wires) {
                paint.color = w.color
                paint.strokeWidth = w.width
                paint.style = Paint.Style.STROKE
                val path = Path()
                path.moveTo(w.x1, w.y1)
                val dx = (w.x2 - w.x1) * 0.5f
                path.cubicTo(
                    w.x1 + dx, w.y1,
                    w.x2 - dx, w.y2,
                    w.x2, w.y2
                )
                canvas.drawPath(path, paint)
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
        val skin = SkinApplier.currentSkin(prefs)
        val glass = SkinApplier.currentGlassMode(prefs)
        val dark = SkinApplier.skinIsDark(skin)
        val textColor = GlassKit.parseColor(skin.text, 0xFF1F2A3D.toInt())
        val secColor = GlassKit.parseColor(skin.secondary, 0xFF5A6B85.toInt())
        val accent = GlassKit.parseColor(skin.accent, 0xFF2F7CF6.toInt())

        selectedNode = prefs.getString("selected_node", null)
        val allNames = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        subs = SubStore.list(prefs)
        groups = ProxyGroups.parseStored(prefs.getString("custom_groups", null), allNames)
        mapNodes = NodeMap.buildMapNodes(allNames, groups)

        val root = android.widget.FrameLayout(this)
        val bg = GlassBackgroundView(this)
        bg.mode = glass
        bg.dark = dark
        bg.bgColors = intArrayOf(
            GlassKit.parseColor(skin.bgTop, 0xFFDCEBFF.toInt()),
            GlassKit.parseColor(skin.bgMid, 0xFFF4F8FF.toInt()),
            GlassKit.parseColor(skin.bgBottom, 0xFFE9F6FF.toInt())
        )
        root.addView(bg, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val scroll = ScrollView(this)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val pad = dp(16)
        col.setPadding(pad, pad, pad, pad)

        // 标题行
        val titleRow = LinearLayout(this)
        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = android.view.Gravity.CENTER_VERTICAL
        val tvTitle = TextView(this)
        tvTitle.text = "节点地图"
        tvTitle.textSize = 24f
        tvTitle.setTypeface(null, android.graphics.Typeface.BOLD)
        tvTitle.setTextColor(textColor)
        titleRow.addView(tvTitle)
        val spacer = View(this)
        titleRow.addView(spacer, LinearLayout.LayoutParams(0, 0, 1f))
        val tvEdit = TextView(this)
        tvEdit.text = "拖拽编辑"
        tvEdit.textSize = 13f
        tvEdit.setTextColor(accent)
        titleRow.addView(tvEdit)
        col.addView(titleRow)

        // 地图区：三列 + 连线覆盖层
        mapArea = android.widget.FrameLayout(this)
        val colsRow = LinearLayout(this)
        colsRow.orientation = LinearLayout.HORIZONTAL
        colSub = columnView("订阅")
        colGroup = columnView("策略组")
        colNode = columnView("节点")
        colsRow.addView(colSub, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        colsRow.addView(colGroup, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f))
        colsRow.addView(colNode, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
        mapArea.addView(colsRow, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        wires = WiresView(this)
        wires.isClickable = false
        wires.isFocusable = false
        mapArea.addView(wires, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        col.addView(mapArea)

        // 图例
        val legend = LinearLayout(this)
        legend.orientation = LinearLayout.HORIZONTAL
        legend.setPadding(0, dp(10), 0, 0)
        legend.addView(legendItem("正在用", accent))
        legend.addView(legendItem("可用", 0xFF0E9F6E.toInt()))
        legend.addView(legendItem("备用", 0xFF9AA0A6.toInt()))
        col.addView(legend)

        val tvNote = TextView(this)
        tvNote.text = "拖动节点到策略组上改分组 · 点节点直接切换"
        tvNote.textSize = 12f
        tvNote.setTextColor(secColor)
        tvNote.setPadding(0, dp(6), 0, dp(16))
        col.addView(tvNote)

        // 规则编辑器
        val tvRules = TextView(this)
        tvRules.text = "规则编辑器（长按拖动改优先级）"
        tvRules.textSize = 16f
        tvRules.setTypeface(null, android.graphics.Typeface.BOLD)
        tvRules.setTextColor(textColor)
        col.addView(tvRules)
        val rulesBox = LinearLayout(this)
        rulesBox.orientation = LinearLayout.VERTICAL
        rulesBox.setPadding(0, dp(8), 0, 0)
        val customRules = loadCustomRules()
        val ruleItems = NodeMap.parseRules(customRules)
        if (ruleItems.isEmpty()) {
            val empty = TextView(this)
            empty.text = "还没有自定义规则，在连接记录里点一条连接可以建规则"
            empty.textSize = 13f
            empty.setTextColor(secColor)
            rulesBox.addView(empty)
        }
        for ((index, item) in ruleItems.withIndex()) {
            val row = ruleRow(item, index, ruleItems, textColor, secColor, accent)
            rulesBox.addView(row)
        }
        col.addView(rulesBox)

        scroll.addView(col)
        root.addView(scroll, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        buildChips()
        // 布局完算 chip 中心画连线
        mapArea.post { drawWires() }
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun columnView(title: String): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        val tv = TextView(this)
        tv.text = title
        tv.textSize = 12f
        tv.setTextColor(0xFF5A6B85.toInt())
        tv.setPadding(dp(4), 0, dp(4), dp(8))
        c.addView(tv)
        return c
    }

    private fun legendItem(label: String, color: Int): TextView {
        val tv = TextView(this)
        tv.text = "● $label"
        tv.textSize = 12f
        tv.setTextColor(color)
        tv.setPadding(0, 0, dp(16), 0)
        return tv
    }

    private fun chipView(
        label: String, sub: String?, accent: Int, dark: Boolean,
        isSelected: Boolean, bgColor: Int?
    ): TextView {
        val tv = TextView(this)
        tv.text = if (sub.isNullOrBlank()) label else "$label\n$sub"
        tv.textSize = 13f
        tv.setTextColor(if (dark) 0xFFE8EDF7.toInt() else 0xFF1F2A3D.toInt())
        tv.setPadding(dp(10), dp(8), dp(10), dp(8))
        val bg = android.graphics.drawable.GradientDrawable()
        bg.shape = android.graphics.drawable.GradientDrawable.RECTANGLE
        bg.cornerRadius = dp(12).toFloat()
        bg.setColor(bgColor ?: GlassKit.cardFill(dark))
        if (isSelected) {
            bg.setStroke(dp(2).toInt(), accent)
        } else if (bgColor == null) {
            bg.setStroke(dp(1).toInt(), GlassKit.cardBorder(dark))
        }
        tv.background = bg
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(dp(2), dp(4), dp(2), dp(4))
        tv.layoutParams = lp
        return tv
    }

    private fun buildChips() {
        val skin = SkinApplier.currentSkin(prefs)
        val dark = SkinApplier.skinIsDark(skin)
        val accent = GlassKit.parseColor(skin.accent, 0xFF2F7CF6.toInt())
        val greenBg = if (dark) 0xFF0E3B2E.toInt() else 0xFFE6F9F0.toInt()
        val grayBg = if (dark) 0xFF232E47.toInt() else 0xFFEEF2F9.toInt()
        val blueBg = if (dark) 0xFF1B3A52.toInt() else 0xFFE8F1FF.toInt()

        // 订阅列：每条订阅 + 节点数
        for ((i, sub) in subs.withIndex()) {
            val count = try {
                SubParser.names(SubStore.proxiesAt(filesDir, i)).size
            } catch (e: Exception) {
                0
            }
            val chip = chipView(sub.name, "$count 个节点", accent, dark, false, null)
            chip.tag = "sub:$i"
            colSub.addView(chip)
        }
        if (subs.isEmpty()) {
            val chip = chipView("当前订阅", "${mapNodes.size} 个节点", accent, dark, false, null)
            colSub.addView(chip)
        }

        // 策略组列：自建组 + 自动选择
        val groupNames = ArrayList<String>()
        for (g in groups) {
            groupNames.add(g.name)
            val chip = chipView(g.name, "${g.members.size} 个节点 · ${g.type.label}", accent, dark, false, blueBg)
            chip.tag = "group:${g.name}"
            chip.setOnDragListener { _, event ->
                if (event.action == DragEvent.ACTION_DROP) {
                    val nodeName = event.clipData?.getItemAt(0)?.text?.toString()
                    if (nodeName != null) moveNodeToGroup(nodeName, g.name)
                    true
                } else true
            }
            colGroup.addView(chip)
        }
        val autoChip = chipView(ConfigGen.AUTO_GROUP_NAME, "全部节点", accent, dark, false, blueBg)
        autoChip.tag = "group:${ConfigGen.AUTO_GROUP_NAME}"
        autoChip.setOnDragListener { _, event ->
            if (event.action == DragEvent.ACTION_DROP) {
                val nodeName = event.clipData?.getItemAt(0)?.text?.toString()
                if (nodeName != null) moveNodeToGroup(nodeName, ConfigGen.AUTO_GROUP_NAME)
                true
            } else true
        }
        colGroup.addView(autoChip)

        // 节点列
        for (node in mapNodes) {
            val isSel = node.name == selectedNode
            val bg = if (isSel) blueBg else greenBg
            val chip = chipView(
                node.name, node.countryCode ?: "未知地区",
                accent, dark, isSel, bg
            )
            chip.tag = "node:${node.name}"
            chip.setOnClickListener { switchToNode(node.name) }
            chip.setOnLongClickListener { v ->
                val data = ClipData.newPlainText("node", node.name)
                v.startDragAndDrop(data, View.DragShadowBuilder(v), v, 0)
                true
            }
            colNode.addView(chip)
        }
    }

    private fun drawWires() {
        val accent = GlassKit.parseColor(
            SkinApplier.currentSkin(prefs).accent, 0xFF2F7CF6.toInt()
        )
        val green = 0xFF0E9F6E.toInt()
        val gray = 0xFF9AA0A6.toInt()
        val list = ArrayList<Wire>()
        val subBounds = chipBounds(colSub)
        val groupBounds = chipBounds(colGroup)
        val nodeBounds = chipBounds(colNode)
        // 订阅 → 策略组（蓝线）：每条订阅连到含其节点的组（线走 chip 边缘，不穿 chip）
        for ((i, sb) in subBounds.withIndex()) {
            val subNames = try {
                SubParser.names(SubStore.proxiesAt(filesDir, i))
            } catch (e: Exception) {
                emptyList()
            }
            for ((gi, g) in groups.withIndex()) {
                if (g.members.any { subNames.contains(it) }) {
                    val gb = groupBounds.getOrNull(gi) ?: continue
                    list.add(Wire(
                        sb.right, sb.centerY(), gb.left, gb.centerY(),
                        accent, dp(2).toFloat()
                    ))
                }
            }
            // 订阅也连自动选择组
            val auto = groupBounds.lastOrNull()
            if (auto != null && subNames.isNotEmpty()) {
                list.add(Wire(
                    sb.right, sb.centerY(), auto.left, auto.centerY(),
                    gray, dp(1).toFloat()
                ))
            }
        }
        // 策略组 → 节点（绿线，选中节点用蓝粗线）
        for ((ni, node) in mapNodes.withIndex()) {
            val nb = nodeBounds.getOrNull(ni) ?: continue
            val gi = groups.indexOfFirst { it.members.contains(node.name) }
            val gb = if (gi >= 0) groupBounds.getOrNull(gi) else groupBounds.lastOrNull()
            if (gb != null) {
                val isSel = node.name == selectedNode
                list.add(Wire(
                    gb.right, gb.centerY(), nb.left, nb.centerY(),
                    if (isSel) accent else green,
                    if (isSel) dp(3).toFloat() else dp(2).toFloat()
                ))
            }
        }
        wires.wires = list
        wires.invalidate()
    }

    /** 列里每个 chip（跳过第 0 个标题）的边框（相对 mapArea）。 */
    private fun chipBounds(col: LinearLayout): List<android.graphics.RectF> {
        val out = ArrayList<android.graphics.RectF>()
        val areaLoc = IntArray(2)
        mapArea.getLocationOnScreen(areaLoc)
        for (i in 1 until col.childCount) {
            val v = col.getChildAt(i)
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            out.add(android.graphics.RectF(
                (loc[0] - areaLoc[0]).toFloat(),
                (loc[1] - areaLoc[1]).toFloat(),
                (loc[0] - areaLoc[0] + v.width).toFloat(),
                (loc[1] - areaLoc[1] + v.height).toFloat()
            ))
        }
        return out
    }

    private fun switchToNode(name: String) {
        if (MiniVpnService.running) {
            Toast.makeText(this, "正在切到 $name…", Toast.LENGTH_SHORT).show()
            Thread {
                val ok = SeamlessSwitch.trySwitch(name)
                runOnUiThread {
                    if (ok) {
                        selectedNode = name
                        prefs.edit().putString("selected_node", name).apply()
                        Toast.makeText(this, "已切到 $name", Toast.LENGTH_SHORT).show()
                        recreate()
                    } else {
                        Toast.makeText(this, "切换失败，核心没响应", Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
        } else {
            selectedNode = name
            prefs.edit().putString("selected_node", name).apply()
            Toast.makeText(this, "已选 $name，打开开关就用它", Toast.LENGTH_SHORT).show()
            recreate()
        }
    }

    private fun moveNodeToGroup(nodeName: String, groupName: String) {
        val allNames = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        val defs = ArrayList(groups)
        // 先从所有组里拿掉
        for (i in defs.indices) {
            if (defs[i].members.contains(nodeName)) {
                defs[i] = ProxyGroups.GroupDef(
                    defs[i].name, defs[i].type,
                    defs[i].members.filter { it != nodeName }
                )
            }
        }
        if (groupName == ConfigGen.AUTO_GROUP_NAME) {
            // 拖回自动选择 = 不进任何自建组
        } else {
            val gi = defs.indexOfFirst { it.name == groupName }
            if (gi >= 0) {
                defs[gi] = ProxyGroups.GroupDef(
                    defs[gi].name, defs[gi].type,
                    defs[gi].members + nodeName
                )
            }
        }
        prefs.edit().putString("custom_groups", ProxyGroups.toStored(defs)).apply()
        Toast.makeText(this, "$nodeName 已划到 $groupName（下次启动代理生效）", Toast.LENGTH_SHORT).show()
        recreate()
    }

    private fun loadCustomRules(): List<String> {
        val text = prefs.getString("custom_rules", null) ?: return emptyList()
        return text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun ruleRow(
        item: NodeMap.RuleItem, index: Int, all: List<NodeMap.RuleItem>,
        textColor: Int, secColor: Int, accent: Int
    ): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.setPadding(dp(10), dp(8), dp(10), dp(8))
        row.background = SkinApplier.glassCard(SkinApplier.skinIsDark(SkinApplier.currentSkin(prefs)))
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, dp(4), 0, dp(4))
        row.layoutParams = lp
        val tv = TextView(this)
        tv.text = "${index + 1}. ${item.type} ${item.match} → ${item.target}"
        tv.textSize = 13f
        tv.setTextColor(textColor)
        tv.maxLines = 1
        tv.ellipsize = android.text.TextUtils.TruncateAt.END
        row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val handle = TextView(this)
        handle.text = "⇅"
        handle.textSize = 16f
        handle.setTextColor(accent)
        handle.setPadding(dp(8), 0, 0, 0)
        row.addView(handle)
        row.tag = index
        row.setOnLongClickListener { v ->
            val data = ClipData.newPlainText("rule", index.toString())
            v.startDragAndDrop(data, View.DragShadowBuilder(v), v, 0)
            true
        }
        row.setOnDragListener { _, event ->
            if (event.action == DragEvent.ACTION_DROP) {
                val from = event.clipData?.getItemAt(0)?.text?.toString()?.toIntOrNull()
                if (from != null && from != index) {
                    val reordered = NodeMap.moveRule(all, from, index)
                    prefs.edit().putString(
                        "custom_rules", NodeMap.rulesToText(reordered).joinToString("\n")
                    ).apply()
                    Toast.makeText(this, "规则顺序已调", Toast.LENGTH_SHORT).show()
                    recreate()
                }
                true
            } else true
        }
        return row
    }
}
