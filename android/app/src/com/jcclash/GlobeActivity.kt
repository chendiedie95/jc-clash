package com.jcclash

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 3D 地球选节点（v2.3.4 视觉层，按 jcgo-globe-2.3.4.html 效果图）。
 *
 * - 深色星空底 + GlobeView（纯 Canvas，无 GL，静止不重绘）；
 * - 地区 chips：全部节点 / 美国 / 亚洲 / 欧洲（按国家码筛）；
 * - 下方选中节点玻璃卡（名 + 协议徽章 + 延迟）；
 * - 注脚 “拖动旋转地球 · 点节点直接切换”。
 *
 * 点节点：运行中不断流切换，没开则只选定；国家码从节点名猜，
 * 猜不到的放在默认位置（不丢节点）。
 * 默认轻量：GlobeView 只在拖动/点选时重绘，没有动画循环；
 * 从 “更多” 进来即视为用户要看地球，GlobeMath.PREF_ENABLED 记 true。
 */
class GlobeActivity : Activity() {

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var globe: GlobeView
    private lateinit var tvSelName: TextView
    private lateinit var tvSelInfo: TextView
    private var allDots: List<GlobeView.NodeDot> = emptyList()
    private var filter = "全部"
    private var selectedNode: String? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
        prefs.edit().putBoolean(GlobeMath.PREF_ENABLED, true).apply()
        selectedNode = prefs.getString("selected_node", null)

        val root = android.widget.FrameLayout(this)
        val bg = GlassBackgroundView(this)
        bg.mode = GlassKit.Mode.OFF
        bg.dark = true
        root.addView(bg, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val pad = dp(16)
        col.setPadding(pad, pad, pad, 0)

        val tvTitle = TextView(this)
        tvTitle.text = "地球选节点"
        tvTitle.textSize = 24f
        tvTitle.setTypeface(null, android.graphics.Typeface.BOLD)
        tvTitle.setTextColor(0xFFE8EDF7.toInt())
        col.addView(tvTitle)

        val tvSub = TextView(this)
        tvSub.text = "拖动旋转地球 · 点节点直接切换"
        tvSub.textSize = 12f
        tvSub.setTextColor(0xFF8A97B0.toInt())
        tvSub.setPadding(0, dp(4), 0, dp(8))
        col.addView(tvSub)

        // 地区 chips
        val chipsRow = LinearLayout(this)
        chipsRow.orientation = LinearLayout.HORIZONTAL
        for (region in listOf("全部", "美国", "亚洲", "欧洲")) {
            val chip = chipView(region)
            chip.setOnClickListener {
                filter = region
                applyFilter()
                refreshChips(chipsRow)
            }
            chipsRow.addView(chip)
        }
        col.addView(chipsRow)

        // 地球
        globe = GlobeView(this)
        val globeParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )
        col.addView(globe, globeParams)
        globe.onNodeTap = { name -> switchToNode(name) }

        // 选中节点玻璃卡
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.setPadding(dp(14), dp(12), dp(14), dp(12))
        card.background = SkinApplier.glassCard(true)
        val cardLp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        cardLp.setMargins(0, dp(8), 0, dp(16))
        card.layoutParams = cardLp
        tvSelName = TextView(this)
        tvSelName.textSize = 16f
        tvSelName.setTypeface(null, android.graphics.Typeface.BOLD)
        tvSelName.setTextColor(0xFFE8EDF7.toInt())
        card.addView(tvSelName)
        tvSelInfo = TextView(this)
        tvSelInfo.textSize = 12f
        tvSelInfo.setTextColor(0xFF8A97B0.toInt())
        card.addView(tvSelInfo)
        col.addView(card)

        // 不用 ScrollView：地球卡要占满剩余高度（weight=1），ScrollView
        // 里 weight 算不出来，地球会变成 0 高。内容就标题+chips+地球+一张卡，
        // 一屏放得下。
        root.addView(col, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        refreshChips(chipsRow)
        buildDots()
        updateSelectedCard()
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun chipView(region: String): TextView {
        val tv = TextView(this)
        tv.text = region
        tv.textSize = 13f
        tv.setPadding(dp(14), dp(8), dp(14), dp(8))
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, dp(8), 0)
        tv.layoutParams = lp
        return tv
    }

    private fun refreshChips(row: LinearLayout) {
        for (i in 0 until row.childCount) {
            val tv = row.getChildAt(i) as TextView
            val active = tv.text.toString() == filter
            tv.setTextColor(if (active) Color.WHITE else 0xFF8A97B0.toInt())
            val bg = android.graphics.drawable.GradientDrawable()
            bg.shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            bg.cornerRadius = dp(16).toFloat()
            if (active) {
                bg.setColor(0xFF2F7CF6.toInt())
            } else {
                bg.setColor(0xFF1A2338.toInt())
                bg.setStroke(dp(1).toInt(), 0xFF2A3550.toInt())
            }
            tv.background = bg
        }
    }

    private fun buildDots() {
        val names = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        val dots = ArrayList<GlobeView.NodeDot>()
        val colors = intArrayOf(
            0xFF34D399.toInt(), 0xFFFBBF24.toInt(), 0xFFA78BFA.toInt(), 0xFF5B9BFF.toInt()
        )
        for ((i, name) in names.withIndex()) {
            val code = RegionUtil.codeFor(name)
            val latLon = GlobeMath.latLonFor(code.ifEmpty { null })
                ?: Pair(10.0 + (i % 5) * 12.0, -60.0 + (i % 6) * 40.0)
            dots.add(GlobeView.NodeDot(
                name, latLon.first, latLon.second,
                colors[i % colors.size],
                name == selectedNode
            ))
        }
        allDots = dots
        applyFilter()
    }

    private fun applyFilter() {
        val filtered = when (filter) {
            "美国" -> allDots.filter { RegionUtil.codeFor(it.name) == "US" }
            "亚洲" -> allDots.filter {
                RegionUtil.codeFor(it.name) in setOf(
                    "JP", "SG", "HK", "TW", "KR", "CN", "MY", "TH", "VN", "IN"
                )
            }
            "欧洲" -> allDots.filter {
                RegionUtil.codeFor(it.name) in setOf(
                    "GB", "DE", "FR", "NL", "RU", "TR"
                )
            }
            else -> allDots
        }
        globe.nodes = filtered
        if (filtered.isEmpty()) {
            Toast.makeText(this, "这个地区没有节点", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateSelectedCard() {
        val name = selectedNode ?: "未选节点"
        tvSelName.text = name
        val cached = DelayArchive.cached(filesDir, name, System.currentTimeMillis())
        val proxies = SubStore.loadProxies(prefs, filesDir)
        val proto = proxies.firstOrNull { it["name"] == name }
            ?.get("type") as? String ?: ""
        tvSelInfo.text = buildString {
            if (proto.isNotEmpty()) append(proto).append(" · ")
            append(if (cached != null) "延迟约 ${cached}ms（缓存）" else "还没测过延迟")
            append(if (MiniVpnService.running) " · 代理运行中" else " · 代理未开")
        }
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
                        markSelected(name)
                        updateSelectedCard()
                        Toast.makeText(this, "已切到 $name", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "切换失败，核心没响应", Toast.LENGTH_SHORT).show()
                    }
                }
            }.start()
        } else {
            selectedNode = name
            prefs.edit().putString("selected_node", name).apply()
            markSelected(name)
            updateSelectedCard()
            Toast.makeText(this, "已选 $name，打开开关就用它", Toast.LENGTH_SHORT).show()
        }
    }

    private fun markSelected(name: String) {
        for (d in allDots) d.selected = d.name == name
        globe.nodes = globe.nodes // 触发重绘
    }
}
