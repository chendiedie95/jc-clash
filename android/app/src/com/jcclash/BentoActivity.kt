package com.jcclash

import android.app.Activity
import android.content.Context
import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.DragEvent
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.jcclash.core.MihomoCore
import org.json.JSONObject

/**
 * Bento 自由拼卡片主页（v2.3.4 视觉层，按 jcgo-bento-2.3.4.html 效果图）。
 *
 * 效果图要素：
 * - 浅色玻璃底 + 光斑（复用 GlassBackgroundView）；
 * - 标题行右 “✎ 编辑卡片”；
 * - 2 列网格，间距 12，卡片圆角 18、玻璃底；
 * - 卡片：开关（74px mini 圆开关 + 节点名）、今日流量（大数字）、
 *   实时速率（宽卡，↓/↑ 大数字 + 进度条）、最快节点、订阅、
 *   健康卡、体检、快捷开关；
 * - 注脚 “卡片自由显隐、排序、换大小 · 长按拖动”。
 *
 * 本实现卡片内容全部真实数据（不编数）：
 * - 开关卡：点按真切代理（走 MainActivity BENTO_TOGGLE）；
 * - 今日流量：NodeTraffic 当天本机总量；
 * - 实时速率：核心流量接口 2 秒轮询（核心没跑就显示 “—”）；
 * - 当前节点/延迟：选中节点 + 测速缓存；
 * - 订阅：SubStore 条数与节点数；
 * - 内存：MemStats 实测 App 自身内存；
 * - 测速/诊断/本地网络：点开跳回主界面 / 更多页对应功能。
 *
 * 编辑模式：点 “✎ 编辑卡片” 进入，长按卡片拖动换位置（startDragAndDrop
 * + GridLayout 落点重排），每张卡右上角有 “宽/窄” 与 “显/隐”
 * 小按钮，改完自动保存到 BentoHome 偏好。
 * 流畅度：只在拖动/点选时重建网格，速率轮询只改两个数字 TextView，
 * 不重建卡片。
 */
class BentoActivity : Activity() {

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var grid: GridLayout
    private var editing = false
    private var cards: List<BentoHome.Card> = emptyList()
    private val handler = Handler(Looper.getMainLooper())
    private var speedViews: Pair<TextView, TextView>? = null
    private var switchLabel: TextView? = null
    private var dragFrom = -1
    private val speedMeter = SpeedMeter()

    private val speedRunnable = object : Runnable {
        override fun run() {
            updateSpeedViews()
            handler.postDelayed(this, 2000)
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

        // 根：玻璃背景 + 滚动列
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

        // 标题行：JCGo + 编辑卡片
        val titleRow = LinearLayout(this)
        titleRow.orientation = LinearLayout.HORIZONTAL
        titleRow.gravity = android.view.Gravity.CENTER_VERTICAL
        val tvTitle = TextView(this)
        tvTitle.text = "JCGo"
        tvTitle.textSize = 24f
        tvTitle.setTypeface(null, android.graphics.Typeface.BOLD)
        tvTitle.setTextColor(GlassKit.parseColor(skin.text, 0xFF1F2A3D.toInt()))
        titleRow.addView(tvTitle)
        val spacer = View(this)
        titleRow.addView(spacer, LinearLayout.LayoutParams(0, 0, 1f))
        val btnEdit = TextView(this)
        btnEdit.text = "✎ 编辑卡片"
        btnEdit.textSize = 13f
        btnEdit.setPadding(dp(12), dp(8), dp(12), dp(8))
        btnEdit.setTextColor(GlassKit.parseColor(skin.accent, 0xFF2F7CF6.toInt()))
        btnEdit.background = SkinApplier.glassCard(dark)
        btnEdit.setOnClickListener {
            editing = !editing
            btnEdit.text = if (editing) "完成" else "✎ 编辑卡片"
            rebuildGrid()
        }
        titleRow.addView(btnEdit)
        col.addView(titleRow)

        val tvSub = TextView(this)
        tvSub.text = "卡片自由显隐、排序、换大小 · 长按拖动"
        tvSub.textSize = 12f
        tvSub.setTextColor(GlassKit.parseColor(skin.secondary, 0xFF5A6B85.toInt()))
        tvSub.setPadding(0, dp(4), 0, dp(12))
        col.addView(tvSub)

        grid = GridLayout(this)
        grid.columnCount = 2
        grid.useDefaultMargins = false
        col.addView(grid)
        scroll.addView(col)
        root.addView(scroll, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)

        rebuildGrid()
        handler.post(speedRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(speedRunnable)
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun rebuildGrid() {
        val skin = SkinApplier.currentSkin(prefs)
        val glass = SkinApplier.currentGlassMode(prefs)
        val dark = SkinApplier.skinIsDark(skin)
        cards = if (editing) {
            BentoHome.allCards(prefs.getString(BentoHome.PREF_CARDS, null))
        } else {
            BentoHome.visibleCards(prefs.getString(BentoHome.PREF_CARDS, null))
        }
        grid.removeAllViews()
        speedViews = null
        switchLabel = null
        for ((index, card) in cards.withIndex()) {
            val view = buildCard(card, skin, glass, dark)
            val params = GridLayout.LayoutParams()
            params.columnSpec = GridLayout.spec(
                GridLayout.UNDEFINED, if (card.wide) 2 else 1, 1f
            )
            params.rowSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
            params.setMargins(dp(6), dp(6), dp(6), dp(6))
            params.width = 0
            view.layoutParams = params
            view.tag = index
            if (editing) {
                view.setOnLongClickListener { v ->
                    dragFrom = v.tag as Int
                    val data = ClipData.newPlainText("bento", card.id)
                    val shadow = View.DragShadowBuilder(v)
                    v.startDragAndDrop(data, shadow, v, 0)
                    true
                }
            }
            grid.addView(view)
        }
        grid.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DROP -> {
                    val to = dropIndex(event.x, event.y)
                    if (dragFrom >= 0 && to >= 0 && dragFrom != to) {
                        moveCard(dragFrom, to)
                    }
                    dragFrom = -1
                    true
                }
                else -> true
            }
        }
    }

    /** 按落点算目标位置（按行估算：y 除以卡高约 110dp）。 */
    private fun dropIndex(x: Float, y: Float): Int {
        val col = if (x > grid.width / 2) 1 else 0
        val row = (y / dp(110)).toInt().coerceAtLeast(0)
        return (row * 2 + col).coerceAtMost(cards.size - 1)
    }

    private fun moveCard(from: Int, to: Int) {
        val reordered = BentoHome.move(cards, from, to)
        saveOrder(reordered)
        rebuildGrid()
    }

    private fun saveOrder(ordered: List<BentoHome.Card>) {
        val all = BentoHome.allCards(prefs.getString(BentoHome.PREF_CARDS, null))
        val curVis = BentoHome.visibleCards(prefs.getString(BentoHome.PREF_CARDS, null))
        val vis = HashMap<String, Boolean>()
        val wide = HashMap<String, Boolean>()
        for (c in all) {
            // 拖动只改顺序，不改显隐：显隐照拖动前的来
            vis[c.id] = curVis.any { it.id == c.id }
            wide[c.id] = c.wide
        }
        // 编辑态：当前列表即全部卡片，顺序按拖动结果
        val order = HashMap<String, Int>()
        for ((i, c) in ordered.withIndex()) order[c.id] = i
        // 没在列表里的卡排最后
        var next = ordered.size
        for (c in all) {
            if (!order.containsKey(c.id)) order[c.id] = next++
        }
        prefs.edit().putString(
            BentoHome.PREF_CARDS,
            BentoHome.prefsToStored(vis, order, wide)
        ).apply()
    }

    private fun buildCard(
        card: BentoHome.Card,
        skin: BeautyKit.Skin,
        glass: GlassKit.Mode,
        dark: Boolean
    ): View {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(14), dp(12), dp(14), dp(12))
        box.background = if (glass == GlassKit.Mode.OFF) {
            val d = android.graphics.drawable.GradientDrawable()
            d.shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            d.cornerRadius = dp(18).toFloat()
            d.setColor(if (dark) 0xFF1A2338.toInt() else Color.WHITE)
            d
        } else {
            SkinApplier.glassCard(dark)
        }
        box.minimumHeight = dp(96)
        val textColor = GlassKit.parseColor(skin.text, 0xFF1F2A3D.toInt())
        val secColor = GlassKit.parseColor(skin.secondary, 0xFF5A6B85.toInt())
        val accent = GlassKit.parseColor(skin.accent, 0xFF2F7CF6.toInt())

        fun titleView(t: String): TextView {
            val tv = TextView(this)
            tv.text = t
            tv.textSize = 12f
            tv.setTextColor(secColor)
            return tv
        }

        fun bigView(t: String): TextView {
            val tv = TextView(this)
            tv.text = t
            tv.textSize = 24f
            tv.setTypeface(null, android.graphics.Typeface.BOLD)
            tv.setTextColor(textColor)
            return tv
        }

        when (card.id) {
            "switch" -> {
                box.addView(titleView("代理开关"))
                val row = LinearLayout(this)
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = android.view.Gravity.CENTER_VERTICAL
                val dot = View(this)
                val running = MiniVpnService.running
                val dotBg = android.graphics.drawable.GradientDrawable()
                dotBg.shape = android.graphics.drawable.GradientDrawable.OVAL
                dotBg.setColor(if (running) accent else 0xFF9AA0A6.toInt())
                dot.background = dotBg
                val dotSize = dp(36)
                row.addView(dot, LinearLayout.LayoutParams(dotSize, dotSize))
                val name = TextView(this)
                name.text = if (running) "已开启 · ${selectedNodeName()}" else "已关闭"
                name.textSize = 15f
                name.setTypeface(null, android.graphics.Typeface.BOLD)
                name.setTextColor(textColor)
                name.setPadding(dp(10), 0, 0, 0)
                switchLabel = name
                row.addView(name)
                box.addView(row)
                box.setOnClickListener {
                    val it = Intent(this, MainActivity::class.java)
                    it.action = "com.jcclash.BENTO_TOGGLE"
                    it.flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                    startActivity(it)
                }
            }
            "traffic_today" -> {
                box.addView(titleView("今日流量"))
                val rows = NodeTraffic.Tracker().today(filesDir, System.currentTimeMillis())
                var total = 0L
                for (r in rows) total += r.up + r.down
                box.addView(bigView(TrafficStats.formatBytes(total)))
            }
            "speed" -> {
                box.addView(titleView("实时速率"))
                val row = LinearLayout(this)
                row.orientation = LinearLayout.HORIZONTAL
                val down = bigView("↓ —")
                val up = bigView("↑ —")
                up.setPadding(dp(16), 0, 0, 0)
                row.addView(down)
                row.addView(up)
                speedViews = Pair(down, up)
                box.addView(row)
            }
            "node" -> {
                box.addView(titleView("当前节点"))
                val name = TextView(this)
                name.text = selectedNodeName()
                name.textSize = 16f
                name.setTypeface(null, android.graphics.Typeface.BOLD)
                name.setTextColor(textColor)
                name.maxLines = 1
                name.ellipsize = android.text.TextUtils.TruncateAt.END
                box.addView(name)
                val cached = DelayArchive.cached(
                    filesDir, selectedNodeName(), System.currentTimeMillis()
                )
                val sub = TextView(this)
                sub.text = if (cached != null) "延迟约 ${cached}ms（缓存）" else "还没测过延迟"
                sub.textSize = 12f
                sub.setTextColor(secColor)
                box.addView(sub)
            }
            "delay" -> {
                box.addView(titleView("最快节点"))
                val names = SubParser.names(SubStore.loadProxies(prefs, filesDir))
                var best: String? = null
                var bestMs = Int.MAX_VALUE
                for (n in names) {
                    val ms = DelayArchive.cached(
                        filesDir, n, System.currentTimeMillis()
                    ) ?: continue
                    if (ms < bestMs) {
                        bestMs = ms
                        best = n
                    }
                }
                box.addView(bigView(if (best != null) "${bestMs}ms" else "—"))
                val sub = TextView(this)
                sub.text = best ?: "还没测过延迟"
                sub.textSize = 12f
                sub.setTextColor(secColor)
                sub.maxLines = 1
                sub.ellipsize = android.text.TextUtils.TruncateAt.END
                box.addView(sub)
            }
            "sub" -> {
                box.addView(titleView("订阅"))
                val subs = SubStore.list(prefs)
                val count = SubParser.names(SubStore.loadProxies(prefs, filesDir)).size
                box.addView(bigView("${subs.size} 条 · $count 节点"))
            }
            "speedtest" -> {
                box.addView(titleView("测速"))
                box.addView(bigView("点我测速"))
                box.setOnClickListener {
                    startActivity(Intent(this, MainActivity::class.java))
                    Toast.makeText(this, "在主界面点测速", Toast.LENGTH_SHORT).show()
                }
            }
            "diagnosis" -> {
                box.addView(titleView("诊断"))
                val r = MemStats.Reading(MemStats.readSelfMb(), -1)
                box.addView(bigView("${r.appMb}MB"))
                val sub = TextView(this)
                sub.text = "App 内存实测"
                sub.textSize = 12f
                sub.setTextColor(secColor)
                box.addView(sub)
            }
            "netinfo" -> {
                box.addView(titleView("本地网络"))
                val snap = localSnapshot()
                val tv = TextView(this)
                tv.text = if (snap.ssid.isNullOrBlank()) snap.type else snap.ssid
                tv.textSize = 16f
                tv.setTypeface(null, android.graphics.Typeface.BOLD)
                tv.setTextColor(textColor)
                box.addView(tv)
                val sub = TextView(this)
                sub.text = if (snap.localIp.isNullOrBlank()) "未联网" else snap.localIp
                sub.textSize = 12f
                sub.setTextColor(secColor)
                box.addView(sub)
            }
            "memory" -> {
                box.addView(titleView("内存"))
                val r = MemStats.Reading(MemStats.readSelfMb(), -1)
                box.addView(bigView(MemStats.displayText(r)))
            }
            else -> {
                box.addView(titleView(card.title))
                box.addView(bigView("—"))
            }
        }
        if (editing) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            val btnWide = TextView(this)
            btnWide.text = if (card.wide) "宽卡 ✓" else "变宽"
            btnWide.textSize = 11f
            btnWide.setTextColor(accent)
            btnWide.setPadding(dp(4), dp(6), dp(8), 0)
            btnWide.setOnClickListener {
                toggleWide(card.id)
            }
            row.addView(btnWide)
            val btnHide = TextView(this)
            btnHide.text = "隐藏"
            btnHide.textSize = 11f
            btnHide.setTextColor(0xFFDD3333.toInt())
            btnHide.setPadding(dp(8), dp(6), dp(4), 0)
            btnHide.setOnClickListener {
                toggleVisible(card.id)
            }
            row.addView(btnHide)
            box.addView(row)
        }
        return box
    }

    private fun toggleWide(id: String) {
        val all = BentoHome.allCards(prefs.getString(BentoHome.PREF_CARDS, null))
        val vis = HashMap<String, Boolean>()
        val wide = HashMap<String, Boolean>()
        val order = HashMap<String, Int>()
        val curVis = BentoHome.visibleCards(prefs.getString(BentoHome.PREF_CARDS, null))
        for ((i, c) in all.withIndex()) {
            vis[c.id] = curVis.any { it.id == c.id }
            wide[c.id] = if (c.id == id) !c.wide else c.wide
            order[c.id] = i
        }
        prefs.edit().putString(
            BentoHome.PREF_CARDS, BentoHome.prefsToStored(vis, order, wide)
        ).apply()
        rebuildGrid()
    }

    private fun toggleVisible(id: String) {
        val all = BentoHome.allCards(prefs.getString(BentoHome.PREF_CARDS, null))
        val vis = HashMap<String, Boolean>()
        val wide = HashMap<String, Boolean>()
        val order = HashMap<String, Int>()
        val curVis = BentoHome.visibleCards(prefs.getString(BentoHome.PREF_CARDS, null))
        for ((i, c) in all.withIndex()) {
            vis[c.id] = if (c.id == id) false else curVis.any { it.id == c.id }
            wide[c.id] = c.wide
            order[c.id] = i
        }
        prefs.edit().putString(
            BentoHome.PREF_CARDS, BentoHome.prefsToStored(vis, order, wide)
        ).apply()
        rebuildGrid()
    }

    private fun selectedNodeName(): String {
        return prefs.getString("selected_node", null) ?: "未选节点"
    }

    /** 本机网络快照（SSID + 本机 IP + 类型；与主界面 currentNetSnapshot 同源）。 */
    private fun localSnapshot(): NetInfo.Snapshot {
        var ssid: String? = null
        var localIp: String? = null
        var type = "未联网"
        try {
            val cm = getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            val info = cm.activeNetworkInfo
            if (info != null && info.isConnected) {
                type = if (info.type == android.net.ConnectivityManager.TYPE_WIFI) "Wi-Fi"
                else "移动数据"
            }
            val wm = applicationContext.getSystemService(
                android.content.Context.WIFI_SERVICE
            ) as android.net.wifi.WifiManager
            val wifiInfo = wm.connectionInfo
            if (wifiInfo != null && wifiInfo.ssid != null &&
                wifiInfo.ssid != "<unknown ssid>"
            ) {
                ssid = wifiInfo.ssid.removeSurrounding("\"")
            }
            val ip = wifiInfo?.ipAddress ?: 0
            if (ip != 0) {
                localIp = "${ip and 0xFF}.${(ip shr 8) and 0xFF}." +
                    "${(ip shr 16) and 0xFF}.${(ip shr 24) and 0xFF}"
            }
        } catch (ignored: Exception) {
        }
        var gateway: String? = null
        try {
            gateway = NetInfo.parseGateway(java.io.File("/proc/net/route").readText())
        } catch (ignored: Exception) {
        }
        return NetInfo.Snapshot(ssid, localIp, gateway, null, type)
    }

    private fun updateSpeedViews() {
        val pair = speedViews ?: return
        if (!MiniVpnService.running) {
            pair.first.text = "↓ —"
            pair.second.text = "↑ —"
            return
        }
        try {
            // getTraffic 给的是累计字节，用 SpeedMeter 换算成速率
            val o = JSONObject(MihomoCore.trafficJson())
            val rates = speedMeter.sample(
                o.optLong("up"), o.optLong("down"),
                System.currentTimeMillis()
            )
            pair.first.text = "↓ " + SpeedMeter.formatRate(rates.downBps)
            pair.second.text = "↑ " + SpeedMeter.formatRate(rates.upBps)
        } catch (e: Exception) {
            // 核心接口一时读不到就留空，下次轮询再试
        }
    }
}
