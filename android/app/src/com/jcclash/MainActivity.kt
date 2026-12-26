package com.jcclash

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.jcclash.core.CoreFactory
import com.jcclash.core.MihomoCore
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * JC Clash v2.3 主界面（清新蓝）：标题栏（JC Clash + 圆形“＋”开订阅
 * 下拉菜单 + 更多）、大圆形开关、模式、节点卡片、今日流量。节点卡片
 * 右边有协议徽章（VLESS/Hy2），选节点时看徽章就行，不再单独筛协议。
 * 订阅链接原文不在主界面；订阅管理在右上角“＋”弹出的下拉菜单里
 * （一条订阅一行，点一行切换，长按删除，每行自带更新）。
 * 由 MainActivity.java 迁移而来：类名、包名、行为不变。
 * 2b 步骤②：核心调用全走 MihomoCore（Core 接口的 mihomo 实现），
 * 本类不再直调 Clash；切节点、流量轮询、节点流量快照走 Core 接口。
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_VPN = 1001
        private const val REQ_SCAN = 1002
        private const val REQ_FRIEND_NOTIF = 1003
        private const val REQ_BROWSER_IMPORT = 1004
        const val PREFS = "jc_clash"
    }

    private lateinit var spInterval: Spinner
    private lateinit var cbOnStart: CheckBox
    private lateinit var cbHideDead: CheckBox
    private lateinit var lvNodes: ListView
    private lateinit var tvStatus: TextView
    private lateinit var tvTrafficToday: TextView
    private lateinit var tvTrafficSpeed: TextView
    private lateinit var llSwitch: android.widget.LinearLayout
    private lateinit var tvSwitchLabel: TextView
    private lateinit var ivPower: ImageView
    /** 开关光晕：三圈，由深到浅往外扩（1 号光晕扩散动画）。 */
    private lateinit var vHalo1: View
    private lateinit var vHalo2: View
    private lateinit var vHalo3: View
    private lateinit var btnSort: Button

    /** 订阅下拉菜单（遮罩 + 卡片 + 行容器）。 */
    private lateinit var vDim: View
    private lateinit var svSubMenu: ScrollView
    private lateinit var llSubMenuCard: android.widget.LinearLayout
    private lateinit var tvSubCount: TextView
    private lateinit var llSubRows: android.widget.LinearLayout
    private var subMenuVisible = false
    /** 扫码回来是要“添加一条新订阅”（下拉菜单里点的），还是老导入流程。 */
    private var scanForAdd = false

    /** 更新横幅（Wi-Fi 下新版自动下好后弹在顶部，点“安装”才装）。 */
    private lateinit var llUpdateBanner: android.widget.LinearLayout
    private lateinit var tvUpdateBanner: TextView
    private lateinit var btnUpdateInstall: Button
    private lateinit var btnUpdateRetry: Button
    private lateinit var btnUpdateDismiss: Button

    /** 横幅当前对应的新版本号（安装/重试/以后再说共用）。 */
    private var pendingUpdateTag: String? = null

    private lateinit var adapter: NodeAdapter

    /** 界面当前显示的节点行（已按筛选/排序过滤）。 */
    private var nodeItems = ArrayList<NodeAdapter.NodeItem>()

    /** 全部节点行（含“自动选择”），测速结果存在这里。 */
    private var allNodeItems = ArrayList<NodeAdapter.NodeItem>()
    private var proxies = ArrayList<Map<String, Any?>>()

    /** 选中的节点名；等于 ConfigGen.AUTO_GROUP_NAME 时是“自动选择”。 */
    private var selectedNode: String? = null
    /** 分流规则（mode，见 RoutingRules；选法在“更多”里，默认懒人规则）。 */
    private var mode = ConfigGen.MODE_RULE
    /** 广告拦截开关（默认开；只在懒人规则下生效）。 */
    private var adBlock = RoutingRules.DEFAULT_AD_BLOCK

    /** Geo 分流数据库是否就绪（决定 rule 模式用完整分流还是保底规则）。 */
    private var geoReady = false

    /**
     * 乐观关：用户点了关就先按“已关闭”显示（立刻变，不等 1 秒轮询），
     * 2 秒核实跑完之前轮询不覆盖它；核实失败（还在跑）就翻回“已开启”。
     */
    private var optimisticOff = false

    /** 开关动画只在 onCreate 之后的状态变化时播，启动时那次不播。 */
    private var switchAnimArmed = false

    /** 点关后 2 秒的核实任务（还在跑就再补一次停）。 */
    private val verifyStopRunnable = Runnable { verifyStopped() }

    /** 旧服务正在销毁（STOPPING）时点开的重试次数（最多 3 次，每次 500ms）。 */
    private var startRetryCount = 0

    /** 节点列表筛选/排序：按延迟排、隐藏不通（默认开）。 */
    private var sortByDelay = false
    private var hideDead = true

    /** 断线自动切备：当前节点的连续失败计数 + 被切走的手动节点。 */
    private val failoverTracker = AutoFailover.Tracker()
    private val stableFailoverTracker = StableFailover.Tracker()
    private var lastSsidCheckMs = 0L
    private var lastNetFingerprint: String? = null
    private var mcpServer: McpServer? = null
    /** 按节点看流量：/connections 快照的增量跟踪器。 */
    private val nodeTrafficTracker = NodeTraffic.Tracker()
    /** 核心启动失败里已经记过一次的错误（同一条错误只记一次）。 */
    private var failoverErrorSeen: String? = null

    /** 上次记流量统计的时间（节流：最多 5 秒记一次）。 */
    private var lastTrafficRecordMs = 0L

    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var poller: Runnable
    private var wasRunning = false
    private var delayTestRunning = false
    private var spinnerReady = false
    /** onCreate 时生效的深色模式；回前台时发现变了就重建应用。 */
    private var appliedThemeMode = ThemeMode.MODE_LIGHT
    private var appliedSkinId = "blue"
    private var appliedGlass = "light"

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            refreshStateUi()
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        appliedThemeMode = ThemeMode.currentMode(this)
        // v2.3.4：应用主题皮肤 + 液态玻璃（按效果图；默认清新蓝+轻量玻璃）
        val rootMain = findViewById<android.view.ViewGroup>(R.id.root_main)
        SkinApplier.applyMain(
            this, prefs, rootMain,
            findViewById(R.id.tv_title_go),
            findViewById(R.id.tv_subtitle),
            appliedThemeMode == ThemeMode.MODE_DARK
        )
        appliedSkinId = prefs.getString("skin", "blue") ?: "blue"
        appliedGlass = prefs.getString(GlassKit.PREF_GLASS, "light") ?: "light"
        // 防后门：联网记录写到本机 files 目录（订阅/出口/诊断共用）
        SubFetcher.setLogDir(filesDir)
        ExitInfo.setLogDir(filesDir)
        DiagnosisRunner.setLogDir(filesDir)
        // 多订阅：老版本只有一条订阅时迁移成第 0 条
        SubStore.ensureMigrated(prefs, filesDir)
        // 2.6：匿名使用统计每天一次（开关默认关闭；后台线程上报，不阻塞启动）。
        Thread { reportUsageStats() }.start()
        spInterval = findViewById(R.id.sp_interval)
        cbOnStart = findViewById(R.id.cb_on_start)
        cbHideDead = findViewById(R.id.cb_hide_dead)
        lvNodes = findViewById(R.id.lv_nodes)
        tvStatus = findViewById(R.id.tv_status)
        tvTrafficToday = findViewById(R.id.tv_traffic_today)
        tvTrafficSpeed = findViewById(R.id.tv_traffic_speed)
        // 流量卡片点开：每个节点今天各用了多少（上行/下行分开，按用量排）
        findViewById<View>(R.id.ll_traffic_card).setOnClickListener {
            showNodeTrafficDialog()
        }
        llSwitch = findViewById(R.id.ll_switch)
        tvSwitchLabel = findViewById(R.id.tv_switch_label)
        ivPower = findViewById(R.id.iv_power)
        vHalo1 = findViewById(R.id.v_halo1)
        vHalo2 = findViewById(R.id.v_halo2)
        vHalo3 = findViewById(R.id.v_halo3)
        btnSort = findViewById(R.id.btn_sort)
        vDim = findViewById(R.id.v_dim)
        svSubMenu = findViewById(R.id.sv_sub_menu)
        llSubMenuCard = findViewById(R.id.ll_sub_menu_card)
        tvSubCount = findViewById(R.id.tv_sub_count)
        llSubRows = findViewById(R.id.ll_sub_rows)
        llUpdateBanner = findViewById(R.id.ll_update_banner)
        tvUpdateBanner = findViewById(R.id.tv_update_banner)
        btnUpdateInstall = findViewById(R.id.btn_update_install)
        btnUpdateRetry = findViewById(R.id.btn_update_retry)
        btnUpdateDismiss = findViewById(R.id.btn_update_dismiss)
        // 横幅三个按钮：安装走系统安装器（用户点确认才装），
        // 重试是用户主动点的才重新下载，以后再说记下版本不再问。
        btnUpdateInstall.setOnClickListener {
            val tag = pendingUpdateTag ?: return@setOnClickListener
            installCachedUpdate(tag)
        }
        btnUpdateRetry.setOnClickListener {
            val tag = pendingUpdateTag ?: return@setOnClickListener
            hideUpdateBanner()
            downloadAppUpdate(tag)
        }
        btnUpdateDismiss.setOnClickListener {
            val tag = pendingUpdateTag
            if (tag != null) {
                prefs.edit().putString("app_update_dismissed_tag", tag).apply()
            }
            hideUpdateBanner()
        }

        // 更多功能在第二屏（流量、出口、诊断、订阅、按应用、断网保护），
        // 主界面只留订阅·选节点·开关三件事。
        findViewById<View>(R.id.btn_more).setOnClickListener {
            startActivity(Intent(this@MainActivity, MoreActivity::class.java))
        }

        // 右上角圆形“＋”：弹出订阅下拉菜单（再点一次、点遮罩、点 × 都收回）
        findViewById<View>(R.id.btn_add_sub).setOnClickListener {
            if (subMenuVisible) hideSubMenu() else showSubMenu()
        }
        // 点菜单外面（遮罩区）收回：ScrollView 盖满全屏，卡片以外的
        // 触摸都落到它身上；卡片里的行、按钮各自消费点击，不会误收。
        svSubMenu.setOnClickListener { hideSubMenu() }
        findViewById<View>(R.id.btn_sub_close).setOnClickListener { hideSubMenu() }
        findViewById<View>(R.id.btn_sub_add_row).setOnClickListener {
            showAddSubDialog()
        }

        // 按延迟排序开关
        btnSort.setOnClickListener {
            sortByDelay = !sortByDelay
            updateSortButton()
            refreshNodeList()
        }
        updateSortButton()

        // 超时节点默认隐藏（测速结果里不通的直接不显示）
        cbHideDead.isChecked = hideDead
        cbHideDead.setOnCheckedChangeListener { _, isChecked ->
            hideDead = isChecked
            refreshNodeList()
        }

        // Geo 分流数据库：只在分流规则模式才后台准备（首次启动从 assets 拷约 12MB）；
        // 全局/直连模式不拷，省内存；没好也不影响启动，规则模式自动用保底规则
        //（“更多”里的分流规则会提示）。
        Thread {
            geoReady = ensureGeoData()
        }.start()

        selectedNode = prefs.getString("selected_node", null)
        // 分流规则与广告开关：选法在“更多”里（默认懒人规则、广告开），这里只读。
        mode = RoutingRules.normalizeMode(prefs.getString("mode", null))
        adBlock = prefs.getBoolean(
            RoutingRules.PREF_AD_BLOCK, RoutingRules.DEFAULT_AD_BLOCK
        )

        // ---- 自动更新设置 ----
        val spAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item, SubUpdateScheduler.INTERVAL_LABELS
        )
        spAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spInterval.adapter = spAdapter
        val intervalHours = prefs.getInt("auto_interval_hours", 0)
        var intervalPos = 0
        for (i in SubUpdateScheduler.INTERVALS_HOURS.indices) {
            if (SubUpdateScheduler.INTERVALS_HOURS[i] == intervalHours) intervalPos = i
        }
        spInterval.setSelection(intervalPos)
        spInterval.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?,
                view: View?,
                pos: Int,
                id: Long
            ) {
                if (!spinnerReady) {
                    spinnerReady = true
                    return
                }
                prefs.edit().putInt(
                    "auto_interval_hours",
                    SubUpdateScheduler.INTERVALS_HOURS[pos]
                ).apply()
                SubUpdateScheduler.schedule(this@MainActivity)
                toast(
                    if (pos == 0) "已关闭自动更新"
                    else "自动更新已设为" + SubUpdateScheduler.INTERVAL_LABELS[pos]
                )
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
            }
        }
        cbOnStart.isChecked = prefs.getBoolean("auto_on_start", false)
        cbOnStart.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("auto_on_start", isChecked).apply()
        }

        // ---- 节点列表（第一行是“自动选择”）----
        adapter = NodeAdapter(this)
        lvNodes.adapter = adapter
        // 空状态：没订阅时显示“还没有订阅，点右上角 ＋ 添加订阅”
        lvNodes.emptyView = findViewById(R.id.tv_nodes_empty)
        lvNodes.onItemClickListener =
            AdapterView.OnItemClickListener { _, rowView, pos, _ ->
                // 2.7：点节点行先给一个轻微缩放回弹（纯视觉反馈）
                if (rowView != null) SkinApplier.springPress(rowView)
                val item = adapter.getItemAt(pos)
                // 2b 步骤③：自研核模式下点不适用节点只提示原因，不切换。
                if (!item.isAuto &&
                    CoreChoice.isJcCoreChoice(
                        prefs.getString(CoreChoice.PREF_CORE_CHOICE, null)
                    )
                ) {
                    val map = proxies.firstOrNull { it["name"]?.toString() == item.name }
                    if (map != null && !CoreChoice.isEligible(map)) {
                        toast("这个节点不支持自研核：" + CoreChoice.explainIneligible(map))
                        return@OnItemClickListener
                    }
                }
                selectedNode = item.name
                prefs.edit().putString("selected_node", selectedNode).apply()
                // 用户手动选节点：自动切备的计数与“被切走的原节点”都清掉
                failoverTracker.reset()
                failoverTracker.clearOriginal()
                stableFailoverTracker.reset()
                prefs.edit().remove("failover_original").apply()
                adapter.setSelected(pos)
                // 记一次最近用过的节点（动态快捷方式用）
                recordRecentNode(item.name)
                if (MiniVpnService.running) {
                    // v2.3.4：不断流切换优先——控制器 PUT 改 PROXY 组选择，
                    // 核心不重启、已建立的连接不断；切失败再回落到重启。
                    switchNodeSeamless(item.name)
                }
            }

        // 长按节点收藏 / 取消收藏（收藏的置顶显示；“自动选择”不能收藏）
        lvNodes.onItemLongClickListener =
            AdapterView.OnItemLongClickListener { _, _, pos, _ ->
                val item = adapter.getItemAt(pos)
                if (item.isAuto) return@OnItemLongClickListener true
                val fav = prefs.getStringSet("fav_nodes", null) ?: emptySet()
                val updated = FavoriteNodes.toggle(fav, item.name)
                prefs.edit().putStringSet("fav_nodes", updated).apply()
                toast(
                    if (updated.contains(item.name)) "已收藏：" + item.name
                    else "已取消收藏：" + item.name
                )
                refreshNodeList()
                true
            }

        findViewById<View>(R.id.btn_delay).setOnClickListener {
            runDelayTest()
        }

        // 大圆形开关：点一下开 / 关代理。按下去先轻微缩放回弹（视觉反馈），
        // 代理本身马上开/关，不等动画。在跑或在启动都算“开着”，点就是关——
        // 只认 running 会漏掉“启动中途点关”（running 还是 false）。
        llSwitch.setOnClickListener {
            playPressBounce()
            // v2.3.4：记一笔手动点开关的时间（SSID 自动开关 10 分钟内不翻回去）
            prefs.edit().putLong("last_manual_toggle_ms", System.currentTimeMillis()).apply()
            if (MiniVpnService.lifecycle.isAlive()) {
                stopProxy()
            } else {
                startProxy()
            }
        }

        // 启动时读本地已保存的订阅（不用联网）
        loadLocalSubscription()
        // 订阅到期 / 剩余流量提醒：启动时检查一次（各提醒一次）
        SubReminderNotifier.checkAll(this)
        // 按设置排自动更新闹钟；开了“启动时更新”且到点了就拉一次
        SubUpdateScheduler.schedule(this)
        // 有人用节点提醒：排 15 分钟轮询闹钟，启动时先拉一次（不等闹钟）
        FriendEventScheduler.schedule(this)
        // v2.3.5：定时自动测速 / 按时间段换节点 / 规则订阅更新都改走
        // AlarmManager（主界面关了、进程被杀也能触发），这里只排闹钟
        SpeedTestScheduler.schedule(this)
        SlotScheduler.schedule(this)
        RuleUpdateScheduler.schedule(this)
        pollFriendEventsOnce()
        maybeRequestFriendNotifPermission()
        maybeUpdateOnStart()
        // 应用内自动更新：启动时检查一次，有新版就问用户下不下
        checkAppUpdateOnce()

        poller = Runnable {
            refreshStateUi()
            handler.postDelayed(poller, 1000)
        }
        // onCreate 里那次 refreshStateUi 已按真实状态画好，之后的状态变化才播动画
        switchAnimArmed = true
        // v2.3.4：长按图标快捷方式、动态快捷方式、MCP 服务
        handleShortcutIntent(intent)
        updateDynamicShortcuts()
        startMcpIfEnabled()
    }

    override fun onDestroy() {
        stopMcp()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShortcutIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // 深色模式在第二屏改了，回来时重建应用新主题
        if (ThemeMode.currentMode(this) != appliedThemeMode) {
            recreate()
            return
        }
        // 皮肤/玻璃档位在第二屏改了，回来时重建应用新皮肤
        val curSkin = prefs.getString("skin", "blue") ?: "blue"
        val curGlass = prefs.getString(GlassKit.PREF_GLASS, "light") ?: "light"
        if (curSkin != appliedSkinId || curGlass != appliedGlass) {
            recreate()
            return
        }
        // 安卓 14 起运行时注册广播接收器必须声明导出标志：
        // 这是 App 内部的状态广播，别人收不到，用 NOT_EXPORTED。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                stateReceiver, IntentFilter(MiniVpnService.ACTION_STATE),
                Context.RECEIVER_NOT_EXPORTED
            )
        } else {
            registerReceiver(stateReceiver, IntentFilter(MiniVpnService.ACTION_STATE))
        }
        // 后台自动更新可能换了订阅，回来时重新读一遍本地文件
        loadLocalSubscription()
        // 分流规则与广告开关可能在“更多”里改了：只同步字段，不重起代理
        //（“更多”切规则时自己已经重起了；这里重起会多断一次）。
        mode = RoutingRules.normalizeMode(prefs.getString("mode", null))
        adBlock = prefs.getBoolean(
            RoutingRules.PREF_AD_BLOCK, RoutingRules.DEFAULT_AD_BLOCK
        )
        refreshStateUi()
        handler.post(poller)
        // 剪贴板识别订阅：打开 App 时检查，有订阅链接就问一次要不要导入
        checkClipboard()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(stateReceiver)
        } catch (ignored: Exception) {
        }
        handler.removeCallbacks(poller)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SCAN) {
            // 扫码回来的内容分三种：订阅链接 / 单节点分享码 / 不合法。
            // 单节点码（小火箭分享的 vless://、vmess:// 等）走扫码节点导入，
            // 不再像以前那样只认 https 订阅链接。
            val forAdd = scanForAdd
            scanForAdd = false
            if (resultCode == RESULT_OK && data != null) {
                val raw = data.getStringExtra(ScanActivity.EXTRA_URL)
                val outcome = ScanImport.classify(raw)
                when (outcome.kind) {
                    ScanImport.Kind.SUBSCRIPTION -> {
                        val url = outcome.url!!
                        if (!SubFetcher.isHttpsUrl(url)) {
                            toast("扫到的不是 https 订阅链接，已拒绝导入")
                        } else if (forAdd) {
                            addSubscriptionFromMenu(null, url)
                        } else {
                            importSubscription(url, false)
                        }
                    }
                    ScanImport.Kind.NODES -> importScannedNodes(outcome.proxies!!, outcome.skipped)
                    ScanImport.Kind.INVALID -> toast(outcome.reason ?: "这不是节点码/订阅链接")
                }
            }
            return
        }
        if (requestCode == REQ_BROWSER_IMPORT) {
            // 浏览器导入回来：正文 + 验证 Cookie（都在内存里，不落盘）。
            if (resultCode == RESULT_OK && data != null) {
                val url = data.getStringExtra(BrowserSubImportActivity.EXTRA_URL) ?: ""
                val body = data.getStringExtra(BrowserSubImportActivity.EXTRA_BODY) ?: ""
                val cookie = data.getStringExtra(BrowserSubImportActivity.EXTRA_COOKIE)
                val name = data.getStringExtra(BrowserSubImportActivity.EXTRA_NAME)
                if (url.isEmpty() || body.isEmpty()) {
                    toast("浏览器导入没有拿到订阅内容")
                } else {
                    addSubscriptionFromBrowser(name, url, body, cookie)
                }
            }
            return
        }
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                startVpnService()
            } else {
                toast("需要 VPN 权限才能启动代理")
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_FRIEND_NOTIF) {
            if (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            ) {
                toast("通知权限已开，有人用节点时会提醒你")
            }
        }
    }

    /** 有人用节点提醒：启动时先拉一次（后台线程，不等 15 分钟闹钟）。 */
    private fun pollFriendEventsOnce() {
        Thread {
            try {
                val fresh = FriendEventPoller.pollOnce(this@MainActivity)
                for (e in fresh) FriendEventNotifier.notify(this@MainActivity, e)
            } catch (ignored: Exception) {
            }
        }.start()
    }

    /**
     * 有人用节点提醒：第一次启动时问一次通知权限（只问一次，拒绝了不再烦；
     * 第二屏里有“去开通知权限”入口，随时能补开）。
     */
    private fun maybeRequestFriendNotifPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!FriendEventPoller.isEnabled(prefs)) return
        if (prefs.getBoolean("friend_notif_asked", false)) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        prefs.edit().putBoolean("friend_notif_asked", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_FRIEND_NOTIF)
    }

    /** 剪贴板识别订阅：打开 App 时检查，有订阅链接就问一次要不要导入。 */
    private fun checkClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).text?.toString() ?: return
        val url = ClipboardHelper.extractSubscription(text) ?: return
        if (!SubFetcher.isHttpsUrl(url)) return
        if (url == prefs.getString("clip_prompted_url", null)) return
        prefs.edit().putString("clip_prompted_url", url).apply()
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("剪贴板里有个订阅链接")
            .setMessage("要导入这个订阅吗？\n$url")
            .setPositiveButton("导入") { _, _ -> importSubscription(url, false) }
            .setNegativeButton("不用", null)
            )
    }

    // ---- 订阅 ----

    private fun importSubscription(url: String, isFirstImport: Boolean) {
        toast("正在下载订阅…")
        Thread {
            // 浏览器导入过的订阅：自动刷新时带上存的验证 Cookie。
            val hadCookie = CfCookieStore(this)
                .has(BrowserSubImport.hostOf(url) ?: "")
            try {
                val dl = downloadWithCookie(url)
                val yaml = dl.body
                val result = SubParser.parse(yaml)
                if (result.proxies.isEmpty()) {
                    throw Exception(
                        "订阅里没有可用节点" +
                            if (result.skipped.isEmpty()) ""
                            else "（跳过 " + result.skipped.size + " 个）"
                    )
                }
                if (result.skipped.isNotEmpty()) appendParseLog(result.skipped)
                runOnUiThread {
                    // 主界面导入会覆盖当前订阅；第一条导入时先建一条订阅记录
                    if (SubStore.list(prefs).isEmpty()) {
                        val idx = SubStore.add(prefs, filesDir, null, url, yaml)
                        SubStore.setCurrent(prefs, filesDir, idx)
                        SubStore.setUserinfo(prefs, idx, dl.userinfo)
                    } else {
                        SubStore.saveCurrentYaml(prefs, filesDir, yaml)
                        SubStore.setCurrentUrl(prefs, url)
                        SubStore.setUserinfo(
                            prefs, SubStore.currentIndex(prefs), dl.userinfo
                        )
                    }
                    prefs.edit().putLong(
                        "last_update_time",
                        System.currentTimeMillis()
                    ).apply()
                    applyProxies(result.proxies)
                    var msg = "导入成功，共 " + result.proxies.size + " 个节点"
                    if (result.skipped.isNotEmpty()) {
                        msg += "（跳过 " + result.skipped.size + " 个）"
                    }
                    toast(msg)
                }
            } catch (e: Exception) {
                // 403 + 曾用浏览器 Cookie = 验证过期：弹重新验证的入口。
                if (handleExpiredCookie(
                        SubStore.nameForUrl(url, 1), url, e, hadCookie
                    )
                ) return@Thread
                runOnUiThread {
                    toast("导入失败：" + e.message)
                }
            }
        }.start()
    }

    /**
     * 扫码导单节点：合并进本地“扫码节点”订阅（同名节点覆盖，不重复），
     * 切到这条订阅、选中刚扫的第一个节点；订阅链接不走这里。
     * 节点进列表后与正常订阅节点一样：能选中、能测速、能开代理。
     */
    private fun importScannedNodes(
        scanned: List<Map<String, Any?>>, skipped: List<String>
    ) {
        // 最后一道校验（URI 解析器已校验过，这里只防万一）
        val ok = ArrayList<Map<String, Any?>>()
        val bad = ArrayList<String>()
        for (p in scanned) {
            val m = LinkedHashMap<String, Any?>(p)
            val problem = SubParser.validate(m)
            if (problem != null) {
                bad.add((m["name"]?.toString() ?: "未命名节点") + "：" + problem)
            } else {
                ok.add(m)
            }
        }
        if (ok.isEmpty()) {
            toast(
                "节点码解析失败" +
                    if (bad.isEmpty()) "" else "：" + bad.joinToString("；")
            )
            return
        }
        val subs = SubStore.list(prefs)
        val idx = subs.indexOfFirst { it.name == ScanImport.SCANNED_SUB_NAME }
        val merged = ArrayList<Map<String, Any?>>()
        if (idx >= 0) merged.addAll(SubStore.proxiesAt(filesDir, idx))
        for (p in ok) {
            val name = p["name"].toString()
            val at = merged.indexOfFirst { it["name"]?.toString() == name }
            if (at >= 0) merged[at] = p else merged.add(p)
        }
        val yaml = ScanImport.proxiesYaml(merged)
        val target: Int
        if (idx >= 0) {
            SubStore.saveAt(prefs, filesDir, idx, yaml)
            target = idx
        } else {
            target = SubStore.add(prefs, filesDir, ScanImport.SCANNED_SUB_NAME, null, yaml)
        }
        SubStore.setCurrent(prefs, filesDir, target)
        prefs.edit().putLong("last_update_time", System.currentTimeMillis()).apply()
        applyProxies(merged)
        // 选中刚扫的第一个节点（applyProxies 会把选不中的重置回自动选择，
        // 所以在它之后再写 selectedNode）
        val firstName = ok[0]["name"].toString()
        selectedNode = firstName
        prefs.edit().putString("selected_node", firstName).apply()
        refreshNodeList()
        var msg = "已导入节点“" + firstName + "”" +
            (if (ok.size > 1) "等 " + ok.size + " 个" else "") +
            "（已切到扫码节点）"
        val skipTotal = skipped.size + bad.size
        if (skipTotal > 0) msg += "，跳过 " + skipTotal + " 个"
        toast(msg)
    }

    private fun loadLocalSubscription() {
        try {
            // 聚合开时读全部订阅去重后的节点，否则只读当前订阅
            val ps = SubStore.loadProxies(prefs, filesDir)
            if (ps.isNotEmpty()) applyProxies(ps)
        } catch (ignored: Exception) {
            // 本地订阅坏了，等用户重新导入
        }
    }

    private fun applyProxies(ps: List<Map<String, Any?>>) {
        proxies = ArrayList(ps)
        val names = SubParser.names(ps)
        val sel = selectedNode
        if (sel == null || (sel != ConfigGen.AUTO_GROUP_NAME && !names.contains(sel))) {
            // 默认选“自动选择”，让核心按延迟挑最快的
            selectedNode = ConfigGen.AUTO_GROUP_NAME
            prefs.edit().putString("selected_node", selectedNode).apply()
        }
        // 名字 → 协议类型（节点卡片上的协议徽章用）
        val typeByName = HashMap<String, String>()
        for (p in ps) {
            val n = p["name"]?.toString() ?: continue
            typeByName[n] = ProtocolFilter.typeOf(p)
        }
        allNodeItems = ArrayList()
        allNodeItems.add(NodeAdapter.NodeItem(ConfigGen.AUTO_GROUP_NAME, true))
        for (n in names) {
            val item = NodeAdapter.NodeItem(n, false)
            item.proto = typeByName[n] ?: ""
            item.subtitle = SubDisplay.nodeSubtitle(n)
            item.stabilityText = NodeStability.text(
                NodeStability.availability(filesDir, n, System.currentTimeMillis())
            )
            allNodeItems.add(item)
        }
        refreshNodeList()
    }

    /**
     * 按当前筛选/排序重建显示列表：自动选择永远排第一，不参与筛选排序；
     * 隐藏不通默认开；按延迟排时没测过的排最后。测速与自动选择照常全量跑。
     */
    private fun refreshNodeList() {
        val visible = ArrayList<NodeAdapter.NodeItem>()
        val nodes = ArrayList<NodeAdapter.NodeItem>()
        for (item in allNodeItems) {
            if (item.isAuto) {
                visible.add(item)
                continue
            }
            val d = item.delayMs
            if (hideDead && d != null && d < 0) continue
            nodes.add(item)
        }
        // 收藏置顶 + 按延迟排序（FavoriteNodes.sort；sortByDelay 关时
        // 同组内保持原顺序；“自动选择”已在 visible 里，不参与）
        val fav = prefs.getStringSet("fav_nodes", null) ?: emptySet()
        val entries = nodes.map {
            FavoriteNodes.Entry(it.name, false, fav.contains(it.name), it.delayMs)
        }
        val ordered = FavoriteNodes.sort(entries, sortByDelay)
        val byName = nodes.associateBy { it.name }
        nodes.clear()
        nodes.addAll(ordered.mapNotNull { byName[it.name] })
        visible.addAll(nodes)
        nodeItems = visible
        var selPos = -1
        for (i in nodeItems.indices) {
            if (nodeItems[i].name == selectedNode) selPos = i
        }
        adapter.setFavorites(fav)
        adapter.setItems(nodeItems, selPos)
        // 2b 步骤③：自研核模式下置灰不适用节点（不适用 = 不符合自研核准入，见 CoreChoice）。
        adapter.setGreyedNames(ineligibleNodeNames())
    }

    /**
     * 自研核模式下不适用节点的节点名（置灰用；默认核心模式下为空）。
     * 判定走 `CoreChoice`（与 Go 侧 `IsVlessReality` 同义）。
     */
    private fun ineligibleNodeNames(): Set<String> {
        if (!CoreChoice.isJcCoreChoice(prefs.getString(CoreChoice.PREF_CORE_CHOICE, null))) {
            return emptySet()
        }
        val out = HashSet<String>()
        for (p in proxies) {
            val n = p["name"]?.toString() ?: continue
            if (!CoreChoice.isEligible(p)) out.add(n)
        }
        return out
    }

    private fun updateSortButton() {
        if (!::btnSort.isInitialized) return
        btnSort.text = if (sortByDelay) "延迟排序 ✓" else "延迟排序"
        btnSort.setBackgroundResource(
            if (sortByDelay) R.drawable.btn_primary else R.drawable.btn_secondary
        )
        btnSort.setTextColor(
            if (sortByDelay) resources.getColor(R.color.white)
            else resources.getColor(R.color.ink)
        )
    }

    // ---- 自动更新：启动时到点就拉一次 ----

    private fun maybeUpdateOnStart() {
        if (!prefs.getBoolean("auto_on_start", false)) return
        val hours = prefs.getInt("auto_interval_hours", 0)
        if (hours <= 0) return
        val url = prefs.getString("sub_url", "")
        if (url.isNullOrEmpty()) return
        val last = prefs.getLong("last_update_time", 0)
        if (System.currentTimeMillis() - last < hours * 3600000L) return
        startService(Intent(this, SubUpdateService::class.java))
    }

    // ---- 应用内自动更新：启动时检查一次 ----
    //
    // Wi-Fi 且非计费网络：后台自动把 APK 下好（不弹下载确认），
    // 下好验过签才在顶部弹横幅“已下好，点一下安装”；
    // 流量/计费网络：弹窗问要不要下载，用户点了才下。
    // 安装那一下永远走系统安装器，由用户点确认，绝不静默安装。

    /** 启动时检查一次新版，按 AppUpdate.updateAction 决定怎么做。 */
    private fun checkAppUpdateOnce() {
        AppUpdateRunner.check(this) { r ->
            // 回调在后台线程：先算好动作（验缓存签名可能要读盘），
            // 再回主线程只做界面。
            val tag = r.tag
            val hasNew = r.status == "new" && tag != null
            val dismissed = hasNew &&
                tag == prefs.getString("app_update_dismissed_tag", null)
            val cachedReady = hasNew && !dismissed &&
                prefs.getString("app_update_downloaded_tag", null) == tag &&
                AppUpdateRunner.isCachedApkReady(this)
            val action = AppUpdate.updateAction(
                hasNew, dismissed, cachedReady,
                AppUpdateRunner.isWifiUnmetered(this), null
            )
            runOnUiThread {
                when (action) {
                    "ready" -> showUpdateBannerReady(tag!!)
                    "auto" -> autoDownloadAppUpdate(tag!!)
                    "ask" -> showUpdateAskDialog(tag!!)
                    else -> Unit
                }
            }
        }
    }

    /** 流量/计费网络：弹窗问要不要下载（v2.2 的老行为）。 */
    private fun showUpdateAskDialog(tag: String) {
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("发现新版本 $tag")
            .setMessage(
                "当前版本 v${AppUpdate.CURRENT_VERSION}，有新版 $tag，" +
                    "是否下载并安装？（约 20MB，建议用 Wi-Fi）"
            )
            .setPositiveButton("下载更新") { _, _ ->
                downloadAppUpdate(tag)
            }
            .setNegativeButton("以后再说") { _, _ ->
                prefs.edit()
                    .putString("app_update_dismissed_tag", tag).apply()
            }
            )
    }

    /** Wi-Fi 自动下载：先弹“正在下载”横幅并实时刷进度，下好验过签
     *  改弹“已下好”横幅，失败弹原因横幅。 */
    private fun autoDownloadAppUpdate(tag: String) {
        showUpdateBannerDownloading(tag)
        AppUpdateRunner.downloadOnly(this, tag, onProgress = { d, t ->
            runOnUiThread { updateDownloadProgress(tag, d, t) }
        }) { ok, msg ->
            runOnUiThread {
                if (ok) {
                    prefs.edit()
                        .putString("app_update_downloaded_tag", tag).apply()
                    showUpdateBannerReady(tag)
                } else {
                    showUpdateBannerFailed(tag, msg)
                }
            }
        }
    }

    /** 横幅：正在下载新版，实时显示进度（百分比 + 已下/一共多少 MB）。 */
    private fun showUpdateBannerDownloading(tag: String) {
        pendingUpdateTag = tag
        llUpdateBanner.setBackgroundResource(R.color.sky_blue_light)
        tvUpdateBanner.text = "正在下载新版 $tag… 0%"
        btnUpdateInstall.visibility = View.GONE
        btnUpdateRetry.visibility = View.GONE
        llUpdateBanner.visibility = View.VISIBLE
    }

    /** 下载进度回调：只刷当前这版的横幅（用户点了“以后再说”就别刷了）。 */
    private fun updateDownloadProgress(tag: String, downloaded: Long, total: Long) {
        if (pendingUpdateTag != tag) return
        if (llUpdateBanner.visibility != View.VISIBLE) return
        tvUpdateBanner.text =
            "正在下载新版 $tag… " + AppUpdate.formatProgress(downloaded, total)
    }

    /** 横幅：新版已下好，点一下安装。 */
    private fun showUpdateBannerReady(tag: String) {
        pendingUpdateTag = tag
        llUpdateBanner.setBackgroundResource(R.color.sky_blue_light)
        tvUpdateBanner.text = AppUpdate.installReadyText(tag)
        btnUpdateInstall.visibility = View.VISIBLE
        btnUpdateRetry.visibility = View.GONE
        llUpdateBanner.visibility = View.VISIBLE
    }

    /** 横幅：下载/验签失败，明说原因，并给 GitHub release 页手动下载链接。 */
    private fun showUpdateBannerFailed(tag: String, reason: String) {
        pendingUpdateTag = tag
        llUpdateBanner.setBackgroundResource(R.color.warn_bg)
        tvUpdateBanner.text = AppUpdate.installFailedText(tag, reason)
        btnUpdateInstall.visibility = View.GONE
        btnUpdateRetry.visibility = View.VISIBLE
        llUpdateBanner.visibility = View.VISIBLE
    }

    private fun hideUpdateBanner() {
        pendingUpdateTag = null
        llUpdateBanner.visibility = View.GONE
    }

    // ---- 订阅下拉菜单（右上角“＋”） ----
    //
    // 菜单从上面弹下来（白色大卡片），主页变暗；点菜单外面、点 ×、
    // 按返回键都收回去。一条订阅一行：蓝点（正在用实心蓝，没用灰）、
    // 订阅名、一行小字（节点数 · 剩余流量/到期日 · 上次更新时间）；
    // 右边正在用的显示“✓ 使用中”，没用的显示蓝色“更新”。
    // 点一行切换到那条订阅（正在跑的代理会重开）；点当前那行是
    // 更新它；长按一行删除（先弹确认框，框里只显示打码后的链接）。
    // 链接的账号密码从不明文显示。

    /** 点“＋”弹出菜单（2.7 液态玻璃：0.96→1.0 果冻回弹弹出，350ms）。 */
    private fun showSubMenu() {
        buildSubRows()
        subMenuVisible = true
        vDim.visibility = View.VISIBLE
        svSubMenu.visibility = View.VISIBLE
        vDim.alpha = 0f
        vDim.animate().alpha(1f).setDuration(150).start()
        llSubMenuCard.animate().cancel()
        llSubMenuCard.alpha = 0f
        llSubMenuCard.translationY = -24f
        llSubMenuCard.scaleX = 0.96f
        llSubMenuCard.scaleY = 0.96f
        llSubMenuCard.animate().alpha(1f).translationY(0f)
            .scaleX(1f).scaleY(1f)
            .setDuration(GlassKit.MENU_MS.toLong())
            .setInterpolator(
                android.view.animation.OvershootInterpolator(
                    GlassKit.OVERSHOOT_TENSION
                )
            )
            .start()
    }

    /** 收回菜单（遮罩与卡片一起淡出 150ms 再藏起来）。 */
    private fun hideSubMenu() {
        if (!subMenuVisible) return
        subMenuVisible = false
        vDim.animate().cancel()
        vDim.animate().alpha(0f).setDuration(150)
            .withEndAction { vDim.visibility = View.GONE }
            .start()
        llSubMenuCard.animate().cancel()
        llSubMenuCard.animate().alpha(0f).scaleX(0.98f).scaleY(0.98f)
            .setDuration(150)
            .withEndAction {
                svSubMenu.visibility = View.GONE
                llSubMenuCard.scaleX = 1f
                llSubMenuCard.scaleY = 1f
                llSubMenuCard.translationY = 0f
            }
            .start()
    }

    override fun onBackPressed() {
        if (subMenuVisible) {
            hideSubMenu()
            return
        }
        super.onBackPressed()
    }

    /** 按当前订阅列表重建菜单里的行。 */
    private fun buildSubRows() {
        val subs = SubStore.list(prefs)
        val cur = SubStore.currentIndex(prefs)
        tvSubCount.text = subs.size.toString() + " 个订阅"
        llSubRows.removeAllViews()
        val density = resources.displayMetrics.density
        val now = System.currentTimeMillis()
        val padH = (16 * density).toInt()
        val padV = (12 * density).toInt()
        for (i in subs.indices) {
            val sub = subs[i]
            val isCurrent = i == cur
            val row = android.widget.LinearLayout(this)
            row.orientation = android.widget.LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            row.setPadding(padH, padV, padH, padV)
            row.setBackgroundResource(R.drawable.sub_row_touch)
            // 行与行之间的细分隔线（第一行上面不画）
            if (i > 0) {
                val div = View(this)
                div.setBackgroundColor(resources.getColor(R.color.divider_light))
                val divLp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 1
                )
                divLp.leftMargin = padH
                divLp.rightMargin = padH
                div.layoutParams = divLp
                llSubRows.addView(div)
            }
            // 蓝点：正在用实心蓝，没用灰
            val dot = View(this)
            val dotSize = (8 * density).toInt()
            val dotLp = android.widget.LinearLayout.LayoutParams(dotSize, dotSize)
            dotLp.marginEnd = (8 * density).toInt()
            dot.layoutParams = dotLp
            val dotBg = android.graphics.drawable.GradientDrawable()
            dotBg.shape = android.graphics.drawable.GradientDrawable.OVAL
            dotBg.setColor(
                resources.getColor(
                    if (isCurrent) R.color.brand_blue else R.color.divider_light
                )
            )
            // 没用的点用浅灰蓝（效果图里的 #C6D2E4 附近）
            if (!isCurrent) dotBg.setColor(0xFFC6D2E4.toInt())
            dot.background = dotBg
            row.addView(dot)
            // 名字 + 小字
            val texts = android.widget.LinearLayout(this)
            texts.orientation = android.widget.LinearLayout.VERTICAL
            val textsLp = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
            texts.layoutParams = textsLp
            val tvName = TextView(this)
            tvName.text = SubDisplay.displayName(sub.name, sub.url)
            tvName.textSize = 15f
            tvName.setTypeface(null, android.graphics.Typeface.BOLD)
            tvName.setTextColor(resources.getColor(R.color.ink))
            texts.addView(tvName)
            val info = SubDisplay.parseUserInfo(SubStore.userinfo(prefs, i))
            val tvSub = TextView(this)
            tvSub.text = SubDisplay.buildSubLine(
                SubStore.countProxies(filesDir, i), info,
                SubStore.lastModified(filesDir, i), now
            )
            tvSub.textSize = 12f
            tvSub.setTextColor(resources.getColor(R.color.text_muted))
            tvSub.setSingleLine(true)
            tvSub.ellipsize = android.text.TextUtils.TruncateAt.END
            texts.addView(tvSub)
            row.addView(texts)
            // 右边：正在用显示“✓ 使用中”，没用显示蓝色“更新”
            val tvRight = TextView(this)
            if (isCurrent) {
                tvRight.text = "✓ 使用中"
            } else {
                tvRight.text = "更新"
            }
            tvRight.textSize = 13f
            tvRight.setTypeface(null, android.graphics.Typeface.BOLD)
            tvRight.setTextColor(resources.getColor(R.color.brand_blue_text))
            tvRight.setPadding((8 * density).toInt(), (4 * density).toInt(),
                (8 * density).toInt(), (4 * density).toInt())
            row.addView(tvRight)
            // 点一行：没用的切过去，正在用的更新它
            row.setOnClickListener {
                if (isCurrent) {
                    updateSubAt(i)
                } else {
                    switchSub(i)
                }
            }
            // “更新”两个字单独点也一样是更新这条
            tvRight.setOnClickListener {
                if (!isCurrent) updateSubAt(i)
            }
            // 长按删除（先弹确认框，框里只显示打码后的链接）
            row.setOnLongClickListener {
                showDeleteSubDialog(i)
                true
            }
            llSubRows.addView(row)
        }
        if (subs.isEmpty()) {
            val tvEmpty = TextView(this)
            tvEmpty.text = "还没有订阅，点下面添加一条"
            tvEmpty.textSize = 14f
            tvEmpty.setTextColor(resources.getColor(R.color.text_secondary))
            tvEmpty.gravity = android.view.Gravity.CENTER
            tvEmpty.setPadding(padH, (20 * density).toInt(), padH, (20 * density).toInt())
            llSubRows.addView(tvEmpty)
        }
    }

    /** 切到第 index 条订阅：节点列表跟着换；代理在跑就重开。 */
    private fun switchSub(index: Int) {
        SubStore.setCurrent(prefs, filesDir, index)
        loadLocalSubscription()
        buildSubRows()
        val subs = SubStore.list(prefs)
        toast("已切换到：" + SubDisplay.displayName(subs[index].name, subs[index].url))
        if (MiniVpnService.running) {
            restartProxy()
        }
    }

    /** 单独更新第 index 条订阅（重新下载，节点数与流量头跟着变）。 */
    private fun updateSubAt(index: Int) {
        val subs = SubStore.list(prefs)
        if (index < 0 || index >= subs.size) return
        val sub = subs[index]
        val name = SubDisplay.displayName(sub.name, sub.url)
        toast("正在更新" + name + "…")
        Thread {
            // 浏览器导入过的订阅：自动刷新时带上存的验证 Cookie。
            val hadCookie = CfCookieStore(this@MainActivity)
                .has(BrowserSubImport.hostOf(sub.url) ?: "")
            try {
                val dl = downloadWithCookie(sub.url)
                val result = SubParser.parse(dl.body)
                if (result.proxies.isEmpty()) throw Exception("订阅里没有可用节点")
                SubStore.saveAt(prefs, filesDir, index, dl.body)
                SubStore.setUserinfo(prefs, index, dl.userinfo)
                SubFailureNotifier.clearToday(this, sub.name, sub.url)
                SubReminderNotifier.checkAll(this)
                runOnUiThread {
                    buildSubRows()
                    toast(name + "已更新，共 " + result.proxies.size + " 个节点")
                    if (index == SubStore.currentIndex(prefs)) {
                        loadLocalSubscription()
                        if (MiniVpnService.running) restartProxy()
                    }
                }
            } catch (e: Exception) {
                // 403 + 曾用浏览器 Cookie = 验证过期：清掉旧 Cookie，
                // 弹重新验证的入口，不再报通用的“更新失败”。
                if (handleExpiredCookie(name, sub.url, e, hadCookie)) return@Thread
                SubFailureNotifier.reportFailure(this, sub.name, sub.url, e.message)
                runOnUiThread {
                    toast("更新失败：" + (e.message ?: "未知错误"))
                }
            }
        }.start()
    }

    /** 长按删除的确认框：链接只显示打码后的（域名 + 路径）。 */
    private fun showDeleteSubDialog(index: Int) {
        val subs = SubStore.list(prefs)
        if (index < 0 || index >= subs.size) return
        val sub = subs[index]
        val name = SubDisplay.displayName(sub.name, sub.url)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("删除订阅")
            .setMessage("删除「" + name + "」？\n" + SubDisplay.maskUrl(sub.url))
            .setPositiveButton("删除") { _, _ ->
                SubStore.remove(prefs, filesDir, index)
                // 删完要是没有别的订阅还用这个站，存的验证 Cookie
                // 也清掉（不留着占加密存储）。
                val host = BrowserSubImport.hostOf(sub.url)
                if (host != null &&
                    SubStore.list(prefs).none {
                        BrowserSubImport.hostOf(it.url) == host
                    }
                ) {
                    CfCookieStore(this@MainActivity).remove(host)
                }
                loadLocalSubscription()
                buildSubRows()
                toast("已删除：" + name)
                if (MiniVpnService.running) {
                    stopService(Intent(this, MiniVpnService::class.java))
                    toast("订阅已变，代理已停止，重新开启")
                }
            }
            .setNegativeButton("取消", null)
            )
    }

    /** “＋ 添加订阅”：粘贴链接 / 扫码导入 / 浏览器导入 / 添加 Tailscale 节点（四选一）。 */
    private fun showAddSubDialog() {
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("添加订阅")
            .setItems(arrayOf("粘贴链接", "扫码导入", "浏览器导入", "添加 Tailscale 节点")) { _, which ->
                if (which == 0) {
                    showAddSubPasteDialog()
                } else if (which == 1) {
                    scanForAdd = true
                    startActivityForResult(
                        Intent(this, ScanActivity::class.java), REQ_SCAN
                    )
                } else if (which == 2) {
                    showBrowserImportDialog(null)
                } else {
                    showAddTailscaleDialog()
                }
            }
            .setNegativeButton("取消", null)
            )
    }

    /**
     * 浏览器导入订阅：先填链接（可预填一条已有的），再进内嵌 WebView
     * 由用户自己过验证。有些订阅站前面挡着 Cloudflare JS 验证，
     * 纯 HTTP 拉取换什么 UA 都拿 403，只有真浏览器能过。
     */
    private fun showBrowserImportDialog(prefillUrl: String?) {
        val layout = android.widget.LinearLayout(this)
        layout.orientation = android.widget.LinearLayout.VERTICAL
        layout.setPadding(40, 20, 40, 0)
        val etName = EditText(this)
        etName.hint = "名字（可空，默认用域名）"
        val etUrl = EditText(this)
        etUrl.hint = "粘贴 https:// 订阅链接"
        if (!prefillUrl.isNullOrEmpty()) etUrl.setText(prefillUrl)
        layout.addView(etName)
        layout.addView(etUrl)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("浏览器导入")
            .setView(layout)
            .setPositiveButton("打开浏览器") { _, _ ->
                val url = etUrl.text.toString().trim()
                val name = etName.text.toString().trim()
                if (url.isEmpty()) {
                    toast("先粘贴订阅链接")
                    return@setPositiveButton
                }
                if (!SubFetcher.isHttpsUrl(url)) {
                    toast("只支持 https:// 开头的订阅链接")
                    return@setPositiveButton
                }
                val i = Intent(this, BrowserSubImportActivity::class.java)
                i.putExtra(BrowserSubImportActivity.EXTRA_URL, url)
                if (name.isNotEmpty()) {
                    i.putExtra(BrowserSubImportActivity.EXTRA_NAME, name)
                }
                startActivityForResult(i, REQ_BROWSER_IMPORT)
            }
            .setNegativeButton("取消", null)
            )
    }

    /**
     * 浏览器导入回来的订阅入库：正文已由 WebView 拿到，不再走
     * SubFetcher 重下一遍（重下没 Cookie 还会 403）；正文归一化成
     * YAML 再存，验证 Cookie 加密存进 CfCookieStore，之后自动刷新
     * 带上它就能直接拉到订阅。
     */
    private fun addSubscriptionFromBrowser(
        name: String?, url: String, body: String, cookieHeader: String?
    ) {
        toast("正在导入订阅…")
        Thread {
            try {
                val yaml = BrowserSubImport.normalizeToYaml(body)
                val result = SubParser.parse(yaml)
                if (result.proxies.isEmpty()) throw Exception("订阅里没有可用节点")
                val idx = SubStore.add(prefs, filesDir, name, url, yaml)
                SubStore.setUserinfo(prefs, idx, null)
                val host = BrowserSubImport.hostOf(url)
                if (host != null && !cookieHeader.isNullOrBlank()) {
                    CfCookieStore(this@MainActivity).put(host, cookieHeader)
                }
                runOnUiThread {
                    buildSubRows()
                    var msg = "已添加，共 " + result.proxies.size + " 个节点"
                    if (!cookieHeader.isNullOrBlank()) {
                        msg += "（浏览器验证已保存，自动更新会带上）"
                    }
                    msg += "（点那行切过去）"
                    toast(msg)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("添加失败：" + (e.message ?: "未知错误"))
                }
            }
        }.start()
    }

    /**
     * 带浏览器验证 Cookie 下载订阅：这个站以前浏览器导入过，就把存
     * 的 Cookie 带上；没存过就是老行为（不带）。
     */
    private fun downloadWithCookie(url: String): SubFetcher.DownloadResult {
        val host = BrowserSubImport.hostOf(url)
        val cookie = if (host == null) null
            else CfCookieStore(this).get(host)
        return SubFetcher.downloadDetailed(url, cookie)
    }

    /**
     * 下载失败里 403 + 曾用浏览器 Cookie = 验证过期：清掉旧 Cookie，
     * 弹“验证已过期，请用浏览器导入重新验证”的框（一键回到浏览器
     * 导入）。返回 true 表示已处理，调用方不用再报通用失败。
     * （后台线程里调，弹框自己切回主线程。）
     */
    private fun handleExpiredCookie(
        displayName: String, url: String, e: Exception, hadCookie: Boolean
    ): Boolean {
        if (!hadCookie || !BrowserSubImport.isExpiredAuthError(e.message)) return false
        BrowserSubImport.hostOf(url)?.let { CfCookieStore(this).remove(it) }
        runOnUiThread {
            SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
                .setTitle("验证已过期")
                .setMessage(
                    "「" + displayName + "」的浏览器验证已过期，" +
                        "订阅被挡住了（403）。重新验证一次就能恢复自动更新。"
                )
                .setPositiveButton("去浏览器导入") { _, _ ->
                    showBrowserImportDialog(url)
                }
                .setNegativeButton("以后再说", null)
                )
        }
        return true
    }

    /**
     * 手动添加 Tailscale 节点：订阅 YAML 里 type: tailscale 的节点
     * 也可以直接导入，这里是给手头只有一把 auth-key 的用户准备的。
     * auth-key 必填（tskey-auth-…，在 Tailscale 后台生成；自建
     * Headscale 就填它的预授权 key，并把 control-url 改成自己的
     * 地址）。其他都可选，不填走核心默认。走扫码节点同一条导入路
     * （importScannedNodes）：同名覆盖、切过去、选中新节点。
     */
    private fun showAddTailscaleDialog() {
        val layout = android.widget.LinearLayout(this)
        layout.orientation = android.widget.LinearLayout.VERTICAL
        layout.setPadding(40, 20, 40, 0)
        val etName = EditText(this)
        etName.hint = "节点名（可空，默认 Tailscale）"
        val etAuthKey = EditText(this)
        etAuthKey.hint = "auth-key（必填，tskey-auth-…）"
        val etHostname = EditText(this)
        etHostname.hint = "设备名（可空，默认自动）"
        val etControlUrl = EditText(this)
        etControlUrl.hint = "control-url（可空，默认官方）"
        val etExitNode = EditText(this)
        etExitNode.hint = "出口节点 IP（可空，不用出口就空着）"
        val cbEphemeral = CheckBox(this)
        cbEphemeral.text = "临时节点（重启后重新注册）"
        layout.addView(etName)
        layout.addView(etAuthKey)
        layout.addView(etHostname)
        layout.addView(etControlUrl)
        layout.addView(etExitNode)
        layout.addView(cbEphemeral)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("添加 Tailscale 节点")
            .setView(layout)
            .setPositiveButton("添加") { _, _ ->
                val authKey = etAuthKey.text.toString().trim()
                if (authKey.isEmpty()) {
                    toast("先填 auth-key（在 Tailscale 后台生成）")
                    return@setPositiveButton
                }
                val name = etName.text.toString().trim().ifEmpty { "Tailscale" }
                val proxy = LinkedHashMap<String, Any?>()
                proxy["name"] = name
                proxy["type"] = "tailscale"
                proxy["auth-key"] = authKey
                val hostname = etHostname.text.toString().trim()
                if (hostname.isNotEmpty()) proxy["hostname"] = hostname
                val controlUrl = etControlUrl.text.toString().trim()
                if (controlUrl.isNotEmpty()) proxy["control-url"] = controlUrl
                val exitNode = etExitNode.text.toString().trim()
                if (exitNode.isNotEmpty()) proxy["exit-node"] = exitNode
                if (cbEphemeral.isChecked) proxy["ephemeral"] = true
                // 走代理流量一般要 UDP（DNS、QUIC 都走它），默认开着
                proxy["udp"] = true
                importScannedNodes(listOf(proxy), emptyList())
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 粘贴链接添加：名字可空（默认用域名认），链接必须是 https。 */
    private fun showAddSubPasteDialog() {
        val layout = android.widget.LinearLayout(this)
        layout.orientation = android.widget.LinearLayout.VERTICAL
        layout.setPadding(40, 20, 40, 0)
        val etName = EditText(this)
        etName.hint = "名字（可空，默认用域名）"
        val etUrl = EditText(this)
        etUrl.hint = "粘贴 https:// 订阅链接"
        layout.addView(etName)
        layout.addView(etUrl)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("添加订阅")
            .setView(layout)
            .setPositiveButton("添加") { _, _ ->
                val url = etUrl.text.toString().trim()
                val name = etName.text.toString().trim()
                if (url.isEmpty()) {
                    toast("先粘贴订阅链接")
                    return@setPositiveButton
                }
                if (!SubFetcher.isHttpsUrl(url)) {
                    toast("只支持 https:// 开头的订阅链接")
                    return@setPositiveButton
                }
                addSubscriptionFromMenu(if (name.isEmpty()) null else name, url)
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 下拉菜单里添加一条新订阅（粘贴与扫码共用这条路）。 */
    private fun addSubscriptionFromMenu(name: String?, url: String) {
        toast("正在下载订阅…")
        Thread {
            try {
                // 这个站以前浏览器导入过就带上存的验证 Cookie。
                val dl = downloadWithCookie(url)
                val result = SubParser.parse(dl.body)
                if (result.proxies.isEmpty()) throw Exception("订阅里没有可用节点")
                val idx = SubStore.add(prefs, filesDir, name, url, dl.body)
                SubStore.setUserinfo(prefs, idx, dl.userinfo)
                runOnUiThread {
                    buildSubRows()
                    toast(
                        "已添加，共 " + result.proxies.size +
                            " 个节点（点那行切过去）"
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("添加失败：" + (e.message ?: "未知错误"))
                }
            }
        }.start()
    }

    /** 用户点了横幅上的“安装”：再验一次签与版本号，验过走系统安装器让用户确认。 */
    private fun installCachedUpdate(tag: String) {
        AppUpdateRunner.installCachedApk(this, tag) { ok, msg ->
            runOnUiThread {
                if (ok) {
                    toast(msg)
                    hideUpdateBanner()
                    return@runOnUiThread
                }
                if (msg == AppUpdateRunner.NEED_UNKNOWN_SOURCES) {
                    hideUpdateBanner()
                    showUnknownSourcesDialog()
                    return@runOnUiThread
                }
                toast("安装失败：$msg")
                hideUpdateBanner()
            }
        }
    }

    /** 去系统设置开“允许安装未知应用”的对话框（下载/安装两路共用）。 */
    private fun showUnknownSourcesDialog() {
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("需要先允许安装未知应用")
            .setMessage(
                "安卓要求先在系统设置里允许 JCGo 安装未知应用，" +
                    "开了之后再回来点一次下载更新。"
            )
            .setPositiveButton("去设置") { _, _ ->
                val intent = Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES
                )
                intent.data = android.net.Uri.parse("package:$packageName")
                startActivity(intent)
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 用户点了下载：横幅实时显示进度，下完验签名，验过走系统安装器
     *  让用户确认安装；失败在横幅上明说原因、给重试。 */
    private fun downloadAppUpdate(tag: String) {
        showUpdateBannerDownloading(tag)
        AppUpdateRunner.downloadAndInstall(this, tag, onProgress = { d, t ->
            runOnUiThread { updateDownloadProgress(tag, d, t) }
        }) { ok, msg ->
            runOnUiThread {
                if (ok) {
                    toast(msg)
                    hideUpdateBanner()
                    return@runOnUiThread
                }
                if (msg == AppUpdateRunner.NEED_UNKNOWN_SOURCES) {
                    hideUpdateBanner()
                    showUnknownSourcesDialog()
                    return@runOnUiThread
                }
                showUpdateBannerFailed(tag, msg)
            }
        }
    }

    // ---- 延迟测试 ----

    private fun runDelayTest() {
        // 测速方式在“更多”里选（默认自动）；TCP 直连服务器握手、ICMP 调系统
        // ping，开关没开也能测
        val mode = DelayTester.parseMode(prefs.getString(DelayTester.PREF_DELAY_MODE, null))
        if (mode != DelayTester.Mode.TCP && mode != DelayTester.Mode.ICMP && !MiniVpnService.running) {
            toast("先启动代理再测速（TCP / ICMP 测速不用开代理，在“更多”里切测速方式）")
            return
        }
        if (delayTestRunning) {
            toast("正在测速…")
            return
        }
        if (proxies.isEmpty()) {
            toast("先导入订阅")
            return
        }
        delayTestRunning = true
        toast("正在测速…")
        // 联网记录：测延迟只连本机 127.0.0.1:9090，不出外网（TCP 测速直连节点服务器时另记一条）
        NetGuard.record(filesDir, "测延迟", "127.0.0.1:9090", "本机接口")
        Thread {
            val testUrl = DelayTester.resolveTestUrl(
                prefs.getString(DelayTester.PREF_DELAY_URL_PRESET, null),
                prefs.getString(DelayTester.PREF_DELAY_URL_CUSTOM, null)
            )
            // 第 0 行是“自动选择”，从第 1 行开始逐个测；
            // 真活检测：每个节点拉两次小数据，算延迟、抖动、丢包。
            // v2.3.2：三个节点并行测（固定 3 线程），每测完一个就
            // 刷新一行，不再串行等全测完；单节点最坏约 29 秒，
            // 串行 3 个要 90 秒以上、界面全程只显示“正在测速…”。
            val nodeCount = allNodeItems.size - 1
            val pool = Executors.newFixedThreadPool(3)
            val latch = CountDownLatch(nodeCount)
            for (i in 1 until allNodeItems.size) {
                val item = allNodeItems[i]
                pool.execute {
                    try {
                        val measured = measureNode(item, mode, testUrl)
                        runOnUiThread {
                            item.setDelayResult(measured.first, measured.second, measured.third)
                            refreshNodeList()
                        }
                    } catch (ignored: Exception) {
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await()
            pool.shutdown()
            // 稳定性记录：每次测速顺手记一笔（不单独跑任务）
            val nowMs = System.currentTimeMillis()
            for (i in 1 until allNodeItems.size) {
                val item = allNodeItems[i]
                NodeStability.record(
                    filesDir, item.name,
                    (item.delayMs ?: -1) >= 0, nowMs
                )
                // v2.3.4：测速结果持久化 30 天（测一次留档，不用反复测）
                DelayArchive.record(filesDir, item.name, (item.delayMs ?: -1).toInt(), nowMs)
            }
            // 游戏加速用：把这次测到的延迟存下来（“更多”里读；节点名里可能有 =，解析时按最后一个 = 切）
            prefs.edit().putString(
                "node_delays",
                allNodeItems.filter { !it.isAuto && it.delayMs != null }
                    .joinToString("\n") { it.name + "=" + it.delayMs }
            ).apply()
            delayTestRunning = false
            runOnUiThread {
                for (item in allNodeItems) {
                    if (!item.isAuto) {
                        item.stabilityText = NodeStability.text(
                            NodeStability.availability(filesDir, item.name, System.currentTimeMillis())
                        )
                    }
                }
                refreshNodeList()
                checkFailoverAfterDelayTest()
                toast("测速完成，不通的节点已隐藏")
            }
        }.start()
    }

    /** 测一个节点：返回（详细结果，抖动，失败次数）。 */
    private fun measureNode(
        item: NodeAdapter.NodeItem, mode: DelayTester.Mode, testUrl: String
    ): Triple<DelayTester.DelayResult, Int, Int> {
        if (mode == DelayTester.Mode.TCP) {
            val tcp = tcpResultFor(item)
            return Triple(tcp, 0, if (tcp.ok()) 0 else 1)
        }
        if (mode == DelayTester.Mode.ICMP) {
            // ICMP 只手动选：调系统 ping 测节点服务器往返，不进自动。
            val icmp = icmpResultFor(item)
            return Triple(icmp, 0, if (icmp.ok()) 0 else 1)
        }
        if (mode == DelayTester.Mode.HTTP) {
            val live = DelayTester.testLivenessDetailed(
                item.name, testUrl, DelayTester.LIVENESS_TIMEOUT_MS
            )
            return Triple(live.result, live.jitterMs, live.fails)
        }
        // 自动模式（v2.3.3）：TCP 优先——先直连节点服务器握手，通了
        // 就用 TCP 的数（这就是“自己到节点的延迟”，不依赖核心、更快，
        // 开关没开也能测到这一步）；TCP 不通再走 HTTP 真活检测补一次；
        // Hy2、TUIC 走 UDP，TCP 握手不适用，跳过 TCP 直接走 HTTP。
        // TCP 通了抖动/丢包清零（见 DelayTester.mergeAutoTcpFirst），
        // 不能再按 HTTP 的失败次数标“丢包”。
        val tcp = if (DelayTester.tcpApplies(item.proto)) tcpResultFor(item) else null
        if (tcp != null && tcp.ok()) {
            return Triple(tcp, 0, 0)
        }
        val live = DelayTester.testLivenessDetailed(
            item.name, testUrl, DelayTester.LIVENESS_TIMEOUT_MS
        )
        return DelayTester.mergeAutoTcpFirst(tcp, live)
    }

    /** ICMP 测速：调系统 ping 测该节点的服务器往返；找不到服务器信息就按不通算。 */
    private fun icmpResultFor(item: NodeAdapter.NodeItem): DelayTester.DelayResult {
        val proxy = proxies.firstOrNull { it["name"]?.toString() == item.name }
        val sp = DelayTester.serverPortFor(proxy)
            ?: return DelayTester.DelayResult(
                -1, DelayTester.Method.ICMP, DelayTester.FailReason.ICMP_UNAVAILABLE,
                "（没拿到节点服务器地址）"
            )
        NetGuard.record(filesDir, "测速 ICMP", sp.first, "系统 ping")
        return DelayTester.testIcmpDelay(sp.first)
    }

    /** TCP 测速：直连该节点的服务器 IP:端口测握手；找不到服务器信息就按不通算。 */
    private fun tcpResultFor(item: NodeAdapter.NodeItem): DelayTester.DelayResult {
        val proxy = proxies.firstOrNull { it["name"]?.toString() == item.name }
        val sp = DelayTester.serverPortFor(proxy)
            ?: return DelayTester.DelayResult(
                -1, DelayTester.Method.TCP, DelayTester.FailReason.TCP_UNREACHABLE
            )
        NetGuard.record(filesDir, "测速 TCP", sp.first, "直连握手")
        return DelayTester.testTcpDelay(sp.first, sp.second)
    }

    /** 生成当前配置（v2.3.4 追加：网站规则 + 自建规则 + 链式代理 + 当前节点 DNS）。 */
    private fun buildConfigWithAll(): String {
        return ConfigGen.buildConfigWithGroups(
            proxies, mode, ensureGeoData(), adBlock, perAppRules(),
            loadCustomGroups(), loadCustomDns(),
            loadSiteRules(), loadCustomRules(), loadChainOverrides(), loadActiveDns()
        )
    }

    /** 按网站选节点：从 prefs（site_rules）读。 */
    private fun loadSiteRules(): List<SmartGroups.SiteRule> {
        return SmartGroups.parseSiteRules(prefs.getString(SmartGroups.PREF_SITE_RULES, null))
    }

    /** 自建规则：连接记录建的 + 游戏直连的（都存在 custom_rules）。 */
    private fun loadCustomRules(): List<String> {
        return ConnRuleBuilder.parseStored(
            prefs.getString(ConnRuleBuilder.PREF_CUSTOM_RULES, null)
        )
    }

    /** 链式代理：从 prefs（proxy_chain）读，校验不过返回空（不断链）。 */
    private fun loadChainOverrides(): Map<String, String> {
        val chain = ProxyChain.parseStored(prefs.getString(ProxyChain.PREF_CHAIN, null))
        if (chain.isEmpty()) return emptyMap()
        if (ProxyChain.validate(chain, SubParser.names(proxies)).isNotEmpty()) return emptyMap()
        return ProxyChain.overrides(chain)
    }

    /** 当前节点单独指定的 DNS（没设就用全局自定义 DNS）。 */
    private fun loadActiveDns(): CustomDns.DnsSetting? {
        val perProxy = CustomDns.parsePerProxy(
            prefs.getString(CustomDns.PREF_PER_PROXY, null)
        )
        return CustomDns.resolveFor(selectedNode, perProxy, loadCustomDns())
    }

    /**
     * v2.3.4：不断流切换——先调控制器 PUT /proxies/PROXY 改选择，
     * 成功就不重启（已建立的连接不断）；失败回落到重启核心。
     * 2b 步骤⑥：改走当前在用的核心（`CoreFactory.activeCore()`；
     * 组合适配器里只在引擎内原子切换出站目标，不调前端）。
     */
    private fun switchNodeSeamless(node: String) {
        Thread {
            val ok = switchNodeViaCore(node)
            runOnUiThread {
                if (ok) {
                    refreshNodeList()
                    toast(getString(R.string.toast_switched_seamless, node))
                } else {
                    restartProxy()
                }
            }
        }.start()
    }

    /**
     * 经 Core 接口切节点（不断流，失败返回 false → 调用方重启）。
     * 2b 第 5 步（§6.4）：自研核模式下、当前跑的是默认核心
     * （之前回落过）、目标节点适用时，不断流切换换不来自研核
     * （出站引擎不同），返回 false 让调用方走 restartProxy，
     * 启动时工厂重新选核心；设置值不变。
     */
    private fun switchNodeViaCore(node: String): Boolean {
        val active = CoreFactory.activeCore()
        if (active === MihomoCore &&
            CoreChoice.isJcCoreChoice(prefs.getString(CoreChoice.PREF_CORE_CHOICE, null))
        ) {
            val map = proxies.firstOrNull { it["name"]?.toString() == node }
            if (map != null && CoreChoice.isEligible(map)) return false
        }
        return active.selectNode(node)
    }

    /** 记一次最近用过的节点，并刷新桌面长按快捷方式（动态那 3 条）。 */
    private fun recordRecentNode(node: String) {
        val recent = AppShortcuts.recordRecent(
            AppShortcuts.parseRecent(prefs.getString("recent_nodes", null)), node
        )
        prefs.edit().putString("recent_nodes", AppShortcuts.recentToStored(recent)).apply()
        updateDynamicShortcuts()
    }

    /** 刷新动态快捷方式（最近 3 个节点；系统不支持就静默跳过）。 */
    private fun updateDynamicShortcuts() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 25) return
            val sm = getSystemService(android.content.pm.ShortcutManager::class.java)
                ?: return
            val dynamic = AppShortcuts.buildDynamic(
                AppShortcuts.parseRecent(prefs.getString("recent_nodes", null))
            )
            val list = ArrayList<android.content.pm.ShortcutInfo>()
            for (d in dynamic) {
                val i = Intent(this, MainActivity::class.java)
                    .setAction(AppShortcuts.ACTION_NODE)
                    .putExtra(AppShortcuts.EXTRA_NODE, d.node)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                list.add(
                    android.content.pm.ShortcutInfo.Builder(this, d.id)
                        .setShortLabel(d.label)
                        .setIcon(
                            android.graphics.drawable.Icon.createWithResource(
                                this, android.R.drawable.ic_dialog_info
                            )
                        )
                        .setIntent(i)
                        .build()
                )
            }
            sm.dynamicShortcuts = list
        } catch (ignored: Exception) {
        }
    }

    /** 处理长按图标快捷方式的 intent（开关 / 切换节点 / 切到某节点）。 */
    private fun handleShortcutIntent(intent: Intent?) {
        when (intent?.action) {
            AppShortcuts.ACTION_TOGGLE -> {
                if (MiniVpnService.lifecycle.isAlive()) stopProxy() else startProxy()
            }
            // v2.3.4：Bento 卡片主页的开关卡点一下也走这里（singleTop，
            // 不会多开一个主界面）
            "com.jcclash.BENTO_TOGGLE" -> {
                if (MiniVpnService.lifecycle.isAlive()) stopProxy() else startProxy()
            }
            AppShortcuts.ACTION_SWITCH -> {
                toast("在节点列表里点一个节点就切过去了")
            }
            AppShortcuts.ACTION_NODE -> {
                val node = intent.getStringExtra(AppShortcuts.EXTRA_NODE) ?: return
                if (SubParser.names(proxies).contains(node)) {
                    selectedNode = node
                    prefs.edit().putString("selected_node", node).apply()
                    recordRecentNode(node)
                    if (MiniVpnService.running) switchNodeSeamless(node)
                    else refreshNodeList()
                }
            }
        }
    }

    /** MCP 服务：开了就在本机 127.0.0.1 上监听（默认关闭）。 */
    private fun startMcpIfEnabled() {
        stopMcp()
        if (!prefs.getBoolean(McpServer.PREF_ENABLED, false)) return
        val port = McpServer.clampPort(prefs.getInt(McpServer.PREF_PORT, McpServer.DEFAULT_PORT))
        val server = McpServer(port, object : McpServer.Provider {
            override fun statusJson(): String {
                return "{\"running\":" + MiniVpnService.running +
                    ",\"node\":" + ConfigGen.jsonQuote(selectedNode) +
                    ",\"version\":" + ConfigGen.jsonQuote(BuildConfigVersionName()) + "}"
            }

            override fun nodesJson(): String {
                val names = SubParser.names(proxies)
                return "[" + names.joinToString(",") { ConfigGen.jsonQuote(it) } + "]"
            }

            override fun diagnosisJson(): String {
                return ConfigGen.jsonQuote(
                    "代理" + (if (MiniVpnService.running) "运行中" else "未开启") +
                        "，当前节点：" + (selectedNode ?: "未选") +
                        "，节点数：" + proxies.size
                )
            }

            override fun connectionsJson(): String {
                return "[]"
            }

            override fun switchNode(name: String): Boolean {
                if (!SubParser.names(proxies).contains(name) &&
                    name != ConfigGen.AUTO_GROUP_NAME
                ) return false
                selectedNode = name
                prefs.edit().putString("selected_node", name).apply()
                return if (MiniVpnService.running) {
                    switchNodeViaCore(name)
                } else {
                    true
                }
            }
        })
        if (server.start()) mcpServer = server
    }

    private fun stopMcp() {
        try {
            mcpServer?.stop()
        } catch (ignored: Exception) {
        }
        mcpServer = null
    }

    private fun BuildConfigVersionName(): String {
        return try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "2.3.4"
        } catch (e: Exception) {
            "2.3.4"
        }
    }

    /** 测速完检查当前节点：连续两次不通就自动切备。 */
    private fun checkFailoverAfterDelayTest() {
        val sel = selectedNode ?: return
        if (sel == ConfigGen.AUTO_GROUP_NAME) return
        val item = allNodeItems.firstOrNull { it.name == sel } ?: return
        val ok = (item.delayMs ?: -1) >= 0
        if (!failoverTracker.record(ok)) return
        tryFailover(sel)
    }

    /**
     * 切备：挑下一个能用的节点，切过去、发通知；没得切就不动。
     * 被切走的手动节点记下来（failover_original），等它恢复了也
     * 不自动切回去（免得来回跳），用户自己再选。
     */
    private fun tryFailover(fromNode: String) {
        val next = AutoFailover.pickNext(
            fromNode,
            allNodeItems.filter { !it.isAuto }.map {
                AutoFailover.Candidate(it.name, it.delayMs?.toInt())
            }
        )
        if (next == null) {
            toast("当前节点不通，没有可切的备用节点")
            failoverTracker.reset()
            return
        }
        failoverTracker.noteOriginal(fromNode)
        failoverTracker.reset()
        selectedNode = next
        prefs.edit()
            .putString("selected_node", next)
            .putString("failover_original", fromNode)
            .apply()
        FailoverNotifier.notify(this, fromNode, next)
        if (MiniVpnService.running) restartProxy()
        refreshNodeList()
    }

    /** 流量卡片点开：每个节点今天各用了多少（上行/下行分开，按用量排）。 */
    private fun showNodeTrafficDialog() {
        val rows = nodeTrafficTracker.today(filesDir, System.currentTimeMillis())
        if (rows.isEmpty()) {
            toast("今天还没有按节点的流量（代理跑起来后才开始记）")
            return
        }
        val sb = StringBuilder()
        for (r in rows) {
            sb.append(r.node).append("\n  ↑ ")
                .append(TrafficStats.formatBytes(r.up)).append("  ↓ ")
                .append(TrafficStats.formatBytes(r.down)).append("\n")
        }
        SkinApplier.showGlassDialog(this, prefs, android.app.AlertDialog.Builder(this)
            .setTitle("今天各节点流量")
            .setMessage(sb.toString().trim())
            .setPositiveButton("知道了", null)
            )
    }

    /**
     * 拉一次核心 /connections 快照，喂给按节点流量跟踪器（失败就跳过，等下次）。
     * 2b 步骤② G-11：原来是硬编码 `URL("http://127.0.0.1:9090/connections")`，
     * 改成走 `MihomoCore.connections()`（端口走适配器的 controllerPort，
     * 不再写死 9090）。
     */
    private fun fetchNodeTrafficSnapshot() {
        try {
            val conns = MihomoCore.connections()
            val samples = conns.map {
                NodeTraffic.Sample(it.id, it.node, it.upload, it.download)
            }
            nodeTrafficTracker.record(filesDir, samples, System.currentTimeMillis())
        } catch (ignored: Exception) {
        }
    }

    // ---- 代理开关 ----

    /**
     * 重启代理（换节点 / 换订阅后）：先停，800ms 后再起。
     * 排队时记下用户点关的代数——用户在 800ms 内点了关，重起就不执行
     *（旧 bug：延迟重起会把刚关掉的代理又拉起来）。
     */
    private fun restartProxy() {
        val gen = MiniVpnService.lifecycle.currentUserStopGeneration()
        stopService(Intent(this, MiniVpnService::class.java))
        handler.postDelayed({
            if (MiniVpnService.lifecycle.isUserStopGenerationCurrent(gen)) {
                startVpnService()
            }
        }, 800)
    }

    /**
     * 点关（v2.3 修“能开不能关”）：
     * 1. 先记一笔用户点关：取消所有已排队的延迟重起，并作废在跑的启动线程；
     * 2. 界面立刻变“已关闭”（乐观显示，不等 1 秒轮询），同时播关的动画；
     * 3. 服务里显式停 TUN + 写 running=false，再 stopService 兜底；
     * 4. 2 秒后核实一次：还在跑就再补一次停。
     */
    private fun stopProxy() {
        MiniVpnService.lifecycle.noteUserStop()
        optimisticOff = true
        renderStopped()
        playSwitchOffAnimation()
        // 用户主动点关：播关音（播失败也只静默跳过，不影响关代理）
        ToggleSoundPlayer.play(this, false)
        val stop = Intent(this, MiniVpnService::class.java)
        stop.action = MiniVpnService.ACTION_STOP
        try {
            startService(stop)
        } catch (ignored: Exception) {
        }
        stopService(Intent(this, MiniVpnService::class.java))
        handler.removeCallbacks(verifyStopRunnable)
        handler.postDelayed(verifyStopRunnable, 2000)
    }

    /** 点关后 2 秒的核实：还在跑就再补一次停，并把界面翻回真实状态。 */
    private fun verifyStopped() {
        optimisticOff = false
        if (MiniVpnService.lifecycle.isAlive()) {
            MiniVpnService.lifecycle.noteUserStop()
            val stop = Intent(this, MiniVpnService::class.java)
            stop.action = MiniVpnService.ACTION_STOP
            try {
                startService(stop)
            } catch (ignored: Exception) {
            }
            stopService(Intent(this, MiniVpnService::class.java))
            toast("代理还没停下来，已再补一次停止")
        }
        refreshStateUi()
    }

    /** 立刻画成“已关闭”的样子（乐观显示 + 关动画共用这组文案/颜色）。 */
    private fun renderStopped() {
        tvStatus.text = "○ 代理未开启"
        tvStatus.setTextColor(resources.getColor(R.color.text_secondary))
        tvStatus.setTypeface(null, android.graphics.Typeface.NORMAL)
        tvSwitchLabel.text = "已关闭"
        setSwitchBackground(false)
    }

    private fun startProxy() {
        // 刚点了关又马上点开：取消乐观关与 2 秒核实，别让它把新开的翻回去
        optimisticOff = false
        handler.removeCallbacks(verifyStopRunnable)
        startRetryCount = 0
        if (proxies.isEmpty()) {
            toast("先导入订阅")
            return
        }
        if (selectedNode.isNullOrEmpty()) {
            toast("先选一个节点")
            return
        }
        // 2b 步骤③（§6.4 回落规则）：核心选择是自研核、当前节点不适用时，
        // 本次启动自动回落默认核心并提示一次；设置值保持“自研核”不变
        //（用户换回适用节点后自动切过去，第 5 步接线）。
        if (CoreChoice.isJcCoreChoice(prefs.getString(CoreChoice.PREF_CORE_CHOICE, null)) &&
            selectedNode != ConfigGen.AUTO_GROUP_NAME
        ) {
            val map = proxies.firstOrNull { it["name"]?.toString() == selectedNode }
            if (map != null && !CoreChoice.isEligible(map)) {
                toast("当前节点不支持自研核，已用默认核心启动")
            }
        }
        try {
            saveFile("config.yaml", buildConfigWithAll())
        } catch (e: Exception) {
            toast("生成配置失败：" + e.message)
            return
        }
        // 校验都过了、用户主动点开：播开音（播失败只静默跳过）
        ToggleSoundPlayer.play(this, true)
        val intent = VpnService.prepare(this)
        if (intent != null) {
            startActivityForResult(intent, REQ_VPN)
        } else {
            startVpnService()
        }
    }

    private fun startVpnService() {
        // 旧服务正在销毁（STOPPING）时立刻重开会被状态机拒绝：等 500ms
        // 再试，最多 3 次（开→关→开连点就走这条路）。
        if (MiniVpnService.lifecycle.state == ProxyLifecycle.State.STOPPING) {
            if (startRetryCount < 3) {
                startRetryCount++
                handler.postDelayed({ startVpnService() }, 500)
            } else {
                toast("代理正在停止，稍等一下再开")
            }
            return
        }
        startRetryCount = 0
        // 换节点 / 换模式重启时配置要按当前选择重写
        try {
            if (proxies.isNotEmpty() && selectedNode != null) {
                saveFile("config.yaml", buildConfigWithAll())
            }
        } catch (e: Exception) {
            toast("生成配置失败：" + e.message)
            return
        }
        val i = Intent(this, MiniVpnService::class.java)
        i.putExtra("node", selectedNode)
        // v2.3.4：代理模式（不建 TUN，只起核心 + 本机 7890 端口）
        if (ProxyMode.modeFrom(prefs.getString(ProxyMode.PREF_MODE, null)) ==
            ProxyMode.Mode.PROXY
        ) {
            i.putExtra("proxy_mode", true)
        }
        recordRecentNode(selectedNode ?: "")
        // minSdk 26：不用再分 O 上下，一律 startForegroundService
        startForegroundService(i)
    }

    // ---- 状态与流量 ----

    private fun refreshStateUi() {
        val running = MiniVpnService.running
        // 乐观关：用户点了关、2 秒核实还没跑完时，轮询与状态广播不覆盖
        // “已关闭”的显示（停服务本身有延迟）；核实跑完（optimisticOff
        // 已清）再按真实状态画。
        if (optimisticOff && MiniVpnService.lifecycle.isAlive()) return
        val stateChanged = running != wasRunning
        if (running) {
            tvStatus.text = "● 代理已开启"
            tvStatus.setTextColor(resources.getColor(R.color.brand_blue_text))
            tvStatus.setTypeface(null, android.graphics.Typeface.BOLD)
            tvSwitchLabel.text = "已开启"
        } else {
            if (MiniVpnService.lastError != null) {
                tvStatus.text = "状态：启动失败：" + MiniVpnService.lastError
                tvStatus.setTextColor(resources.getColor(R.color.red_warn))
            } else {
                tvStatus.text = "○ 代理未开启"
                tvStatus.setTextColor(resources.getColor(R.color.text_secondary))
            }
            tvStatus.setTypeface(null, android.graphics.Typeface.NORMAL)
            tvSwitchLabel.text = "已关闭"
        }
        // 开关背景：状态真变了播过渡动画（点关那下已经播过的不重复播）；
        // 定期刷新只直接设背景。动画只是视觉效果，代理本身早已开/关。
        if (stateChanged && switchAnimArmed && !optimisticOff && appliedSkinId == "blue") {
            if (running) playSwitchOnAnimation() else playSwitchOffAnimation()
        } else {
            setSwitchBackground(running)
        }
        // 今日流量卡片（代理转发的当天累计）+ 实时速度
        val now = System.currentTimeMillis()
        val t = TrafficStats.today(filesDir, now)
        tvTrafficToday.text = "上行 " + TrafficStats.formatBytes(t[0]) +
            " · 下行 " + TrafficStats.formatBytes(t[1])
        if (running && MihomoCore.isLoaded()) {
            try {
                val o = JSONObject(MihomoCore.trafficJson())
                tvTrafficSpeed.text = "实时上行 " + fmtSpeed(o.optLong("up")) +
                    " · 下行 " + fmtSpeed(o.optLong("down"))
            } catch (ignored: Exception) {
                // 流量 JSON 解析失败就保持上一次显示
            }
            // 流量统计：核心累计值算增量记到当天（最多 5 秒记一次）；
            // 同时取系统 UID 计数，分开记“App 自己用的流量”
            try {
                val tt = MihomoCore.totalTrafficJson()
                val o2 = JSONObject(tt)
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastTrafficRecordMs >= 5000) {
                    lastTrafficRecordMs = nowMs
                    val uidUp = android.net.TrafficStats.getUidTxBytes(
                        android.os.Process.myUid()
                    )
                    val uidDown = android.net.TrafficStats.getUidRxBytes(
                        android.os.Process.myUid()
                    )
                    if (uidUp >= 0 && uidDown >= 0) {
                        TrafficStats.recordSplit(
                            filesDir,
                            o2.optLong("up"), o2.optLong("down"),
                            uidUp, uidDown, nowMs
                        )
                    } else {
                        TrafficStats.record(
                            filesDir,
                            o2.optLong("up"), o2.optLong("down"), nowMs
                        )
                    }
                    // 流量提醒：本月用到阈值就提醒一次（App 内 + 通知栏）
                    checkTrafficAlert(nowMs)
                    // 按节点看流量：后台拉一次 /connections 快照（5 秒一次，和流量统计同节奏）
                    Thread { fetchNodeTrafficSnapshot() }.start()
                    // v2.3.4：5 秒一次的自动化检查（阈值切节点 / 时间段换节点 /
                    // 定时自动测速 / SSID 自动开关 / 网络变化提醒）
                    checkPeriodicAutoTasks(nowMs)
                }
            } catch (ignored: Exception) {
                // 统计失败不影响代理本身
            }
        } else if (!running) {
            tvTrafficSpeed.text = "实时上行 0 B/s · 下行 0 B/s"
        }
        // 刚启动成功就自动测一次延迟
        if (running && !wasRunning) {
            handler.postDelayed({ runDelayTest() }, 2000)
        }
        // 核心启动失败：同一条错误只记一次；连续两次启动失败也切备
        // （节点挂了导致核心连不上时，不用用户手动换）
        val err = MiniVpnService.lastError
        if (!running && err != null && err != failoverErrorSeen) {
            failoverErrorSeen = err
            val sel = selectedNode
            if (sel != null && sel != ConfigGen.AUTO_GROUP_NAME &&
                failoverTracker.record(false)
            ) {
                tryFailover(sel)
            }
        } else if (running) {
            failoverErrorSeen = null
        }
        wasRunning = running
    }

    /**
     * v2.3.4：5 秒一次的自动化检查（都在后台线程外轻量判定，重活走线程）。
     * - 流量阈值切节点：当前节点今天用量到阈值就换用量最少的节点；
     * - SSID 自动开关：到家关、出门开（1 分钟节流）；
     * - 网络变化提醒：Wi-Fi/流量变了提醒一次。
     * 注意：按时间段换节点与定时自动测速 v2.3.5 起改走 AlarmManager
     * （SlotScheduler / SpeedTestScheduler），不再放轮询里——
     * 轮询只在主界面活着时跑，进程一杀就停，闹钟不会。
     */
    private fun checkPeriodicAutoTasks(nowMs: Long) {
        val sel = selectedNode
        // ---- 流量阈值切节点 ----
        val thresholdMb = prefs.getLong(TrafficThreshold.PREF_THRESHOLD_MB, 0L)
        if (thresholdMb > 0 && sel != null && sel != ConfigGen.AUTO_GROUP_NAME) {
            val rows = nodeTrafficTracker.today(filesDir, nowMs)
            val row = rows.firstOrNull { it.node == sel }
            val used = if (row == null) 0L else row.up + row.down
            if (TrafficThreshold.shouldSwitch(used, thresholdMb)) {
                val todayMap = HashMap<String, Long>()
                for (r in rows) todayMap[r.node] = r.up + r.down
                for (n in SubParser.names(proxies)) {
                    if (!todayMap.containsKey(n)) todayMap[n] = 0L
                }
                val next = TrafficThreshold.pickNext(sel, todayMap)
                if (next != null) {
                    selectedNode = next
                    prefs.edit().putString("selected_node", next).apply()
                    FailoverNotifier.notify(
                        this, sel, next
                    )
                    toast(TrafficThreshold.switchText(sel, next, used))
                    if (MiniVpnService.running) switchNodeSeamless(next)
                    refreshNodeList()
                    return
                }
            }
        }
        // ---- SSID 自动开关 + 网络变化提醒（30 秒节流） ----
        if (nowMs - lastSsidCheckMs >= 30_000) {
            lastSsidCheckMs = nowMs
            Thread {
                try {
                    val snap = currentNetSnapshot()
                    val homeSsids = SsidAuto.parseSsids(
                        prefs.getString(SsidAuto.PREF_HOME_SSIDS, null)
                    )
                    val desired = SsidAuto.desiredState(
                        snap.ssid, homeSsids,
                        prefs.getBoolean(SsidAuto.PREF_HOME_OFF, false),
                        prefs.getBoolean(SsidAuto.PREF_AWAY_ON, false),
                        MiniVpnService.running,
                        prefs.getLong("last_manual_toggle_ms", 0L),
                        System.currentTimeMillis()
                    )
                    val fp = snap.fingerprint()
                    val prevFp = lastNetFingerprint
                    lastNetFingerprint = fp
                    runOnUiThread {
                        if (prevFp != null && prevFp != fp) {
                            val prev = lastNetSnapshot
                            val notice = NetInfo.changeNotice(prev, snap)
                            if (notice != null) toast(notice)
                        }
                        lastNetSnapshot = snap
                        if (desired == true) {
                            toast("已离开家里 Wi-Fi，自动开启代理")
                            startProxy()
                        } else if (desired == false) {
                            toast("已连上家里 Wi-Fi，自动关闭代理")
                            stopProxy()
                        }
                    }
                } catch (ignored: Exception) {
                }
            }.start()
        }
    }

    private var lastNetSnapshot: NetInfo.Snapshot? = null

    /** 读一次当前网络快照（SSID 读不到时为 null，不报错）。 */
    private fun currentNetSnapshot(): NetInfo.Snapshot {
        var ssid: String? = null
        var localIp: String? = null
        var type = "NONE"
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            val info = cm.activeNetworkInfo
            if (info != null && info.isConnected) {
                type = if (info.type == android.net.ConnectivityManager.TYPE_WIFI) "WIFI"
                else "MOBILE"
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE)
                as android.net.wifi.WifiManager
            val wifiInfo = wm.connectionInfo
            if (wifiInfo != null && wifiInfo.ssid != null &&
                wifiInfo.ssid != "<unknown ssid>"
            ) {
                ssid = wifiInfo.ssid.removeSurrounding("\"")
            }
            val ip = wifiInfo?.ipAddress ?: 0
            if (ip != 0) {
                localIp = "${ip and 0xFF}.${(ip shr 8) and 0xFF}.${(ip shr 16) and 0xFF}.${(ip shr 24) and 0xFF}"
            }
        } catch (ignored: Exception) {
        }
        var gateway: String? = null
        try {
            gateway = NetInfo.parseGateway(File("/proc/net/route").readText())
        } catch (ignored: Exception) {
        }
        return NetInfo.Snapshot(ssid, localIp, gateway, null, type)
    }

    /** 流量提醒：本月代理流量用到阈值就提醒一次（App 内 + 通知栏）。 */
    private fun checkTrafficAlert(now: Long) {
        val capGb = prefs.getFloat("traffic_cap_gb", 0f)
        if (capGb <= 0) return
        val threshold = prefs.getInt(
            "traffic_threshold_pct", TrafficAlert.DEFAULT_THRESHOLD_PCT
        )
        val m = TrafficStats.month(filesDir, now)
        val monthBytes = m[0] + m[1]
        val capBytes = TrafficAlert.gbToBytes(capGb.toDouble())
        val curMonth = TrafficAlert.monthKey(now)
        val alerted = prefs.getString("traffic_alerted_month", null)
        if (TrafficAlert.shouldAlert(monthBytes, capBytes, threshold, alerted, curMonth)) {
            val pct = TrafficAlert.percentUsed(monthBytes, capBytes)
            TrafficAlertNotifier.notify(
                this,
                "本月代理流量已用 $pct%，共 " + TrafficStats.formatBytes(monthBytes) +
                    "，上限 " + capGb + " GB"
            )
            prefs.edit().putString("traffic_alerted_month", curMonth).apply()
        }
    }

    /**
     * 准备 Geo 分流数据库（assets → home 目录），返回是否就绪。
     * 文件已在且大小够就直接返回 true（只做两次 stat，很快）；
     * 任何异常都返回 false，调用方用保底规则，核心照样能起来。
     * 省内存：只有分流规则模式才需要地理库（GEOIP/GEOSITE 规则），
     * 全局/直连模式调用它直接返回 false、不拷文件。
     */
    private fun ensureGeoData(): Boolean {
        if (mode != ConfigGen.MODE_RULE) return false
        try {
            assets.open(GeoData.GEOSITE_FILE).use { a ->
                assets.open(GeoData.GEOIP_FILE).use { b ->
                    geoReady = GeoData.ensureFiles(a, b, filesDir)
                }
            }
        } catch (ignored: Exception) {
            geoReady = false
        }
        return geoReady
    }

    /** 分应用指定节点：把“更多”里存的包名→节点映射转成核心配置规则（只在规则模式生效）。 */
    private fun perAppRules(): List<String> {
        return PerAppNodes.rulesFor(
            PerAppNodes.parse(prefs.getString(PerAppNodes.PREF_KEY, null)),
            SubParser.names(proxies).toSet()
        )
    }

    /** v2.3.4 自建策略组：从 prefs（custom_groups，一行一个“名字|类型|节点1,节点2”）读。 */
    private fun loadCustomGroups(): List<ProxyGroups.GroupDef> {
        return ProxyGroups.parseStored(
            prefs.getString("custom_groups", null), SubParser.names(proxies)
        )
    }

    /** v2.3.4 自定义 DNS：从 prefs（dns_kind + dns_servers）读，没设返回 null 用默认。 */
    private fun loadCustomDns(): CustomDns.DnsSetting? {
        return CustomDns.fromPrefs(
            prefs.getString("dns_kind", null), prefs.getString("dns_servers", null)
        )
    }

    // ---- 开关动画（1 号光晕扩散） ----
    //
    // 只做视觉效果：代理本身点完马上开/关，不等动画播完。
    // 开：开关灰 → 蓝渐变（TransitionDrawable 交叉淡入，约 350ms），
    // 同时三圈蓝光从开关中心依次往外扩（0/150/300ms 起，每圈 600ms，
    // 由深到浅淡出，合起来约 0.9 秒），电源图标轻轻转一下；
    // 关：反向收回去（光晕从外向内收，开关渐变回灰）。
    // 按下去另有轻微缩放回弹（playPressBounce，点开关时立刻播）。

    /** 按下去：轻微缩放回弹（0.93 → 1.0，90ms 压下 + 300ms Overshoot 回弹）。 */
    private fun playPressBounce() {
        llSwitch.animate().cancel()
        llSwitch.animate()
            .scaleX(GlassKit.PRESS_SCALE).scaleY(GlassKit.PRESS_SCALE)
            .setDuration(GlassKit.PRESS_MS.toLong())
            .withEndAction {
                llSwitch.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(GlassKit.RELEASE_MS.toLong())
                    .setInterpolator(
                        android.view.animation.OvershootInterpolator(
                            GlassKit.OVERSHOOT_TENSION
                        )
                    )
                    .start()
            }
            .start()
    }

    /** 开关背景：默认蓝皮肤走 XML drawable；换肤后走皮肤主色渐变（v2.3.4）。 */
    private fun setSwitchBackground(running: Boolean) {
        if (!running) {
            llSwitch.setBackgroundResource(R.drawable.switch_off)
            return
        }
        if (appliedSkinId == "blue") {
            llSwitch.setBackgroundResource(R.drawable.switch_on)
        } else {
            llSwitch.background =
                SkinApplier.switchOnDrawable(SkinApplier.currentSkin(prefs))
        }
    }

    /** 开的动画：颜色渐变变蓝 + 三圈光晕扩散 + 电源图标轻转 + 液态挤压。 */
    private fun playSwitchOnAnimation() {
        crossfadeSwitchBackground(
            R.drawable.switch_off, R.drawable.switch_on
        )
        playHaloRings(expand = true)
        wobblePowerIcon(-18f)
        SkinApplier.liquidSquash(llSwitch)
    }

    /** 关的动画：颜色渐变回灰 + 三圈光晕收回 + 电源图标轻转 + 液态挤压。 */
    private fun playSwitchOffAnimation() {
        crossfadeSwitchBackground(
            R.drawable.switch_on, R.drawable.switch_off
        )
        playHaloRings(expand = false)
        wobblePowerIcon(18f)
        SkinApplier.liquidSquash(llSwitch)
    }

    /** 开关背景交叉淡入（from → to，约 350ms）。 */
    private fun crossfadeSwitchBackground(fromRes: Int, toRes: Int) {
        val from = resources.getDrawable(fromRes, theme)
        val to = resources.getDrawable(toRes, theme)
        val td = android.graphics.drawable.TransitionDrawable(
            arrayOf(from, to)
        )
        td.isCrossFadeEnabled = true
        llSwitch.background = td
        td.startTransition(350)
    }

    /**
     * 三圈光晕：开时从开关中心依次往外扩（0/150/300ms 起，每圈 600ms，
     * 起始透明度由深到浅 0.6/0.45/0.3，合起来约 0.9 秒）；
     * 关时反向收回（从外向内缩，450ms）。
     * 光晕 View 平时透明（alpha 0），播完复位，不挡点击。
     */
    private fun playHaloRings(expand: Boolean) {
        val rings = listOf(vHalo1, vHalo2, vHalo3)
        val startAlphas = if (expand) {
            listOf(0.6f, 0.45f, 0.3f)
        } else {
            listOf(0.4f, 0.3f, 0.2f)
        }
        for ((i, ring) in rings.withIndex()) {
            ring.animate().cancel()
            if (expand) {
                ring.scaleX = 1f
                ring.scaleY = 1f
                ring.alpha = startAlphas[i]
                ring.animate()
                    .scaleX(2f).scaleY(2f).alpha(0f)
                    .setStartDelay((i * 150).toLong()).setDuration(600)
                    .setInterpolator(
                        android.view.animation.DecelerateInterpolator()
                    )
                    .withEndAction {
                        ring.scaleX = 1f
                        ring.scaleY = 1f
                        ring.alpha = 0f
                    }
                    .start()
            } else {
                ring.scaleX = 1.7f
                ring.scaleY = 1.7f
                ring.alpha = startAlphas[i]
                ring.animate()
                    .scaleX(1f).scaleY(1f).alpha(0f)
                    .setStartDelay((i * 100).toLong()).setDuration(450)
                    .setInterpolator(
                        android.view.animation.DecelerateInterpolator()
                    )
                    .withEndAction {
                        ring.scaleX = 1f
                        ring.scaleY = 1f
                        ring.alpha = 0f
                    }
                    .start()
            }
        }
    }

    /** 电源图标轻轻转一下（0 → 偏 18° → 回 0，350ms）。 */
    private fun wobblePowerIcon(degrees: Float) {
        android.animation.ObjectAnimator.ofFloat(
            ivPower, "rotation", 0f, degrees, 0f
        ).apply {
            duration = 350
            start()
        }
    }

    private fun fmtSpeed(bytesPerSec: Long): String {
        if (bytesPerSec < 1024) return bytesPerSec.toString() + " B/s"
        if (bytesPerSec < 1024 * 1024) {
            return String.format("%.1f KB/s", bytesPerSec / 1024.0)
        }
        return String.format("%.2f MB/s", bytesPerSec / 1024.0 / 1024.0)
    }

    // ---- 文件与提示 ----

    private fun saveFile(name: String, content: String) {
        openFileOutput(name, MODE_PRIVATE).use { fos ->
            fos.write(content.toByteArray(StandardCharsets.UTF_8))
        }
    }

    /** 跳过的节点记进 parse.log（只追加，不含订阅链接与密码）。 */
    private fun appendParseLog(skipped: List<String>) {
        try {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date())
            val sb = StringBuilder()
            sb.append("[").append(ts).append("] 导入跳过 ").append(skipped.size)
                .append(" 个节点：\n")
            for (s in skipped) sb.append("  - ").append(s).append("\n")
            openFileOutput("parse.log", MODE_APPEND).use { fos ->
                fos.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
            }
        } catch (ignored: Exception) {
            // 日志写失败不影响导入本身
        }
    }

    private fun readFile(f: File): String {
        FileInputStream(f).use { fis ->
            BufferedReader(InputStreamReader(fis, StandardCharsets.UTF_8)).use { br ->
                val sb = StringBuilder()
                var line: String?
                while (br.readLine().also { line = it } != null) sb.append(line).append('\n')
                return sb.toString()
            }
        }
    }

    /**
     * 2.6：匿名使用统计上报一次（每天一次，由 UsageStats 去重）。
     * 只发约定的 5 个匿名场；解析失败时协议记 "none"。
     * 调用方必须在后台线程执行（内部做网络 I/O）。
     */
    private fun reportUsageStats() {
        val store = UsageStats.SharedPrefsStore(prefs)
        val core = CoreChoice.parseChoice(
            prefs.getString(CoreChoice.PREF_CORE_CHOICE, null)
        )
        var protocol = "none"
        try {
            val sel = prefs.getString("selected_node", null)
            val proxies = SubStore.loadProxies(prefs, filesDir)
            val map = proxies.firstOrNull { it["name"]?.toString() == sel }
            protocol = UsageStats.normalizeProtocol(map?.get("type") as? String)
        } catch (_: Exception) {
        }
        UsageStats.maybeReport(store, AppUpdate.CURRENT_VERSION, core, protocol)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
