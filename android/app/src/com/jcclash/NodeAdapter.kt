package com.jcclash

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView

/**
 * 节点列表适配器：每行左边节点名，右边延迟。
 * 延迟：null=还没测，-1=超时/测不到，>=0 是毫秒数。
 * 第一行是“自动选择”，不是真实节点。
 * 由 NodeAdapter.java 迁移而来：类名、包名、公开接口不变。
 * NodeItem 的字段加了 @JvmField：Java 调用方直接读写字段。
 */
class NodeAdapter(private val ctx: Context) : BaseAdapter() {

    class NodeItem(
        @JvmField val name: String,
        @JvmField val isAuto: Boolean
    ) {
        /** null=未测速，-1=超时，>=0=毫秒数。 */
        @JvmField
        var delayMs: Long? = null

        /** 两次采样的抖动（毫秒），null=未测/不足两次成功。 */
        @JvmField
        var jitterMs: Int? = null

        /** 协议类型（小写，如 vless / hysteria2），MainActivity 从订阅里填。 */
        @JvmField
        var proto: String = ""

        /** 副标题（地区，如 美国；认不出来为空，界面隐藏那行）。 */
        @JvmField
        var subtitle: String = ""

        /** v2.8.0：出口探针结果（“美国 · AS55990 Hostinger”；没测过为 null）。 */
        @JvmField
        var exitText: String? = null

        /** 真活检测失败次数（0=两次都通）。 */
        @JvmField
        var fails: Int = 0

        /** 测速用的方法（"HTTP"/"TCP"，没测过为 null）。 */
        @JvmField
        var delayMethod: String? = null

        /** 测速失败的原因（"控制器连不上"这类短句，成功时为 null）。 */
        @JvmField
        var delayFail: String? = null

        /** 近 7 天可用率文案（"近 7 天可用率 92%"；7 天内没测过为 null，不显示）。 */
        @JvmField
        var stabilityText: String? = null

        /** 真活检测结果：平均延迟、抖动、丢包。 */
        fun setLiveness(avgMs: Int, jitterMs: Int, fails: Int) {
            this.delayMs = avgMs.toLong()
            this.jitterMs = jitterMs
            this.fails = fails
        }

        /** 详细测速结果：延迟 + 方法 + 失败原因（失败时原因代替方法显示）。 */
        fun setDelayResult(result: DelayTester.DelayResult, jitterMs: Int, fails: Int) {
            this.delayMs = result.ms.toLong()
            this.jitterMs = jitterMs
            this.fails = fails
            this.delayMethod = if (result.ok()) {
                DelayTester.methodLabel(result.method)
            } else {
                null
            }
            this.delayFail = if (result.ok()) null else DelayTester.reasonText(result.reason) + result.extra
        }

        /** 抖动大或偶尔丢包（但还活着）。 */
        fun shaky(): Boolean {
            val d = delayMs ?: return false
            if (d < 0) return false
            return jitterMs != null && (jitterMs!! > DelayTester.JITTER_WARN_MS || fails > 0)
        }

        /**
         * 国旗缓存：RegionUtil.detect 是 32 个地区 × 关键词线性扫，
         * 行绑定时每行都算一次太浪费；节点名建好后不变，算一次存起来。
         */
        @JvmField
        var flagCache: String? = null

        /** 国旗 emoji（第一次算完缓存，之后直接返回）。 */
        fun flag(): String {
            val c = flagCache
            if (c != null) return c
            val f = RegionUtil.flagFor(name)
            flagCache = f
            return f
        }
    }

    private val items = ArrayList<NodeItem>()
    private var selectedPos = -1
    /** 收藏的节点名（MainActivity 从 prefs 传入，显示时名前挂 ★）。 */
    private var favorites: Set<String> = emptySet()

    // ---- 行绑定缓存：皮肤/玻璃/色值/卡片背景只算一次 ----
    // 皮肤与玻璃档位变了 MainActivity 会 recreate，适配器生命周期内主题
    // 不变；所以第一次绑定时读一次 prefs、建好两张卡片背景与色值，之后复用。
    // 原来每行每次绑定都读 SharedPreferences + 重新 new GradientDrawable，
    // 测速时每出一个结果全列表重绑一次，滑动也跟着卡。
    private var themeLoaded = false
    private var cachedSelectedBg: android.graphics.drawable.Drawable? = null
    private var cachedNormalBg: android.graphics.drawable.Drawable? = null
    private var colorMuted = 0
    private var colorRed = 0
    private var colorAmber = 0
    private var colorGreen = 0
    private var cachedAccent = 0

    /** 第一次绑定时读主题、建缓存；之后直接返回（只一个布尔判断）。 */
    private fun ensureTheme() {
        if (themeLoaded) return
        val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val skin = SkinApplier.currentSkin(prefs)
        // v2.7.2：节点卡片深浅只跟主题档走（ThemeMode.isNight），
        // 皮肤只管主色描边，不再因为选了墨绿/暗夜紫就出深色卡片。
        val dark = ThemeMode.isNight(ctx)
        val glassMode = GlassKit.modeFrom(prefs.getString(GlassKit.PREF_GLASS, "light"))
        cachedSelectedBg = SkinApplier.selectedNodeCard(skin, dark, glassMode)
        cachedNormalBg = SkinApplier.nodeCard(
            skin, dark, glassMode != GlassKit.Mode.OFF, glassMode
        )
        val res = ctx.resources
        colorMuted = res.getColor(R.color.text_muted)
        colorRed = res.getColor(R.color.red_warn)
        colorAmber = res.getColor(R.color.amber_mid)
        colorGreen = res.getColor(R.color.green_on)
        cachedAccent = SkinApplier.currentAccent
        themeLoaded = true
    }

    fun setFavorites(f: Set<String>) {
        favorites = f
        notifyDataSetChanged()
    }

    /**
     * 置灰的节点名（2b 步骤③：自研核模式下不适用节点；默认核心模式下传空集）。
     * 置灰只是视觉提示，点它仍由 MainActivity 拦截并提示原因。
     */
    private var greyedNames: Set<String> = emptySet()

    fun setGreyedNames(names: Set<String>) {
        greyedNames = names
        notifyDataSetChanged()
    }

    /**
     * 批量更新：收藏 + 列表 + 选中 + 置灰一次设完，只 notify 一次。
     * 原来 refreshNodeList 里 setFavorites / setItems / setGreyedNames
     * 各 notify 一次，测速时每出一个节点结果就全列表重绑 3 遍。
     */
    fun setAll(f: Set<String>, newItems: List<NodeItem>, selected: Int, greyed: Set<String>) {
        favorites = f
        items.clear()
        items.addAll(newItems)
        selectedPos = selected
        greyedNames = greyed
        notifyDataSetChanged()
    }

    fun setItems(newItems: List<NodeItem>, selected: Int) {
        items.clear()
        items.addAll(newItems)
        selectedPos = selected
        notifyDataSetChanged()
    }

    fun setSelected(pos: Int) {
        selectedPos = pos
        notifyDataSetChanged()
    }

    fun setDelay(pos: Int, delayMs: Long?) {
        if (pos < 0 || pos >= items.size) return
        items[pos].delayMs = delayMs
        notifyDataSetChanged()
    }

    fun getItemAt(pos: Int): NodeItem {
        return items[pos]
    }

    override fun getCount(): Int {
        return items.size
    }

    override fun getItem(position: Int): Any? {
        return items[position]
    }

    override fun getItemId(position: Int): Long {
        return position.toLong()
    }

    /**
     * 行 ViewHolder（v2.7.2）：原来每次绑定都 findViewById 7 次
     * （每行每帧都走 7 遍视图树查找）；现在只在 inflate 时查一次
     * 存在 tag 里，复用行直接取。lastSelected 记上次的选中态，
     * 选中态没变就不重建背景（newDrawable 每行每绑一次也是分配）。
     */
    private class RowHolder(
        val tvName: TextView,
        val tvSub: TextView,
        val tvProto: TextView,
        val tvStability: TextView,
        val tvBadge: TextView,
        val tvDelay: TextView,
        val tvCheck: TextView,
        var lastSelected: Boolean? = null
    )

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        var v = convertView
        val holder: RowHolder
        if (v == null) {
            v = LayoutInflater.from(ctx).inflate(R.layout.item_node, parent, false)
            holder = RowHolder(
                v.findViewById(R.id.tv_node_name),
                v.findViewById(R.id.tv_node_sub),
                v.findViewById(R.id.tv_node_proto),
                v.findViewById(R.id.tv_node_stability),
                v.findViewById(R.id.tv_node_badge),
                v.findViewById(R.id.tv_node_delay),
                v.findViewById(R.id.tv_node_check)
            )
            v.tag = holder
        } else {
            holder = v.tag as RowHolder
        }
        ensureTheme()
        val item = items[position]
        val selected = position == selectedPos
        // 2b 步骤③：自研核模式下不适用节点整行置灰（alpha 0.45；选中行不置灰）。
        v.alpha = if (!item.isAuto && !selected && greyedNames.contains(item.name)) 0.45f else 1.0f
        val tvName = holder.tvName
        val tvSub = holder.tvSub
        val tvProto = holder.tvProto
        val tvStability = holder.tvStability
        val tvBadge = holder.tvBadge
        val tvDelay = holder.tvDelay
        val tvCheck = holder.tvCheck
        // 节点名前挂国旗（按名字识别地区，认不出来不挂）；收藏的再挂一颗 ★
        // 国旗走 NodeItem.flag() 的缓存，不再每行重算地区匹配。
        val flag = if (item.isAuto) "" else item.flag()
        val star = if (!item.isAuto && favorites.contains(item.name)) "★ " else ""
        tvName.text = if (item.isAuto) item.name + "（按延迟最快）"
        else if (flag.isEmpty()) star + item.name else star + flag + " " + item.name
        // 副标题是地区（认不出来就不显示那行）；“自动选择”没有副标题
        // v2.8.0：探到出口归属就显示出口（国家 · 运营商），比名字猜的地区更准。
        val subText = if (!item.isAuto && !item.exitText.isNullOrEmpty()) item.exitText!!
            else item.subtitle
        if (!item.isAuto && subText.isNotEmpty()) {
            tvSub.text = subText
            tvSub.visibility = View.VISIBLE
        } else {
            tvSub.visibility = View.GONE
        }
        // 协议小字：名字下面一行写协议（VLESS / Trojan / SS…），
        // 与右边的协议徽章是同一份数据；协议为空或“自动选择”时隐藏这行。
        // 注意：labelFor 对未知协议返回“其他”，所以先判原始 proto 非空，
        // 拿不到协议就留空、不写“其他”凑数。
        if (!item.isAuto && item.proto.isNotBlank()) {
            tvProto.text = ProtocolFilter.labelFor(item.proto)
            tvProto.visibility = View.VISIBLE
        } else {
            tvProto.visibility = View.GONE
        }
        // 稳定性：近 7 天可用率（7 天内没测过就不显示这行，别瞎写）
        if (!item.isAuto && item.stabilityText != null) {
            tvStability.text = item.stabilityText
            tvStability.visibility = View.VISIBLE
        } else {
            tvStability.visibility = View.GONE
        }
        // 协议徽章：背景按协议区分（VLESS / Hy2 / 其他）；字色统一走皮肤主色
        // （下面会再设一次 currentAccent，这里的三处 setTextColor 是死代码，
        // 已删掉——原来每行还为此各调一次 getColor）。
        if (item.isAuto) {
            tvBadge.visibility = View.GONE
        } else {
            val label = ProtocolFilter.labelFor(item.proto)
            tvBadge.text = label
            when (label) {
                "VLESS" -> tvBadge.setBackgroundResource(R.drawable.badge_vless)
                "Hy2" -> tvBadge.setBackgroundResource(R.drawable.badge_hy)
                else -> tvBadge.setBackgroundResource(R.drawable.badge_other)
            }
            tvBadge.visibility = View.VISIBLE
        }
        val d = item.delayMs
        if (item.isAuto) {
            tvDelay.text = ""
        } else if (d == null) {
            tvDelay.text = "—"
            tvDelay.setTextColor(colorMuted)
        } else if (d < 0) {
            // 失败不只写“不通”，写清是哪一步失败（控制器连不上 / 节点超时 / 地址不通）
            tvDelay.text = "不通" + if (item.delayFail.isNullOrEmpty()) "" else " · " + item.delayFail
            tvDelay.setTextColor(colorRed)
        } else if (item.shaky()) {
            // 抖动大 / 偶尔丢包：琥珀色标出来，顺带标测速方法
            val methodSuffix =
                if (item.delayMethod.isNullOrEmpty()) "" else " · " + item.delayMethod
            tvDelay.text = d.toString() + "ms" + methodSuffix +
                if (item.fails > 0) " · 丢包" else " · 抖动"
            tvDelay.setTextColor(colorAmber)
        } else {
            // 成功：延迟数字顺带标用的哪种方法，如 123ms · TCP
            tvDelay.text = d.toString() + "ms" +
                if (item.delayMethod.isNullOrEmpty()) "" else " · " + item.delayMethod
            tvDelay.setTextColor(
                if (d < 300) colorGreen
                else if (d < 800) colorAmber
                else colorRed
            )
        }
        // 选中行：卡片描蓝边 + 右边打勾；未选中：玻璃卡片
        // v2.3.4 换肤：非默认蓝皮肤时描边与徽章字色走皮肤主色
        // 2.7 液态玻璃：所有皮肤都按当前玻璃档位走（关 → 素卡，
        // 轻量/完整 → 半透明 + 细边 + 顶部高光），不再分蓝皮肤走 XML
        // 卡片背景走 ensureTheme() 建好的缓存模板，每行用 constantState
        // new 出一个新实例（只共享配置，bounds/回调各自独立）——不能
        // 把同一个 Drawable 实例直接当多行背景用，否则各行的 bounds
        // 会互相覆盖、背景错位。
        tvCheck.visibility = if (selected) View.VISIBLE else View.GONE
        // 选中态没变：复用行上已有的背景实例，不再每绑一次就
        // newDrawable 一个新的（同一行反复绑定的分配省掉）。
        if (holder.lastSelected != selected) {
            val bgTemplate = if (selected) cachedSelectedBg else cachedNormalBg
            v.background = bgTemplate?.constantState?.newDrawable() ?: bgTemplate
            holder.lastSelected = selected
        }
        tvBadge.setTextColor(cachedAccent)
        tvCheck.setTextColor(cachedAccent)
        return v
    }
}
