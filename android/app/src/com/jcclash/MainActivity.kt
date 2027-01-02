package com.jcclash

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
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
        private const val REQ_RULES_IMPORT = 1005
        const val PREFS = "jc_clash"
        /** Skylark 底部导航三屏（设置不切屏，直接进“更多”）。 */
        private const val TAB_HOME = 0
        private const val TAB_NODES = 1
        private const val TAB_RULES = 2
    }

    private lateinit var spInterval: Spinner
    private lateinit var cbOnStart: CheckBox
    private lateinit var cbHideDead: CheckBox
    private lateinit var lvNodes: ListView
    private lateinit var tvStatus: TextView
    private lateinit var llSwitch: android.widget.LinearLayout
    private lateinit var ivPower: ImageView
    /** Skylark 主页：连接计时、服务器卡片、模式三段、上传/下载卡片。 */
    private lateinit var tvConnectTime: TextView
    private lateinit var llServerCard: View
    private lateinit var tvServerName: TextView
    private lateinit var tvServerProto: TextView
    private lateinit var tvServerFlag: TextView
    private lateinit var tvServerDelay: TextView
    private lateinit var tvModeDesc: TextView
    private lateinit var btnModeSmart: TextView
    private lateinit var btnModeGlobal: TextView
    private lateinit var btnModeDirect: TextView
    private lateinit var tvUploadSpeed: TextView
    private lateinit var tvDownloadSpeed: TextView
    private lateinit var tvUploadToday: TextView
    private lateinit var tvDownloadToday: TextView
    /** Skylark 三屏：首页 / 节点 / 规则 + 底部导航。 */
    private lateinit var llHomeView: View
    private lateinit var llNodesView: View
    private lateinit var llRulesView: View
    private lateinit var tvRulesMode: TextView
    private lateinit var tvRulesDesc: TextView
    private lateinit var tvRulesAdblock: TextView
    /** v2.5.0 规则页：自建规则列表 + 添加表单 + 规则集订阅。 */
    private lateinit var llUserRules: android.widget.LinearLayout
    private lateinit var tvUserRulesCount: TextView
    private lateinit var spRuleType: Spinner
    private lateinit var etRuleValue: EditText
    private lateinit var spRuleTarget: Spinner
    private lateinit var llRuleSets: android.widget.LinearLayout
    private lateinit var tvRuleSetsCount: TextView
    private lateinit var etRuleSetUrl: EditText
    private lateinit var spRuleSetTarget: Spinner
    private lateinit var ivNavHome: ImageView
    private lateinit var ivNavNodes: ImageView
    private lateinit var ivNavRules: ImageView
    private lateinit var ivNavSettings: ImageView
    private lateinit var tvNavHome: TextView
    private lateinit var tvNavNodes: TextView
    private lateinit var tvNavRules: TextView
    private lateinit var tvNavSettings: TextView
    private var currentTab = TAB_HOME
    /** 本次连接开始的时间（毫秒）；0 = 未连接。存 prefs，杀进程重进也接着计时。 */
    private var connectedSinceMs = 0L
    /** 服务器卡片上次显示的“名字|协议”，没变就不重写（1 秒轮询里省掉重复 setText）。 */
    private var lastServerCardText = ""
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
    /** v2.8.0：故障转移事件记录（prefs 存一份 JSON，最多 50 条）。 */
    private var failoverLog = AutoFailover.FailoverLog()
    /** v2.8.0：逐节点出口探针缓存（prefs 存一份 JSON）。 */
    private var exitProbeCache = NodeExitProbe.Cache()
    /** v2.8.0：待测出口的节点（手动点了“测出口”但不是当前节点）。 */
    private var exitProbePending = HashSet<String>()
    /**
     * v2.9.0：节点池（各订阅节点汇池 + 名字→ID lock）。拼装分组不放
     * 内存：MoreActivity 也会改它，MainActivity 生成配置时现读 prefs，
     * 免得两边内存互相覆盖。
     */
    private var nodePool = NodePool.Pool()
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

    /**
     * refreshStateUi 的 setText 缓存（v2.7.2）：1 秒轮询里
     * TextView.setText 即使内容相同也会走一遍排版；闲时状态行、
     * 上下行速度、今日流量每秒都在重排。文字没变就不 setText。
     */
    private var lastStatusText = ""
    private var lastConnectTimeText = ""
    private var lastUploadSpeedText = ""
    private var lastDownloadSpeedText = ""
    private var lastUploadTodayText = ""
    private var lastDownloadTodayText = ""

    /**
     * 名字 → 订阅节点 / 节点行查表（v2.7.2）：applyProxies 里建好。
     * updateServerCard 每秒查一次，原来每次对 proxies 与 allNodeItems
     * 各线性扫一遍（节点越多每秒的活越多）；现在 O(1) 查表。
     */
    private var proxyByName = HashMap<String, Map<String, Any?>>()
    private var nodeItemByName = HashMap<String, NodeAdapter.NodeItem>()

    /** 文字没变就不 setText，返回新的缓存值（调用方直接赋回对应字段）。 */
    private fun setTextIfChanged(tv: TextView, last: String, text: String): String {
        if (last != text) tv.text = text
        return text
    }

    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var poller: Runnable
    private var wasRunning = false
    private var delayTestRunning = false
    private var spinnerReady = false
    /** onCreate 时生效的深色模式；回前台时发现变了就重建应用。 */
    private var appliedThemeMode = ThemeMode.MODE_SYSTEM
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
        // v2.6 Skylark 深色主页：底色与卡片颜色都在 activity_main.xml 里写死，
        // 不再走换肤/液态玻璃（换肤只影响“更多”页）。
        // （最上方标题行已去掉：开关直接顶在最上方，标题不再占地方；
        // 订阅入口是固定头右上角的“＋”，点开就是订阅下拉菜单。）
        appliedSkinId = prefs.getString("skin", "blue") ?: "blue"
        appliedGlass = prefs.getString(GlassKit.PREF_GLASS, "light") ?: "light"
        connectedSinceMs = prefs.getLong("connected_since_ms", 0L)
        // v3.0：MitM 运行时单例（Activity 与 MiniVpnService 共用），
        // 开关与“已安装确认”从 mitm_prefs 恢复（默认关）。
        run {
            val mitmPrefs = getSharedPreferences(MitmController.PREFS_NAME, MODE_PRIVATE)
            val mitm = MitmRuntime.init(java.io.File(filesDir, "mitm"))
            mitm.restore(
                mitmPrefs.getBoolean(MitmController.PREF_ENABLED, false),
                mitmPrefs.getBoolean(MitmController.PREF_INSTALLED, false)
            )
        }
        // 防后门：联网记录写到本机 files 目录（订阅/出口/诊断共用）
        SubFetcher.setLogDir(filesDir)
        // 订阅直连绕开 VPN：订阅拉取的 socket 经 VpnService.protect
        // 保护、不走 TUN（VPN 开着时订阅更新也不受节点故障牵连）。
        SubFetcher.setSocketProtector { MiniVpnService.protectSocket(it) }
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
        tvConnectTime = findViewById(R.id.tv_connect_time)
        llServerCard = findViewById(R.id.ll_server_card)
        tvServerName = findViewById(R.id.tv_server_name)
        tvServerProto = findViewById(R.id.tv_server_proto)
        tvServerFlag = findViewById(R.id.tv_server_flag)
        tvServerDelay = findViewById(R.id.tv_server_delay)
        tvModeDesc = findViewById(R.id.tv_mode_desc)
        btnModeSmart = findViewById(R.id.btn_mode_smart)
        btnModeGlobal = findViewById(R.id.btn_mode_global)
        btnModeDirect = findViewById(R.id.btn_mode_direct)
        tvUploadSpeed = findViewById(R.id.tv_upload_speed)
        tvDownloadSpeed = findViewById(R.id.tv_download_speed)
        tvUploadToday = findViewById(R.id.tv_upload_today)
        tvDownloadToday = findViewById(R.id.tv_download_today)
        llHomeView = findViewById(R.id.ll_home_view)
        llNodesView = findViewById(R.id.ll_nodes_view)
        llRulesView = findViewById(R.id.ll_rules_view)
        tvRulesMode = findViewById(R.id.tv_rules_mode)
        tvRulesDesc = findViewById(R.id.tv_rules_desc)
        tvRulesAdblock = findViewById(R.id.tv_rules_adblock)
        // v2.5.0 规则页：自建规则 + 规则集订阅
        llUserRules = findViewById(R.id.ll_user_rules)
        tvUserRulesCount = findViewById(R.id.tv_user_rules_count)
        spRuleType = findViewById(R.id.sp_rule_type)
        etRuleValue = findViewById(R.id.et_rule_value)
        spRuleTarget = findViewById(R.id.sp_rule_target)
        llRuleSets = findViewById(R.id.ll_rule_sets)
        tvRuleSetsCount = findViewById(R.id.tv_rule_sets_count)
        etRuleSetUrl = findViewById(R.id.et_ruleset_url)
        spRuleSetTarget = findViewById(R.id.sp_ruleset_target)
        findViewById<View>(R.id.btn_rule_add).setOnClickListener { addUserRuleFromForm() }
        findViewById<View>(R.id.btn_rules_import).setOnClickListener { showImportRulesDialog() }
        findViewById<View>(R.id.btn_rules_export).setOnClickListener { showExportRulesDialog() }
        findViewById<View>(R.id.btn_ruleset_add).setOnClickListener { addRuleSetFromForm() }
        findViewById<View>(R.id.btn_ruleset_presets).setOnClickListener { showRuleSetPresetDialog() }
        ivNavHome = findViewById(R.id.iv_nav_home)
        ivNavNodes = findViewById(R.id.iv_nav_nodes)
        ivNavRules = findViewById(R.id.iv_nav_rules)
        ivNavSettings = findViewById(R.id.iv_nav_settings)
        tvNavHome = findViewById(R.id.tv_nav_home)
        tvNavNodes = findViewById(R.id.tv_nav_nodes)
        tvNavRules = findViewById(R.id.tv_nav_rules)
        tvNavSettings = findViewById(R.id.tv_nav_settings)
        // 上传/下载卡片点开：每个节点今天各用了多少（上行/下行分开，按用量排）
        val trafficClick = View.OnClickListener { showNodeTrafficDialog() }
        findViewById<View>(R.id.ll_up_card).setOnClickListener(trafficClick)
        findViewById<View>(R.id.ll_down_card).setOnClickListener(trafficClick)
        // 服务器卡片点开：切到节点页选节点
        llServerCard.setOnClickListener { showTab(TAB_NODES) }
        // 模式三段切换：点一下就生效（在跑就重起代理应用）
        btnModeSmart.setOnClickListener { setHomeMode(ConfigGen.MODE_RULE) }
        btnModeGlobal.setOnClickListener { setHomeMode(ConfigGen.MODE_GLOBAL) }
        btnModeDirect.setOnClickListener { setHomeMode(ConfigGen.MODE_DIRECT) }
        // 底部导航：首页/节点/规则切屏；设置直接进“更多”（设置都在那页）
        findViewById<View>(R.id.nav_home).setOnClickListener { showTab(TAB_HOME) }
        findViewById<View>(R.id.nav_nodes).setOnClickListener { showTab(TAB_NODES) }
        findViewById<View>(R.id.nav_rules).setOnClickListener { showTab(TAB_RULES) }
        findViewById<View>(R.id.nav_settings).setOnClickListener {
            startActivity(Intent(this@MainActivity, MoreActivity::class.java))
        }
        // 规则页“管理规则”进“更多”里的分流规则区
        findViewById<View>(R.id.btn_rules_manage).setOnClickListener {
            startActivity(Intent(this@MainActivity, MoreActivity::class.java))
        }
        llSwitch = findViewById(R.id.ll_switch)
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

        // Skylark 主页初始态：首页屏 + 当前模式的三段选中态 + 服务器卡片。
        // “更多”里的功能（流量、出口、诊断、订阅、按应用、断网保护）
        // 改走底部导航的“设置”进，标题栏不再放“更多”按钮。
        showTab(TAB_HOME)
        updateModeSegment()
        updateServerCard()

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

        // ---- 自动更新设置（v2.5.0：下拉走深色条目，跟订阅菜单同色） ----
        val spAdapter = ArrayAdapter(
            this,
            R.layout.spinner_item_dark, SubUpdateScheduler.INTERVAL_LABELS
        )
        spAdapter.setDropDownViewResource(R.layout.spinner_item_dark)
        spInterval.adapter = spAdapter
        val intervalHours = prefs.getInt("auto_interval_hours", 24)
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
                // v2.8.0：切到新节点后探一次出口（待测队列里的也顺带探了）。
                if (exitProbePending.remove(item.name)) saveExitProbeCache()
                probeCurrentNodeExit(item.name, false)
                if (MiniVpnService.running) {
                    // v2.3.4：不断流切换优先——控制器 PUT 改 PROXY 组选择，
                    // 核心不重启、已建立的连接不断；切失败再回落到重启。
                    switchNodeSeamless(item.name)
                }
            }

        // 长按节点弹操作菜单：测速 / 收藏 / 复制链接 / 删除
        // （原来长按只切收藏；删除暂未实现——节点来自订阅，更新后会回来）
        lvNodes.onItemLongClickListener =
            AdapterView.OnItemLongClickListener { _, _, pos, _ ->
                val item = adapter.getItemAt(pos)
                if (item.isAuto) return@OnItemLongClickListener true
                val isFav = (prefs.getStringSet("fav_nodes", null) ?: emptySet())
                    .contains(item.name)
                val options = arrayOf(
                    "测速",
                    if (isFav) "取消收藏" else "收藏",
                    "复制链接",
                    "测出口",
                    "删除"
                )
                SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
                    .setTitle(item.name)
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> testSingleNode(item)
                            1 -> toggleFavoriteNode(item)
                            2 -> copyNodeLink(item)
                            3 -> probeNodeExitManual(item.name)
                            4 -> toast("删除节点暂未实现：节点来自订阅，更新后会回来")
                        }
                    }
                    .setNegativeButton("取消", null)
                    )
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
        // v2.8.0：读故障转移事件与出口探针缓存（prefs 里各一份 JSON）。
        failoverLog = AutoFailover.FailoverLog.fromJson(
            prefs.getString("failover_events", null)
        )
        exitProbeCache = NodeExitProbe.Cache.fromJson(
            prefs.getString("node_exit_cache", null)
        )
        exitProbePending = prefs.getStringSet("node_exit_pending", null)
            ?.toHashSet() ?: HashSet()
        // v2.9.0：读节点池；旧探针缓存（键是节点名）按池改键成 ID。
        nodePool = NodePool.Pool.fromJson(prefs.getString("node_pool_v1", null))
        exitProbeCache.rekey(nodePool.allNameToIdMap())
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
        // 三段切换跟着同步（“更多”里改了模式，回来首页也要对上）
        updateModeSegment()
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
        if (requestCode == REQ_RULES_IMPORT) {
            // 规则文件导入：读文本、逐行校验导入（坏行跳过并提示数量）。
            if (resultCode == RESULT_OK && data?.data != null) {
                try {
                    val text = contentResolver.openInputStream(data.data!!)?.use {
                        it.readBytes().toString(Charsets.UTF_8)
                    } ?: ""
                    if (text.isBlank()) toast("这个文件是空的")
                    else importRulesText(text)
                } catch (e: Exception) {
                    toast("读文件失败：" + e.message)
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
                // v2.7.2：订阅 URL 也能吃纯节点 URI 列表 / sing-box /
                // Surge（parseSubscriptionDownload 里先 YAML、抛错再回落；
                // 失败抛回原错、不写文件）。yaml 是可存盘的文本。
                val sub = LinkConvert.parseSubscriptionDownload(dl.body)
                val yaml = sub.yaml
                val result = sub.result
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
        // 2.7.1：订阅解析 + 列表准备改走后台线程，不再堵主线程启动。
        // 读盘解析（SubStore.loadProxies）在后台做，applyProxies
        // （动界面）回主线程。启动瞬间列表先空着，读完再填——
        // 启动前 updateServerCard 已按空订阅画过，1 秒轮询会再刷。
        Thread {
            try {
                // 聚合开时读全部订阅去重后的节点，否则只读当前订阅
                val ps = SubStore.loadProxies(prefs, filesDir)
                if (ps.isNotEmpty()) {
                    runOnUiThread { applyProxies(ps) }
                }
            } catch (ignored: Exception) {
                // 本地订阅坏了，等用户重新导入
            }
        }.start()
    }

    private fun applyProxies(ps: List<Map<String, Any?>>) {
        proxies = ArrayList(ps)
        // v2.9.0：节点池刷新（认改名、记消失；收藏与测速记录修回新名）。
        refreshNodePool(ps)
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
        // 2.7.1：可用率一次读盘批量算（原来每节点读一次文件）。
        val availMap = NodeStability.availabilityMap(
            filesDir, System.currentTimeMillis()
        )
        for (n in names) {
            val item = NodeAdapter.NodeItem(n, false)
            item.proto = typeByName[n] ?: ""
            item.subtitle = SubDisplay.nodeSubtitle(n)
            item.stabilityText = NodeStability.text(availMap[n])
            allNodeItems.add(item)
        }
        // v2.7.2：名字查表（updateServerCard 每秒用；同名节点只留第一个）。
        proxyByName = HashMap<String, Map<String, Any?>>().also { m ->
            for (proxy in proxies) {
                val name = proxy["name"]?.toString() ?: continue
                if (!m.containsKey(name)) m[name] = proxy
            }
        }
        nodeItemByName = HashMap<String, NodeAdapter.NodeItem>().also { m ->
            for (item in allNodeItems) {
                if (!m.containsKey(item.name)) m[item.name] = item
            }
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
        // v2.8.0：逐节点出口探针结果（缓存里的国家 · 运营商）刷到行上。
        // v2.9.0：缓存的键是节点 ID，按名字取时先过池解析 ID。
        for (item in nodes) {
            if (item.isAuto) continue
            val r = exitFor(item.name)
            item.exitText = if (r?.ok == true) r.displayText() else null
        }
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
        adapter.setAll(fav, nodeItems, selPos, ineligibleNodeNames())
    }

    /**
     * 只刷新一行（测速逐个出结果时用）：找到该节点当前在列表里的位置，
     * 如果那行正在屏幕上，直接重绑那一行，不动其他行、不重排。
     * 原来每出一个结果都调 refreshNodeList() 全量重建 + 排序 + 3 次
     * notify，10 个节点就是 10 次全列表重绑，行还会在测速中途上下跳。
     * 测速结束后的 refreshNodeList() 仍会做最终排序与隐藏不通节点。
     */
    private fun refreshNodeRow(item: NodeAdapter.NodeItem) {
        val pos = nodeItems.indexOf(item)
        if (pos < 0) return
        val first = lvNodes.firstVisiblePosition
        val row = lvNodes.getChildAt(pos - first) ?: return
        adapter.getView(pos, row, lvNodes)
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
            if (sortByDelay) R.drawable.btn_primary else R.drawable.btn_secondary_dark
        )
        btnSort.setTextColor(
            if (sortByDelay) resources.getColor(R.color.white)
            else resources.getColor(R.color.skylark_text)
        )
    }

    // ---- 自动更新：启动时到点就拉一次 ----

    private fun maybeUpdateOnStart() {
        if (!prefs.getBoolean("auto_on_start", false)) return
        val hours = prefs.getInt("auto_interval_hours", 24)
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
                // v2.7.1：启动检查失败也要明说原因，不许悄悄没反应
                // （以前 error 和 latest 都走 else -> Unit，用户分不清
                // “已是最新”还是“检查失败”；latest 仍静默，只报失败）。
                if (r.status == "error") {
                    toast(AppUpdate.checkResultText(r.status, r.tag, r.error))
                    return@runOnUiThread
                }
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
                div.setBackgroundColor(resources.getColor(R.color.skylark_divider))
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
                    if (isCurrent) R.color.brand_blue else R.color.skylark_text_muted
                )
            )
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
            tvName.setTextColor(resources.getColor(R.color.skylark_text))
            texts.addView(tvName)
            val info = SubDisplay.parseUserInfo(SubStore.userinfo(prefs, i))
            val tvSub = TextView(this)
            tvSub.text = SubDisplay.buildSubLine(
                SubStore.countProxies(filesDir, i), info,
                SubStore.lastModified(filesDir, i), now
            )
            tvSub.textSize = 12f
            tvSub.setTextColor(resources.getColor(R.color.skylark_text_muted))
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
            tvEmpty.setTextColor(resources.getColor(R.color.skylark_text_secondary))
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
                // v2.7.2：内层变量叫 parsed，别再叫 sub——外层 sub 是
                // 订阅记录（.name/.url），遮蔽后 clearToday 找不到字段。
                val parsed = LinkConvert.parseSubscriptionDownload(dl.body)
                val result = parsed.result
                SubStore.saveAt(prefs, filesDir, index, parsed.yaml)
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
                val sub = LinkConvert.parseSubscriptionDownload(dl.body)
                val result = sub.result
                val idx = SubStore.add(prefs, filesDir, name, url, sub.yaml)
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

    /**
     * 长按菜单：只测这一个节点（复用 runDelayTest 里单节点的测法
     * measureNode；全量测速跑着时不重复测）。
     */
    private fun testSingleNode(item: NodeAdapter.NodeItem) {
        val mode = DelayTester.parseMode(prefs.getString(DelayTester.PREF_DELAY_MODE, null))
        if (mode != DelayTester.Mode.TCP && mode != DelayTester.Mode.ICMP && !MiniVpnService.running) {
            toast("先启动代理再测速（TCP / ICMP 测速不用开代理，在“更多”里切测速方式）")
            return
        }
        if (delayTestRunning) {
            toast("正在测速…")
            return
        }
        delayTestRunning = true
        toast("正在测速：" + item.name)
        NetGuard.record(filesDir, "测延迟", "127.0.0.1:9090", "本机接口")
        Thread {
            val testUrl = DelayTester.resolveTestUrl(
                prefs.getString(DelayTester.PREF_DELAY_URL_PRESET, null),
                prefs.getString(DelayTester.PREF_DELAY_URL_CUSTOM, null)
            )
            val measured = try {
                measureNode(item, mode, testUrl)
            } catch (e: Exception) {
                null
            }
            delayTestRunning = false
            runOnUiThread {
                if (measured == null) {
                    toast("测速失败")
                    return@runOnUiThread
                }
                item.setDelayResult(measured.first, measured.second, measured.third)
                refreshNodeRow(item)
                updateServerCard()
            }
        }.start()
    }

    /** 长按菜单：收藏 / 取消收藏（原来长按直接干的就是这件事，逻辑原样）。 */
    private fun toggleFavoriteNode(item: NodeAdapter.NodeItem) {
        val fav = prefs.getStringSet("fav_nodes", null) ?: emptySet()
        val updated = FavoriteNodes.toggle(fav, item.name)
        prefs.edit().putStringSet("fav_nodes", updated).apply()
        toast(
            if (updated.contains(item.name)) "已收藏：" + item.name
            else "已取消收藏：" + item.name
        )
        refreshNodeList()
    }

    /** 长按菜单：复制节点分享链接（SyncShare.nodeShareUri；Hy2/TUIC 等暂不支持）。 */
    private fun copyNodeLink(item: NodeAdapter.NodeItem) {
        val map = proxies.firstOrNull { it["name"]?.toString() == item.name }
        val uri = SyncShare.nodeShareUri(map)
        if (uri.isNullOrEmpty()) {
            toast("这个协议暂不支持分享链接")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("JCGo 节点", uri))
        toast("节点链接已复制")
    }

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
                            // 只刷这一行：原来调 refreshNodeList() 全量重建 +
                            // 排序 + 3 次 notify，每出一个结果就全列表重绑一次。
                            refreshNodeRow(item)
                        }
                    } catch (ignored: Exception) {
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await()
            pool.shutdown()
            // 稳定性记录（v2.7.2）：一次读文件、一次写文件批量记。
            // 原来每节点 record() 一次都是全文件读 + 全文件写，N 个
            // 节点就是 2N 次全文件重写；可用率也在后台线程一次算好。
            val nowMs = System.currentTimeMillis()
            val stabilityResults = ArrayList<Pair<String, Boolean>>(allNodeItems.size)
            val archiveResults = ArrayList<Pair<String, Int>>(allNodeItems.size)
            for (i in 1 until allNodeItems.size) {
                val item = allNodeItems[i]
                stabilityResults.add(item.name to ((item.delayMs ?: -1) >= 0))
                // v2.3.4：测速结果持久化 30 天（测一次留档，不用反复测）
                archiveResults.add(item.name to (item.delayMs ?: -1).toInt())
            }
            NodeStability.recordAll(filesDir, stabilityResults, nowMs)
            DelayArchive.recordAll(filesDir, archiveResults, nowMs)
            val availMap = NodeStability.availabilityMap(filesDir, nowMs)
            // 游戏加速用：把这次测到的延迟存下来（“更多”里读；节点名里可能有 =，解析时按最后一个 = 切）
            prefs.edit().putString(
                "node_delays",
                allNodeItems.filter { !it.isAuto && it.delayMs != null }
                    .joinToString("\n") { it.name + "=" + it.delayMs }
            ).apply()
            delayTestRunning = false
            runOnUiThread {
                // 可用率已在后台线程一次算好（availMap）；主线程只查表，
                // 不再逐节点读盘（原来每节点一次全文件读，主线程 275ms 级）。
                for (item in allNodeItems) {
                    if (!item.isAuto) {
                        item.stabilityText = NodeStability.textFromMap(availMap, item.name)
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

    /** 生成当前配置（v2.3.4 追加：网站规则 + 自建规则 + 链式代理 + 当前节点 DNS；v2.5.0 追加规则集订阅；v2.6.0 追加健康检查容差/lazy 与 IPv6 策略；v2.9.0 追加拼装分组；v3.0 追加 MitM 接线）。 */
    private fun buildConfigWithAll(): String {
        val mitm = MitmRuntime.get()
        val mitmOn = mitm != null && mitm.isEnabled() && mitm.isInstalledConfirmed()
        return ConfigGen.buildConfigWithGroups(
            proxies, mode, ensureGeoData(), adBlock, perAppRules(),
            loadCustomGroups(), loadCustomDns(),
            loadSiteRules(), loadCustomRules(), loadChainOverrides(), loadActiveDns(),
            loadRuleSetProviders(), loadRuleSetRules(),
            prefs.getInt("health_tolerance", 50),
            prefs.getBoolean("health_lazy", true),
            prefs.getInt("ipv6_mode", 0),
            loadComposedGroups(),
            mitmOn,
            if (mitmOn) mitm.mitmHostnames() else emptyList()
        )
    }

    /** 按网站选节点：从 prefs（site_rules）读。 */
    private fun loadSiteRules(): List<SmartGroups.SiteRule> {
        return SmartGroups.parseSiteRules(prefs.getString(SmartGroups.PREF_SITE_RULES, null))
    }

    /**
     * 自建规则：结构化条目（custom_rules_v2）为主，老格式 custom_rules
     * （连接记录、游戏直连等入口写的）自动合进来；启用且合法的才进配置。
     */
    private fun loadCustomRules(): List<String> {
        return UserRules.toConfigLines(loadUserRules())
    }

    /** 读全部自建规则条目（含停用的，界面显示用）。 */
    private fun loadUserRules(): List<UserRules.Entry> {
        return UserRules.load(
            prefs.getString(UserRules.PREF_V2, null),
            prefs.getString(ConnRuleBuilder.PREF_CUSTOM_RULES, null)
        )
    }

    /** 保存自建规则条目：v2 JSON 与老格式文本两边一起写（删掉的不复活）。 */
    private fun saveUserRules(entries: List<UserRules.Entry>) {
        prefs.edit()
            .putString(UserRules.PREF_V2, UserRules.toStored(entries))
            .putString(ConnRuleBuilder.PREF_CUSTOM_RULES, UserRules.toLegacyText(entries))
            .apply()
    }

    /** 读全部规则集订阅。 */
    private fun loadRuleSetSubs(): List<RuleSetSubs.Sub> {
        return RuleSetSubs.load(prefs.getString(RuleSetSubs.PREF_SUBS, null))
    }

    /** 保存规则集订阅。 */
    private fun saveRuleSetSubs(subs: List<RuleSetSubs.Sub>) {
        prefs.edit().putString(RuleSetSubs.PREF_SUBS, RuleSetSubs.toStored(subs)).apply()
    }

    /** 启用的规则集订阅转成 rule-providers 条目（写配置用）。 */
    private fun loadRuleSetProviders(): List<Map<String, Any?>> {
        return RuleSetSubs.toProviderMaps(loadRuleSetSubs())
    }

    /** 启用的规则集订阅转成 RULE-SET 规则行（写配置用）。 */
    private fun loadRuleSetRules(): List<String> {
        return RuleSetSubs.toRuleLines(loadRuleSetSubs())
    }

    /**
     * 规则变了就生效：config.apply 不是热重载（CoreRpc 里只校验、
     * 写明“下次启动核心时生效”），所以在跑就重写配置 + restartProxy，
     * 没在跑就只保存，下次开启时生效。
     */
    /** v2.7.5 配置守卫：校验候选配置、备份旧配置；校验不过返回 null（已提示）。 */
    private fun buildValidatedConfig(): String? {
        val candidate = try {
            buildConfigWithAll()
        } catch (e: Exception) {
            toast("生成配置失败：" + e.message)
            return null
        }
        // v2.8.0 配置管道：全局步骤 → 当前订阅步骤；应用后再校验，
        // 校验不过整份不应用（走守卫回滚），管道本身不绕过任何校验。
        val pipelined = try {
            val steps = ConfigPipeline.fromJson(prefs.getString("config_pipeline", null))
            val subName = currentSubName()
            ConfigPipeline.applyToYaml(
                candidate,
                ConfigPipeline.stepsFor(steps, ConfigPipeline.LEVEL_GLOBAL),
                if (subName == null) emptyList()
                else ConfigPipeline.stepsFor(steps, ConfigPipeline.subLevel(subName))
            )
        } catch (e: Exception) {
            toast("配置管道应用失败，未应用：" + e.message)
            return null
        }
        val err = ConfigGuard.validateYaml(pipelined)
        if (err != null) {
            toast("新配置校验失败，未应用：" + err)
            return null
        }
        return pipelined
    }

    /** 当前订阅的名字（没有订阅返回 null；管道的单订阅级别用）。 */
    private fun currentSubName(): String? {
        val subs = SubStore.list(prefs)
        val cur = SubStore.currentIndex(prefs)
        return subs.getOrNull(cur)?.name
    }

    /** v2.8.0：存故障转移事件记录。 */
    private fun saveFailoverLog() {
        prefs.edit().putString("failover_events", failoverLog.toJson()).apply()
    }

    /** v2.8.0：存出口探针缓存与待测队列。 */
    private fun saveExitProbeCache() {
        prefs.edit()
            .putString("node_exit_cache", exitProbeCache.toJson())
            .putStringSet("node_exit_pending", exitProbePending)
            .apply()
    }

    /**
     * v2.9.0：按节点名取探针结果。缓存的键是节点 ID：先按池里的
     * ID 查，找不到再按显示名扫（旧缓存改键前、或池里还没该节点时）。
     */
    private fun exitFor(name: String): NodeExitProbe.ProbeResult? {
        val id = nodePool.idForName(currentSubKey(), name)
        if (id != null) exitProbeCache.get(id)?.let { return it }
        return exitProbeCache.getByName(name)
    }

    /** v2.9.0：存节点池（拼装分组由 MoreActivity 直接写 prefs，不在这里存）。 */
    private fun saveNodePool() {
        prefs.edit().putString("node_pool_v1", nodePool.toJson()).apply()
    }

    /** v2.9.0：当前订阅的池键（聚合开时为 "aggregate"，否则当前订阅 URL；没有订阅为 "local"）。 */
    private fun currentSubKey(): String {
        if (SubStore.isAggregate(prefs)) return "aggregate"
        val subs = SubStore.list(prefs)
        val cur = SubStore.currentIndex(prefs)
        val url = subs.getOrNull(cur)?.url ?: ""
        return if (url.isEmpty()) NodePool.LOCAL_SUB_KEY else url
    }

    /**
     * v2.9.0：节点列表每次更新后刷新节点池：新节点进池、改名认回来、
     * 消失的记下来；收藏按改名修回新名，测速存档里的旧名也改成新名，
     * 探针缓存按池改键成 ID。拼装分组成员若有消失的，下次生成配置时
     * 自动丢掉（buildConfigWithAll 里过滤）。
     */
    private fun refreshNodePool(ps: List<Map<String, Any?>>) {
        val subKey = currentSubKey()
        val report = nodePool.refresh(subKey, ps, System.currentTimeMillis())
        if (report.renamed.isNotEmpty()) {
            val fav = prefs.getStringSet("fav_nodes", null)
            if (fav != null && fav.isNotEmpty()) {
                val fixed = HashSet<String>()
                var changed = false
                for (n in fav) {
                    val nn = report.renamed[n]
                    if (nn != null) {
                        fixed.add(nn)
                        changed = true
                    } else fixed.add(n)
                }
                if (changed) prefs.edit().putStringSet("fav_nodes", fixed).apply()
            }
            DelayArchive.rename(filesDir, report.renamed)
        }
        exitProbeCache.rekey(nodePool.allNameToIdMap())
        saveNodePool()
    }

    /**
     * v2.9.0：拼装分组解析成配置里的 proxy-groups 条目（成员按池里
     * 当前名字，丢掉已不在的）。分组现读 prefs（MoreActivity 也会改，
     * 内存里那份可能旧了）。
     */
    private fun loadComposedGroups(): List<Map<String, Any?>> {
        val allNames = SubParser.names(proxies)
        val groups = NodePool.groupsFromJson(prefs.getString("composed_groups_v1", null))
        val out = ArrayList<Map<String, Any?>>()
        for (g in groups) {
            val (names, _) = g.resolveMembers(nodePool, allNames)
            if (names.isEmpty()) continue
            out.add(g.toGroupMap(names))
        }
        return out
    }

    /** v2.7.5：上次守卫重起待健康检查（见 applyRulesChange）。 */
    private var pendingConfigGuard = false

    /** v2.7.5：回滚重起时用恢复好的旧文件，不重写配置（否则回滚被覆盖）。 */
    private var skipNextConfigWrite = false

    private fun applyRulesChange(note: String) {
        updateRulesView()
        if (!MiniVpnService.running) {
            toast(note + "，下次开启代理时生效")
            return
        }
        // v2.7.5 配置守卫：先校验候选配置，校验不过不重启；
        // 重启后 20 秒做健康检查（控制器可达），不健康就恢复旧配置再重启一次。
        if (buildValidatedConfig() == null) return
        pendingConfigGuard = true
        restartProxy()
        handler.postDelayed({ checkConfigGuardHealth() }, 20000)
        toast(note + "，正在重启代理生效")
    }

    /** 守卫健康检查：跑起来但控制器还连不上，说明新配置有问题，回滚旧配置。 */
    private fun checkConfigGuardHealth() {
        if (!pendingConfigGuard) return
        pendingConfigGuard = false
        if (!MiniVpnService.running) return // 用户关了或启动失败，不动
        val healthy = try {
            DelayTester.isControllerReachable(ConfigGen.CONTROLLER_PORT, 2000)
        } catch (e: Exception) {
            false
        }
        if (healthy) {
            ConfigGuard.discardBackup(filesDir)
            return
        }
        if (ConfigGuard.restoreBackup(filesDir)) {
            skipNextConfigWrite = true
            restartProxy()
            toast("新配置应用后核心无响应，已恢复旧配置")
        }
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
            // v2.7.5：网络测试页钉规则后回来应用（规则已写进 prefs）
            "com.jcclash.APPLY_PINNED_RULE" -> {
                applyRulesChange(intent.getStringExtra("note") ?: "规则已添加")
            }
            // v2.8.0：切备通知上的“撤销切备”按钮。
            FailoverNotifier.ACTION_REVERT_FAILOVER -> {
                revertFailover()
            }
        }
    }

    /** MCP 服务：开了就在本机 127.0.0.1 上监听（默认关闭）。 */
    private fun startMcpIfEnabled() {
        stopMcp()
        if (!prefs.getBoolean(McpServer.PREF_ENABLED, false)) return
        val port = McpServer.clampPort(prefs.getInt(McpServer.PREF_PORT, McpServer.DEFAULT_PORT))
        // v2.8.0 静态 token 鉴权：开了但还没 token 就生成一个存起来。
        val tokenEnabled = prefs.getBoolean(McpServer.PREF_TOKEN_ENABLED, false)
        var token = prefs.getString(McpServer.PREF_TOKEN, null) ?: ""
        if (tokenEnabled && token.isEmpty()) {
            token = McpServer.generateToken()
            prefs.edit().putString(McpServer.PREF_TOKEN, token).apply()
        }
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
                return connectionsListJson()
            }

            override fun connectionsListJson(): String {
                return try {
                    val conns = com.jcclash.core.MihomoCore.connections()
                    val sb = StringBuilder("[")
                    for ((i, c) in conns.withIndex()) {
                        if (i > 0) sb.append(",")
                        sb.append("{\"id\":").append(ConfigGen.jsonQuote(c.id))
                            .append(",\"host\":").append(ConfigGen.jsonQuote(c.host))
                            .append(",\"rule\":").append(ConfigGen.jsonQuote(c.rule))
                            .append(",\"node\":").append(ConfigGen.jsonQuote(c.node))
                            .append(",\"upload\":").append(c.upload)
                            .append(",\"download\":").append(c.download)
                            .append("}")
                    }
                    sb.append("]").toString()
                } catch (e: Exception) {
                    "[]"
                }
            }

            override fun rulesJson(): String {
                val entries = loadUserRules()
                val sb = StringBuilder("[")
                for ((i, e) in entries.withIndex()) {
                    if (i > 0) sb.append(",")
                    sb.append("{\"type\":").append(ConfigGen.jsonQuote(e.type))
                        .append(",\"value\":").append(ConfigGen.jsonQuote(e.value))
                        .append(",\"target\":").append(ConfigGen.jsonQuote(e.target))
                        .append(",\"enabled\":").append(e.enabled)
                        .append("}")
                }
                return sb.append("]").toString()
            }

            override fun logsJson(): String {
                return try {
                    val logs = com.jcclash.core.CoreFactory.activeCore().logs(50, "")
                    val sb = StringBuilder("[")
                    for ((i, l) in logs.withIndex()) {
                        if (i > 0) sb.append(",")
                        sb.append("{\"t\":").append(l.atMs)
                            .append(",\"level\":").append(ConfigGen.jsonQuote(l.level))
                            .append(",\"message\":").append(ConfigGen.jsonQuote(l.message))
                            .append("}")
                    }
                    sb.append("]").toString()
                } catch (e: Exception) {
                    "[]"
                }
            }

            override fun speedTestJson(node: String): String {
                if (!MiniVpnService.running) {
                    return "{\"ok\":false,\"error\":\"代理未开启，先启动代理再测速\"}"
                }
                return try {
                    // MCP 侧 socket 超时 5 秒，测速超时放 4 秒，别把连接拖断。
                    val r = com.jcclash.core.MihomoCore.testDelayDetailed(node, "https://www.gstatic.com/generate_204", 4000)
                    "{\"ok\":" + r.ok() + ",\"node\":" + ConfigGen.jsonQuote(node) +
                        ",\"ms\":" + r.ms +
                        ",\"method\":" + ConfigGen.jsonQuote(DelayTester.methodLabel(r.method)) +
                        ",\"reason\":" + ConfigGen.jsonQuote(if (r.ok()) "" else DelayTester.reasonText(r.reason)) + "}"
                } catch (e: Exception) {
                    "{\"ok\":false,\"error\":" + ConfigGen.jsonQuote(e.message ?: "测速失败") + "}"
                }
            }

            override fun explainRuleJson(domain: String): String {
                val d = NetTest.normalizeDomain(domain) ?: return "{\"ok\":false,\"error\":\"域名格式不对\"}"
                // 先看自建规则（优先级最高的那批），再看默认分流。
                for (e in loadUserRules()) {
                    if (!e.enabled) continue
                    val hit = when (e.type) {
                        "DOMAIN-SUFFIX" -> d == e.value.lowercase() || d.endsWith("." + e.value.lowercase())
                        "DOMAIN" -> d == e.value.lowercase()
                        "DOMAIN-KEYWORD" -> d.contains(e.value.lowercase())
                        else -> false
                    }
                    if (hit) {
                        return "{\"ok\":true,\"domain\":" + ConfigGen.jsonQuote(d) +
                            ",\"rule\":" + ConfigGen.jsonQuote(e.type + "," + e.value) +
                            ",\"target\":" + ConfigGen.jsonQuote(e.target) + "}"
                    }
                }
                val mode = RoutingRules.normalizeMode(prefs.getString("mode", null))
                val target = when (mode) {
                    ConfigGen.MODE_GLOBAL -> "PROXY"
                    ConfigGen.MODE_DIRECT -> "DIRECT"
                    else -> "PROXY（懒人规则：国内直连、国外走代理）"
                }
                return "{\"ok\":true,\"domain\":" + ConfigGen.jsonQuote(d) +
                    ",\"rule\":" + ConfigGen.jsonQuote("默认分流") +
                    ",\"target\":" + ConfigGen.jsonQuote(target) + "}"
            }

            override fun trafficJson(): String {
                val now = System.currentTimeMillis()
                val today = TrafficStats.today(filesDir, now)
                val month = TrafficStats.month(filesDir, now)
                return "{\"today_up\":" + today[0] + ",\"today_down\":" + today[1] +
                    ",\"month_up\":" + month[0] + ",\"month_down\":" + month[1] + "}"
            }

            override fun subscriptionsJson(): String {
                val subs = SubStore.list(prefs)
                val cur = SubStore.currentIndex(prefs)
                val sb = StringBuilder("[")
                for ((i, sub) in subs.withIndex()) {
                    if (i > 0) sb.append(",")
                    // 只给名字与是否当前订阅：订阅 URL 是敏感信息，不出回环。
                    sb.append("{\"name\":").append(ConfigGen.jsonQuote(sub.name))
                        .append(",\"current\":").append(i == cur)
                        .append("}")
                }
                return sb.append("]").toString()
            }

            override fun failoverEventsJson(): String {
                return "{\"events\":" + failoverLog.toJson() + "}"
            }

            override fun addRule(type: String, value: String, action: String): Boolean {
                val t = type.trim().uppercase()
                val v = value.trim()
                val a = action.trim().uppercase()
                if (t.isEmpty() || v.isEmpty() || a.isEmpty()) return false
                if (t != "DOMAIN" && t != "DOMAIN-SUFFIX" && t != "DOMAIN-KEYWORD" &&
                    t != "IP-CIDR" && t != "GEOIP"
                ) return false
                val entries = ArrayList(loadUserRules())
                entries.add(UserRules.Entry(t, v, a, true, System.currentTimeMillis()))
                saveUserRules(entries)
                // MCP 跑在 socket 线程：界面与重启走主线程。
                runOnUiThread { applyRulesChange("规则已添加") }
                return true
            }

            override fun closeConnection(id: String): Boolean {
                // 安卓核心接口没有关单条连接的调用：如实返回 false，不编成功。
                return false
            }

            override fun switchMode(mode: String): Boolean {
                val norm = RoutingRules.normalizeMode(mode)
                if (norm == RoutingRules.normalizeMode(prefs.getString("mode", null))) return true
                prefs.edit().putString("mode", norm).apply()
                runOnUiThread { applyRulesChange("已切换到" + norm + "模式") }
                return true
            }

            override fun switchSubscription(name: String): Boolean {
                val subs = SubStore.list(prefs)
                val idx = subs.indexOfFirst { it.name == name }
                if (idx < 0) return false
                runOnUiThread { switchSub(idx) }
                return true
            }

            override fun revertFailover(): Boolean {
                val original = prefs.getString("failover_original", null)
                    ?: failoverTracker.originalNode
                    ?: return false
                if (original.isEmpty() || original == selectedNode) return false
                runOnUiThread { revertFailover() }
                return true
            }

            override fun switchNode(name: String): Boolean {
                if (!SubParser.names(proxies).contains(name) &&
                    name != ConfigGen.AUTO_GROUP_NAME
                ) return false
                selectedNode = name
                prefs.edit().putString("selected_node", name).apply()
                recordRecentNode(name)
                probeCurrentNodeExit(name, false)
                return if (MiniVpnService.running) {
                    switchNodeViaCore(name)
                } else {
                    true
                }
            }
        }, tokenEnabled, token)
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

    /** 测速完检查当前节点：v2.8.0 双目标双轮确认才切备。 */
    private fun checkFailoverAfterDelayTest() {
        val sel = selectedNode ?: return
        if (sel == ConfigGen.AUTO_GROUP_NAME) return
        val item = allNodeItems.firstOrNull { it.name == sel } ?: return
        val ok = (item.delayMs ?: -1) >= 0
        if (ok) {
            // 常规测速通了：失败轮数清零。
            failoverTracker.recordRound(true, true, System.currentTimeMillis())
            return
        }
        // 常规测速不通：后台跑一轮双目标确认探针（Google + Cloudflare
        // generate_204），两个都失败才记一轮失败；连续两轮失败才触发
        // 切备（单目标抖动不误切）。探针在后台线程跑，不卡界面。
        Thread {
            val round = probeDualTargets(sel)
            val trigger = failoverTracker.recordRound(
                round.googleOk, round.cloudflareOk, System.currentTimeMillis()
            )
            if (trigger) runOnUiThread { tryFailover(sel) }
        }.apply { isDaemon = true }.start()
    }

    /**
     * v2.8.0 双目标探针：经核心分别拉 Google 与 Cloudflare 的
     * generate_204。控制器连不上返回 null（核心的问题，不算节点挂）。
     */
    private fun probeDualTargets(node: String): AutoFailover.ProbeRound {
        fun probe(url: String): Boolean? {
            return try {
                val r = com.jcclash.core.MihomoCore.testDelayDetailed(node, url, 8000)
                if (r.reason == DelayTester.FailReason.CONTROLLER_UNREACHABLE) null
                else r.ok()
            } catch (e: Exception) {
                null
            }
        }
        return AutoFailover.ProbeRound(
            probe(AutoFailover.PROBE_URL_GOOGLE),
            probe(AutoFailover.PROBE_URL_CLOUDFLARE)
        )
    }

    /**
     * 切备：挑下一个能用的节点，切过去、发通知；没得切就不动。
     * 被切走的手动节点记下来（failover_original），等它恢复了也
     * 不自动切回去（免得来回跳），用户自己再选。
     */
    private fun tryFailover(fromNode: String) {
        // 用户中途手动换节点了就不再切（别把新选的节点切走）。
        if (selectedNode != fromNode) {
            failoverTracker.reset()
            return
        }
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
        // v2.8.0：切备成功记一笔（启动 10 分钟冷却窗口），事件记下来可撤销。
        failoverTracker.noteSwitch(System.currentTimeMillis())
        failoverLog.record(
            AutoFailover.FailoverEvent(
                System.currentTimeMillis(), fromNode, next,
                "双目标双轮确认失败", false, false
            )
        )
        saveFailoverLog()
        selectedNode = next
        prefs.edit()
            .putString("selected_node", next)
            .putString("failover_original", fromNode)
            .apply()
        FailoverNotifier.notifyWithRevert(this, fromNode, next)
        if (MiniVpnService.running) restartProxy()
        refreshNodeList()
        // v2.8.0 切换后验证：10 秒后探新节点双目标，都不通就自动回滚原节点。
        val verifyFrom = fromNode
        val verifyTo = next
        handler.postDelayed({ verifyFailoverSwitch(verifyFrom, verifyTo) }, 10000)
    }

    /** v2.8.0：切备后验证新节点真通，不通自动回滚到原节点。 */
    private fun verifyFailoverSwitch(fromNode: String, toNode: String) {
        if (selectedNode != toNode) return // 用户又手动换了，不验证
        if (!MiniVpnService.running) return
        Thread {
            val round = probeDualTargets(toNode)
            if (!AutoFailover.newNodeDead(round.googleOk, round.cloudflareOk)) return@Thread
            runOnUiThread {
                if (selectedNode != toNode) return@runOnUiThread
                failoverLog.markLatestRolledBack()
                saveFailoverLog()
                selectedNode = fromNode
                prefs.edit()
                    .putString("selected_node", fromNode)
                    .remove("failover_original")
                    .apply()
                failoverTracker.clearOriginal()
                FailoverNotifier.notifyRollback(this, fromNode, toNode)
                if (MiniVpnService.running) restartProxy()
                refreshNodeList()
                toast("新节点验证不通，已切回“$fromNode”")
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * v2.8.0：撤销上次故障转移（切回被切走的原节点）。
     * 通知上的“撤销切备”按钮与 MCP revert_failover 工具都走这里。
     */
    private fun revertFailover(): Boolean {
        val original = prefs.getString("failover_original", null)
            ?: failoverTracker.originalNode
            ?: return false
        if (original.isEmpty() || original == selectedNode) return false
        if (original != ConfigGen.AUTO_GROUP_NAME &&
            !SubParser.names(proxies).contains(original)
        ) return false
        failoverLog.markLatestReverted()
        saveFailoverLog()
        failoverTracker.clearOriginal()
        selectedNode = original
        prefs.edit()
            .putString("selected_node", original)
            .remove("failover_original")
            .apply()
        recordRecentNode(original)
        if (MiniVpnService.running) switchNodeSeamless(original)
        refreshNodeList()
        toast("已切回原节点“$original”")
        return true
    }

    /**
     * v2.9.0：探当前节点的出口归属（经本机混合端口查 ip-api，
     * 见 NodeExitProbe），结果进缓存、节点列表里显示。
     * 只在代理在跑时探；1 小时内探过直接用缓存（手动触发也一样）。
     * 缓存的键是节点 ID（改名后还认得出同一节点）。
     */
    private fun probeCurrentNodeExit(node: String, manual: Boolean) {
        if (!MiniVpnService.running) {
            if (manual) toast("代理未开启，先启动代理再测出口")
            return
        }
        if (node == ConfigGen.AUTO_GROUP_NAME) return
        val now = System.currentTimeMillis()
        val last = exitFor(node)?.probedAtMs ?: 0L
        if (now - last < NodeExitProbe.CACHE_TTL_MS) {
            // 缓存期内：直接把缓存刷到列表上，不重复探。
            nodeItemByName[node]?.let {
                val r = exitFor(node)
                it.exitText = if (r?.ok == true) r.displayText() else null
            }
            refreshNodeList()
            return
        }
        val proxy = proxies.firstOrNull { it["name"]?.toString() == node }
        val nodeId = proxy?.let { NodePool.idFor(it) }
            ?: nodePool.idForName(currentSubKey(), node) ?: node
        Thread {
            val r = NodeExitProbe.probeCurrent(nodeId, node, System.currentTimeMillis()) {
                ExitInfo.fetchMulti("127.0.0.1", 7890, 8000)
            }
            exitProbeCache.put(r)
            saveExitProbeCache()
            runOnUiThread {
                nodeItemByName[node]?.let {
                    it.exitText = if (r.ok) r.displayText() else null
                }
                refreshNodeList()
                if (manual) {
                    toast(if (r.ok) "出口：" + r.displayText() else "出口测不到")
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * v2.8.0：手动“测出口”（节点长按菜单）。
     * 当前节点立即重测；非当前节点没有独立出口通道，加入待测队列，
     * 下次切过去时自动测（不编数字、不拿别的节点的出口冒充）。
     */
    private fun probeNodeExitManual(node: String) {
        if (node == selectedNode) {
            probeCurrentNodeExit(node, true)
            return
        }
        val cached = exitFor(node)
        if (cached != null &&
            System.currentTimeMillis() - cached.probedAtMs < NodeExitProbe.CACHE_TTL_MS
        ) {
            toast("出口（1 小时内测过）：" + cached.displayText())
            return
        }
        exitProbePending.add(node)
        saveExitProbeCache()
        toast("已加入待测：切到“$node”时自动测出口")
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
    /**
     * 延迟重起的防抖动：restartProxy 可能被连续调多次（换节点、改规则、
     * 订阅更新等都调它），原来每次调用都往 handler 里排一个 800ms 后
     * 的重起，短时间内调 5 次就排 5 次重起，TUN 反复建/拆、核心反复
     * 起/停，网络栈被折腾到不稳，是手机重启的另一个候选。
     * 现在只留一个待执行的重起：新调用先取消旧的再排，800ms 内不管
     * 调多少次，最终只重起一次。
     */
    private val restartProxyRunnable = Runnable {
        if (MiniVpnService.lifecycle.isUserStopGenerationCurrent(restartProxyGen)) {
            startVpnService()
        }
    }

    /** 上面那个 Runnable 用的代数（每次排重起时刷新）。 */
    private var restartProxyGen: Int = 0

    private fun restartProxy() {
        restartProxyGen = MiniVpnService.lifecycle.currentUserStopGeneration()
        stopService(Intent(this, MiniVpnService::class.java))
        handler.removeCallbacks(restartProxyRunnable)
        handler.postDelayed(restartProxyRunnable, 800)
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
        tvStatus.text = getString(R.string.skylark_status_off)
        tvStatus.setTextColor(resources.getColor(R.color.skylark_text))
        tvStatus.setTypeface(null, android.graphics.Typeface.BOLD)
        if (connectedSinceMs != 0L) {
            connectedSinceMs = 0L
            prefs.edit().remove("connected_since_ms").apply()
        }
        tvConnectTime.text = "00:00:00"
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
        // v2.7.5 配置守卫：先校验候选配置，校验不过不写盘、不启动。
        val candidate = buildValidatedConfig() ?: return
        try {
            saveFile("config.yaml", candidate)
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
        // v2.7.5 配置守卫：先校验候选配置、备份旧配置；校验不过不写盘、不重启。
        // 回滚重起（skipNextConfigWrite）时用恢复好的旧文件，不重写。
        if (proxies.isNotEmpty() && selectedNode != null) {
            if (skipNextConfigWrite) {
                skipNextConfigWrite = false
            } else {
                val candidate = buildValidatedConfig() ?: return
                ConfigGuard.backupConfig(filesDir)
                try {
                    saveFile("config.yaml", candidate)
                } catch (e: Exception) {
                    ConfigGuard.restoreBackup(filesDir)
                    toast("生成配置失败，已恢复旧配置：" + e.message)
                    return
                }
            }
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
        val now = System.currentTimeMillis()
        if (running) {
            lastStatusText = setTextIfChanged(tvStatus, lastStatusText, getString(R.string.skylark_status_on))
            tvStatus.setTextColor(resources.getColor(R.color.skylark_text))
            tvStatus.setTypeface(null, android.graphics.Typeface.BOLD)
            // 连接计时：第一次发现已在跑就从现在开始记，存 prefs，杀进程重进也接着计时。
            if (connectedSinceMs == 0L) {
                connectedSinceMs = now
                prefs.edit().putLong("connected_since_ms", now).apply()
            }
            lastConnectTimeText = setTextIfChanged(tvConnectTime, lastConnectTimeText, formatElapsed(now - connectedSinceMs))
        } else {
            if (MiniVpnService.lastError != null) {
                lastStatusText = setTextIfChanged(tvStatus, lastStatusText, "状态：启动失败：" + MiniVpnService.lastError)
                tvStatus.setTextColor(resources.getColor(R.color.red_warn))
            } else {
                lastStatusText = setTextIfChanged(tvStatus, lastStatusText, getString(R.string.skylark_status_off))
                tvStatus.setTextColor(resources.getColor(R.color.skylark_text))
            }
            tvStatus.setTypeface(null, android.graphics.Typeface.BOLD)
            if (connectedSinceMs != 0L) {
                connectedSinceMs = 0L
                prefs.edit().remove("connected_since_ms").apply()
            }
            lastConnectTimeText = setTextIfChanged(tvConnectTime, lastConnectTimeText, "00:00:00")
        }
        // 开关背景：状态真变了播过渡动画（点关那下已经播过的不重复播）；
        // 定期刷新只直接设背景。动画只是视觉效果，代理本身早已开/关。
        if (stateChanged && switchAnimArmed && !optimisticOff) {
            if (running) playSwitchOnAnimation() else playSwitchOffAnimation()
        } else {
            setSwitchBackground(running)
        }
        // 服务器卡片（当前节点名 + 协议）+ 上传/下载卡片（实时速度 + 今日累计）
        updateServerCard()
        val t = TrafficStats.today(filesDir, now)
        lastUploadTodayText = setTextIfChanged(
            tvUploadToday, lastUploadTodayText,
            getString(R.string.skylark_today_prefix) + " " + TrafficStats.formatBytes(t[0])
        )
        lastDownloadTodayText = setTextIfChanged(
            tvDownloadToday, lastDownloadTodayText,
            getString(R.string.skylark_today_prefix) + " " + TrafficStats.formatBytes(t[1])
        )
        if (running && MihomoCore.isLoaded()) {
            try {
                val o = JSONObject(MihomoCore.trafficJson())
                lastUploadSpeedText = setTextIfChanged(tvUploadSpeed, lastUploadSpeedText, fmtSpeed(o.optLong("up")))
                lastDownloadSpeedText = setTextIfChanged(tvDownloadSpeed, lastDownloadSpeedText, fmtSpeed(o.optLong("down")))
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
            lastUploadSpeedText = setTextIfChanged(tvUploadSpeed, lastUploadSpeedText, "0 B/s")
            lastDownloadSpeedText = setTextIfChanged(tvDownloadSpeed, lastDownloadSpeedText, "0 B/s")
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

    // ---- Skylark 主页：切屏 / 模式 / 服务器卡片 / 连接计时 ----

    /** 底部导航切屏：首页 / 节点 / 规则；设置不切屏，直接进“更多”。 */
    private fun showTab(tab: Int) {
        currentTab = tab
        llHomeView.visibility = if (tab == TAB_HOME) View.VISIBLE else View.GONE
        llNodesView.visibility = if (tab == TAB_NODES) View.VISIBLE else View.GONE
        llRulesView.visibility = if (tab == TAB_RULES) View.VISIBLE else View.GONE
        if (tab == TAB_RULES) updateRulesView()
        updateNavSelection()
    }

    /** 底部导航选中态：选中项图标套 pill 底 + 白字粗体，其余灰字。 */
    private fun updateNavSelection() {
        setNavItem(ivNavHome, tvNavHome, currentTab == TAB_HOME)
        setNavItem(ivNavNodes, tvNavNodes, currentTab == TAB_NODES)
        setNavItem(ivNavRules, tvNavRules, currentTab == TAB_RULES)
        // 设置直接进“更多”，不占选中态
        setNavItem(ivNavSettings, tvNavSettings, false)
    }

    private fun setNavItem(iv: ImageView, tv: TextView, selected: Boolean) {
        iv.setBackgroundResource(
            if (selected) R.drawable.skylark_nav_pill else 0
        )
        val tint = resources.getColor(
            if (selected) R.color.skylark_text else R.color.skylark_text_muted
        )
        iv.setColorFilter(tint)
        tv.setTextColor(tint)
        tv.setTypeface(null, if (selected) android.graphics.Typeface.BOLD
            else android.graphics.Typeface.NORMAL)
    }

    /** 模式三段选中态 + 一句话说明（跟着当前 mode 走）。 */
    private fun updateModeSegment() {
        val m = RoutingRules.normalizeMode(mode)
        setSegState(btnModeSmart, m == ConfigGen.MODE_RULE, R.drawable.skylark_seg_left_on, R.drawable.skylark_seg_left_off, R.string.skylark_mode_smart)
        setSegState(btnModeGlobal, m == ConfigGen.MODE_GLOBAL, R.drawable.skylark_seg_mid_on, R.drawable.skylark_seg_mid_off, R.string.skylark_mode_global)
        setSegState(btnModeDirect, m == ConfigGen.MODE_DIRECT, R.drawable.skylark_seg_right_on, R.drawable.skylark_seg_right_off, R.string.skylark_mode_direct)
        tvModeDesc.text = when (m) {
            ConfigGen.MODE_GLOBAL -> getString(R.string.skylark_mode_desc_global)
            ConfigGen.MODE_DIRECT -> getString(R.string.skylark_mode_desc_direct)
            else -> getString(R.string.skylark_mode_desc_smart)
        }
    }

    private fun setSegState(
        tv: TextView, selected: Boolean, onRes: Int, offRes: Int, labelRes: Int
    ) {
        tv.text = if (selected) "✓ " + getString(labelRes) else getString(labelRes)
        tv.setTextColor(resources.getColor(
            if (selected) R.color.skylark_text else R.color.skylark_text_secondary
        ))
        tv.setBackgroundResource(if (selected) onRes else offRes)
    }

    /**
     * 首页三段切换模式：写 prefs + 改字段 + 刷三段 UI；
     * 在跑就重起代理应用新模式（startVpnService 会按当前 mode 重写配置），
     * 没在跑就只保存，下次开启时生效。
     */
    private fun setHomeMode(newMode: String) {
        val norm = RoutingRules.normalizeMode(newMode)
        if (norm == RoutingRules.normalizeMode(mode)) {
            updateModeSegment()
            return
        }
        mode = norm
        prefs.edit().putString("mode", norm).apply()
        updateModeSegment()
        updateRulesView()
        toast(when (norm) {
            ConfigGen.MODE_GLOBAL -> getString(R.string.skylark_mode_toast_global)
            ConfigGen.MODE_DIRECT -> getString(R.string.skylark_mode_toast_direct)
            else -> getString(R.string.skylark_mode_toast_smart)
        })
        if (MiniVpnService.lifecycle.isAlive()) restartProxy()
    }

    /**
     * 服务器卡片：当前节点名 + 协议 + 国旗 + 延迟
     * （自动选择显示“自动（按延迟最快）”，不挂国旗、不显示延迟）。
     * 延迟取自测速结果：没测过留空、不写假数；<150ms 绿、<300ms 黄、以上红。
     * 测速结果每出一个就调一次 updateServerCard（定时刷新里），延迟进
     * 去重 key，变了才重画。
     */
    private fun updateServerCard() {
        val name = selectedNode ?: ConfigGen.AUTO_GROUP_NAME
        val proto = if (name == ConfigGen.AUTO_GROUP_NAME) {
            getString(R.string.skylark_server_auto)
        } else {
            val map = proxyByName[name]
            if (map != null) ProtocolFilter.labelFor(ProtocolFilter.typeOf(map)) else ""
        }
        val flag = if (name == ConfigGen.AUTO_GROUP_NAME) "" else RegionUtil.flagFor(name)
        val delayMs = if (name == ConfigGen.AUTO_GROUP_NAME) null
        else nodeItemByName[name]?.delayMs
        val delayText = when {
            delayMs == null -> ""
            delayMs < 0 -> "不通"
            else -> delayMs.toString() + "ms"
        }
        val key = "$name|$proto|$flag|$delayText"
        if (key == lastServerCardText) return
        lastServerCardText = key
        tvServerName.text = name
        tvServerProto.text = proto
        tvServerProto.visibility = if (proto.isEmpty()) View.GONE else View.VISIBLE
        if (flag.isEmpty()) {
            tvServerFlag.visibility = View.GONE
        } else {
            tvServerFlag.text = flag
            tvServerFlag.visibility = View.VISIBLE
        }
        if (delayMs == null) {
            tvServerDelay.visibility = View.GONE
        } else {
            tvServerDelay.text = delayText
            tvServerDelay.setTextColor(
                resources.getColor(
                    when {
                        delayMs < 0 -> R.color.red_warn
                        delayMs < 150 -> R.color.green_on
                        delayMs < 300 -> R.color.amber_mid
                        else -> R.color.red_warn
                    }
                )
            )
            tvServerDelay.visibility = View.VISIBLE
        }
    }

    /** 规则页：当前模式 + 说明 + 广告拦截状态 + 自建规则列表 + 规则集订阅。 */
    private fun updateRulesView() {
        tvRulesMode.text = RoutingRules.label(mode)
        tvRulesDesc.text = RoutingRules.describe(mode)
        tvRulesAdblock.text = getString(
            if (adBlock) R.string.skylark_rules_adblock_on
            else R.string.skylark_rules_adblock_off
        )
        if (::llUserRules.isInitialized) {
            refreshRuleFormSpinners()
            refreshUserRulesList()
            refreshRuleSetList()
        }
    }

    // ---- v2.5.0 规则页：自建规则（结构化条目）+ 规则集订阅 ----

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 策略选项：代理 / 直连 / 拒绝 + 具体节点名（沿用连接记录的做法）。 */
    private fun ruleTargetOptions(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        out.add("走代理" to "PROXY")
        out.add("直连" to "DIRECT")
        out.add("拒绝" to "REJECT")
        for (n in SubParser.names(proxies)) out.add("走「$n」" to n)
        return out
    }

    /** 添加表单的两个下拉：类型（中文名 + 英文类型）与策略。 */
    private fun refreshRuleFormSpinners() {
        val typeLabels = UserRules.FORM_TYPES.map {
            UserRules.typeLabel(it) + " (" + it + ")"
        }
        val prevType = spRuleType.selectedItemPosition.coerceIn(0, typeLabels.size - 1)
        spRuleType.adapter = ArrayAdapter(
            this, R.layout.spinner_item_dark, typeLabels
        )
        spRuleType.setSelection(prevType)
        spRuleType.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, pos: Int, id: Long
            ) {
                etRuleValue.hint = UserRules.valueHint(
                    UserRules.FORM_TYPES.getOrNull(pos) ?: "DOMAIN-SUFFIX"
                )
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        val targets = ruleTargetOptions()
        val targetAdapter = ArrayAdapter(
            this, R.layout.spinner_item_dark,
            targets.map { it.first }
        )
        spRuleTarget.adapter = targetAdapter
        spRuleTarget.tag = targets
        spRuleSetTarget.adapter = ArrayAdapter(
            this, R.layout.spinner_item_dark,
            targets.map { it.first }
        )
        spRuleSetTarget.tag = targets
        val type = UserRules.FORM_TYPES.getOrNull(spRuleType.selectedItemPosition)
            ?: "DOMAIN-SUFFIX"
        etRuleValue.hint = UserRules.valueHint(type)
    }

    /** 自建规则列表：每条一行（类型 + 匹配值 + 策略，开关、上移/下移、删除）。 */
    private fun refreshUserRulesList() {
        val entries = loadUserRules()
        tvUserRulesCount.text = "共 " + entries.size + " 条" +
            if (entries.isEmpty()) "" else "（排在最前面，优先级最高）"
        llUserRules.removeAllViews()
        if (entries.isEmpty()) {
            val tv = TextView(this)
            tv.text = "还没有自建规则，在下面加一条，或点导入粘贴规则文本"
            tv.textSize = 13f
            tv.setTextColor(resources.getColor(R.color.skylark_text_secondary))
            tv.setPadding(dp(4), dp(10), dp(4), dp(10))
            llUserRules.addView(tv)
            return
        }
        for ((index, e) in entries.withIndex()) {
            llUserRules.addView(buildUserRuleRow(e, index, entries.size))
        }
    }

    private fun buildUserRuleRow(
        e: UserRules.Entry, index: Int, total: Int
    ): android.widget.LinearLayout {
        val row = android.widget.LinearLayout(this)
        row.orientation = android.widget.LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.setBackgroundResource(R.drawable.skylark_card)
        row.setPadding(dp(12), dp(10), dp(12), dp(10))
        val lp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(6)
        row.layoutParams = lp

        val texts = android.widget.LinearLayout(this)
        texts.orientation = android.widget.LinearLayout.VERTICAL
        texts.layoutParams = android.widget.LinearLayout.LayoutParams(
            0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        )
        val tvTitle = TextView(this)
        tvTitle.text = UserRules.typeLabel(e.type) + "  " + e.value.ifEmpty { "（兜底）" }
        tvTitle.textSize = 14f
        tvTitle.setTypeface(null, android.graphics.Typeface.BOLD)
        tvTitle.setTextColor(resources.getColor(R.color.skylark_text))
        tvTitle.setSingleLine(true)
        tvTitle.ellipsize = android.text.TextUtils.TruncateAt.END
        texts.addView(tvTitle)
        val tvSub = TextView(this)
        val err = UserRules.validate(e)
        tvSub.text = if (err != null) "规则有问题：$err"
        else UserRules.targetLabel(e.target) + if (e.enabled) "" else " · 已停用"
        tvSub.textSize = 12f
        tvSub.setTextColor(resources.getColor(
            if (err != null) R.color.red_warn else R.color.skylark_text_secondary
        ))
        texts.addView(tvSub)
        row.addView(texts)

        val cb = CheckBox(this)
        cb.isChecked = e.enabled
        cb.setOnCheckedChangeListener { _, checked ->
            val cur = loadUserRules().toMutableList()
            if (index >= cur.size) return@setOnCheckedChangeListener
            cur[index] = cur[index].withEnabled(checked)
            saveUserRules(cur)
            applyRulesChange(if (checked) "规则已启用" else "规则已停用")
        }
        row.addView(cb)
        row.addView(ruleRowButton("↑", index > 0) {
            moveUserRule(index, -1)
        })
        row.addView(ruleRowButton("↓", index < total - 1) {
            moveUserRule(index, 1)
        })
        row.addView(ruleRowButton("✕", true) {
            val cur = loadUserRules().toMutableList()
            if (index >= cur.size) return@ruleRowButton
            cur.removeAt(index)
            saveUserRules(cur)
            applyRulesChange("规则已删除")
        })
        return row
    }

    private fun ruleRowButton(
        label: String, enabled: Boolean, onClick: () -> Unit
    ): TextView {
        val tv = TextView(this)
        tv.text = label
        tv.textSize = 16f
        tv.setTypeface(null, android.graphics.Typeface.BOLD)
        tv.setTextColor(resources.getColor(
            if (enabled) R.color.skylark_blue_light else R.color.skylark_text_muted
        ))
        tv.setPadding(dp(8), dp(6), dp(8), dp(6))
        if (enabled) tv.setOnClickListener { onClick() }
        return tv
    }

    private fun moveUserRule(index: Int, delta: Int) {
        val cur = loadUserRules().toMutableList()
        val to = index + delta
        if (index < 0 || index >= cur.size || to < 0 || to >= cur.size) return
        val e = cur.removeAt(index)
        cur.add(to, e)
        saveUserRules(cur)
        applyRulesChange("规则顺序已调")
    }

    /** 添加表单：类型下拉 + 匹配值 + 策略，校验不过不让进配置、只提示。 */
    private fun addUserRuleFromForm() {
        val type = UserRules.FORM_TYPES.getOrNull(spRuleType.selectedItemPosition)
            ?: "DOMAIN-SUFFIX"
        val value = etRuleValue.text.toString().trim()
        @Suppress("UNCHECKED_CAST")
        val targets = spRuleTarget.tag as? List<Pair<String, String>>
            ?: ruleTargetOptions()
        val target = targets.getOrNull(spRuleTarget.selectedItemPosition)?.second
            ?: "PROXY"
        val entry = UserRules.Entry(type, value, target, true, 0L)
        val err = UserRules.validate(entry)
        if (err != null) {
            toast(err)
            return
        }
        val cur = loadUserRules().toMutableList()
        if (cur.any { it.toConfigLine() == entry.toConfigLine() }) {
            toast("这条规则已经有了")
            return
        }
        cur.add(entry)
        saveUserRules(UserRules.assignIds(cur))
        etRuleValue.setText("")
        applyRulesChange("规则已添加")
    }

    /** 规则集订阅列表：每条显示名字 + 地址 + 更新时间 + 手动更新/删除。 */
    private fun refreshRuleSetList() {
        val subs = loadRuleSetSubs()
        tvRuleSetsCount.text = "共 " + subs.size + " 条" +
            if (subs.isEmpty()) "" else "（每天自动重拉一次）"
        llRuleSets.removeAllViews()
        if (subs.isEmpty()) {
            val tv = TextView(this)
            tv.text = "还没有订阅规则集，点“常用订阅”挑一个，或粘贴规则列表地址添加"
            tv.textSize = 13f
            tv.setTextColor(resources.getColor(R.color.skylark_text_secondary))
            tv.setPadding(dp(4), dp(10), dp(4), dp(10))
            llRuleSets.addView(tv)
            return
        }
        for (s in subs) {
            llRuleSets.addView(buildRuleSetRow(s))
        }
    }

    private fun buildRuleSetRow(s: RuleSetSubs.Sub): android.widget.LinearLayout {
        val row = android.widget.LinearLayout(this)
        row.orientation = android.widget.LinearLayout.HORIZONTAL
        row.gravity = android.view.Gravity.CENTER_VERTICAL
        row.setBackgroundResource(R.drawable.skylark_card)
        row.setPadding(dp(12), dp(10), dp(12), dp(10))
        val lp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.topMargin = dp(6)
        row.layoutParams = lp

        val texts = android.widget.LinearLayout(this)
        texts.orientation = android.widget.LinearLayout.VERTICAL
        texts.layoutParams = android.widget.LinearLayout.LayoutParams(
            0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        )
        val tvName = TextView(this)
        tvName.text = s.name + " · " + UserRules.targetLabel(s.target) +
            if (s.enabled) "" else " · 已停用"
        tvName.textSize = 14f
        tvName.setTypeface(null, android.graphics.Typeface.BOLD)
        tvName.setTextColor(resources.getColor(R.color.skylark_text))
        tvName.setSingleLine(true)
        tvName.ellipsize = android.text.TextUtils.TruncateAt.END
        texts.addView(tvName)
        val tvUrl = TextView(this)
        tvUrl.text = s.url
        tvUrl.textSize = 12f
        tvUrl.setTextColor(resources.getColor(R.color.skylark_text_secondary))
        tvUrl.setSingleLine(true)
        tvUrl.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        texts.addView(tvUrl)
        val tvTime = TextView(this)
        tvTime.text = if (s.updatedAtMs <= 0) "还没更新过" else "已更新 " +
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(s.updatedAtMs)) +
            if (s.ruleCount > 0) " · " + s.ruleCount + " 条" else ""
        tvTime.textSize = 12f
        tvTime.setTextColor(resources.getColor(R.color.skylark_text_muted))
        texts.addView(tvTime)
        row.addView(texts)

        val tvUpdate = TextView(this)
        tvUpdate.text = "更新"
        tvUpdate.textSize = 13f
        tvUpdate.setTypeface(null, android.graphics.Typeface.BOLD)
        tvUpdate.setTextColor(resources.getColor(R.color.skylark_blue_light))
        tvUpdate.setPadding(dp(8), dp(6), dp(8), dp(6))
        tvUpdate.setOnClickListener { updateRuleSet(s) }
        row.addView(tvUpdate)
        val tvDel = TextView(this)
        tvDel.text = "✕"
        tvDel.textSize = 16f
        tvDel.setTypeface(null, android.graphics.Typeface.BOLD)
        tvDel.setTextColor(resources.getColor(R.color.skylark_text_muted))
        tvDel.setPadding(dp(8), dp(6), dp(4), dp(6))
        tvDel.setOnClickListener {
            saveRuleSetSubs(loadRuleSetSubs().filter { it.name != s.name })
            try {
                File(filesDir, s.cachePath()).delete()
            } catch (ignored: Exception) {
            }
            applyRulesChange("规则集订阅已删除")
        }
        row.addView(tvDel)
        return row
    }

    /** 常用订阅：内置 4 个 Loyalsoldier 列表，点一个就下载验证后订阅。 */
    private fun showRuleSetPresetDialog() {
        val presets = RuleSetSubs.presets()
        val labels = presets.map {
            it.name + "（" + UserRules.targetLabel(it.target) + "）\n" + it.url
        }.toTypedArray()
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("常用规则集订阅")
            .setItems(labels) { _, which ->
                val p = presets[which]
                addRuleSetByUrl(p.url, p.target, p.name, p.behavior)
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 按 URL 添加：先下载验证内容（条数>0 才认），失败报错、不写订阅。 */
    private fun addRuleSetFromForm() {
        val url = etRuleSetUrl.text.toString().trim()
        if (url.isEmpty()) {
            toast("先粘贴规则列表的地址")
            return
        }
        @Suppress("UNCHECKED_CAST")
        val targets = spRuleSetTarget.tag as? List<Pair<String, String>>
        val target = targets?.getOrNull(spRuleSetTarget.selectedItemPosition)?.second
            ?: "PROXY"
        val nameHint = url.substringAfterLast('/').substringBefore('.')
            .ifEmpty { "rules" }
        addRuleSetByUrl(url, target, nameHint, "domain")
    }

    private fun addRuleSetByUrl(
        url: String, target: String, nameHint: String, fallbackBehavior: String
    ) {
        if (loadRuleSetSubs().any { it.url == url }) {
            toast("这个地址已经订阅过了")
            return
        }
        toast("正在下载规则列表…")
        Thread {
            val text = RuleSetSubs.fetchText(url)
            if (text == null) {
                runOnUiThread { toast("下载失败：打不开这个地址，检查链接/网络后重试（旧订阅不受影响）") }
                return@Thread
            }
            val analysis = RuleSetSubs.analyze(text)
            if (analysis.valid <= 0 || analysis.behavior == null) {
                runOnUiThread { toast("下载到的内容里没有可用规则（跳过 " + analysis.skipped + " 行），没订阅") }
                return@Thread
            }
            val behavior = analysis.behavior ?: fallbackBehavior
            var name = RuleSetSubs.sanitizeName(nameHint)
            val existing = loadRuleSetSubs().map { it.name }.toHashSet()
            var n = 2
            while (existing.contains(name)) {
                name = RuleSetSubs.sanitizeName(nameHint) + "-" + n
                n++
            }
            val sub = RuleSetSubs.Sub(
                name, url, behavior, target, true,
                System.currentTimeMillis(), analysis.valid
            )
            try {
                val f = File(filesDir, sub.cachePath())
                f.parentFile?.mkdirs()
                f.writeText(text, Charsets.UTF_8)
            } catch (e: Exception) {
                runOnUiThread { toast("缓存写不进去：" + e.message) }
                return@Thread
            }
            val updated = loadRuleSetSubs() + sub
            saveRuleSetSubs(updated)
            runOnUiThread {
                etRuleSetUrl.setText("")
                applyRulesChange("规则集已订阅（" + analysis.valid + " 条）")
            }
        }.start()
    }

    /** 手动更新一条订阅：下载失败报错、保留旧缓存；成功写缓存并立即生效。 */
    private fun updateRuleSet(sub: RuleSetSubs.Sub) {
        toast("正在更新「" + sub.name + "」…")
        Thread {
            val text = RuleSetSubs.fetchText(sub.url)
            if (text == null) {
                runOnUiThread { toast("「" + sub.name + "」更新失败：下载不到，旧缓存还留着") }
                return@Thread
            }
            val analysis = RuleSetSubs.analyze(text)
            if (analysis.valid <= 0) {
                runOnUiThread { toast("「" + sub.name + "」更新失败：内容里没有可用规则，旧缓存还留着") }
                return@Thread
            }
            try {
                val f = File(filesDir, sub.cachePath())
                f.parentFile?.mkdirs()
                f.writeText(text, Charsets.UTF_8)
            } catch (e: Exception) {
                runOnUiThread { toast("「" + sub.name + "」缓存写不进去：" + e.message) }
                return@Thread
            }
            val behavior = analysis.behavior ?: sub.behavior
            val fixed = RuleSetSubs.Sub(
                sub.name, sub.url, behavior, sub.target, sub.enabled,
                System.currentTimeMillis(), analysis.valid
            )
            saveRuleSetSubs(
                loadRuleSetSubs().map { if (it.name == sub.name) fixed else it }
            )
            runOnUiThread { applyRulesChange("「" + sub.name + "」已更新（" + analysis.valid + " 条）") }
        }.start()
    }

    /** 导入规则：粘贴文本（逐行校验，坏行跳过并提示数量），或从文件导入。 */
    private fun showImportRulesDialog() {
        val et = EditText(this)
        et.hint = "一行一条，如 DOMAIN-SUFFIX,example.com,DIRECT\n# 开头的行导入后是停用的"
        et.minLines = 6
        et.gravity = android.view.Gravity.TOP
        et.setTextColor(resources.getColor(R.color.skylark_text))
        et.setHintTextColor(resources.getColor(R.color.skylark_text_muted))
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("导入自建规则")
            .setView(et)
            .setPositiveButton("导入") { _, _ ->
                importRulesText(et.text.toString())
            }
            .setNeutralButton("从文件导入") { _, _ ->
                val i = Intent(Intent.ACTION_GET_CONTENT)
                i.type = "text/*"
                i.addCategory(Intent.CATEGORY_OPENABLE)
                try {
                    startActivityForResult(
                        Intent.createChooser(i, "选规则文件"), REQ_RULES_IMPORT
                    )
                } catch (e: Exception) {
                    toast("打不开文件选择：" + e.message)
                }
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun importRulesText(text: String) {
        val r = UserRules.importText(text, loadUserRules())
        if (r.added == 0 && r.skipped == 0) {
            toast("没有可导入的规则")
            return
        }
        saveUserRules(r.entries)
        val note = "已导入 " + r.added + " 条" +
            if (r.skipped > 0) "，跳过 " + r.skipped + " 行坏规则" else ""
        applyRulesChange(note)
    }

    /** 导出规则：文本可复制、可分享（停用的写成 # 开头的行）。 */
    private fun showExportRulesDialog() {
        val entries = loadUserRules()
        if (entries.isEmpty()) {
            toast("还没有自建规则可导出")
            return
        }
        val text = UserRules.exportText(entries)
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 13f
        tv.setTextColor(resources.getColor(R.color.skylark_text))
        tv.setPadding(dp(16), dp(12), dp(16), dp(12))
        val sv = ScrollView(this)
        sv.addView(tv)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("导出自建规则（" + entries.size + " 条）")
            .setView(sv)
            .setPositiveButton("复制") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("JCGo 规则", text))
                toast("规则已复制到剪贴板")
            }
            .setNeutralButton("分享") { _, _ ->
                val i = Intent(Intent.ACTION_SEND)
                i.type = "text/plain"
                i.putExtra(Intent.EXTRA_TEXT, text)
                try {
                    startActivity(Intent.createChooser(i, "分享规则"))
                } catch (e: Exception) {
                    toast("分享失败：" + e.message)
                }
            }
            .setNegativeButton("关闭", null)
            )
    }

    /** 连接计时：毫秒 → HH:MM:SS。 */
    private fun formatElapsed(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return String.format("%02d:%02d:%02d", h, m, sec)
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
        // Skylark 样式不分皮肤：开是亮蓝圆，关是深灰圆。
        llSwitch.setBackgroundResource(
            if (running) R.drawable.skylark_power_on
            else R.drawable.skylark_power_off
        )
    }

    /** 开的动画：颜色渐变变蓝 + 三圈光晕扩散 + 电源图标轻转 + 液态挤压。 */
    private fun playSwitchOnAnimation() {
        crossfadeSwitchBackground(
            R.drawable.skylark_power_off, R.drawable.skylark_power_on
        )
        playHaloRings(expand = true)
        wobblePowerIcon(-18f)
        SkinApplier.liquidSquash(llSwitch)
    }

    /** 关的动画：颜色渐变回灰 + 三圈光晕收回 + 电源图标轻转 + 液态挤压。 */
    private fun playSwitchOffAnimation() {
        crossfadeSwitchBackground(
            R.drawable.skylark_power_on, R.drawable.skylark_power_off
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
