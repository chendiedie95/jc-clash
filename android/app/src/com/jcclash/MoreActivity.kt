package com.jcclash

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * JC Clash 第二屏：流量统计、出口信息、一键诊断、我的订阅、
 * 按应用分流、断网保护。
 *
 * 主界面只留“订阅·选节点·开关”三件事，这些全放这里。
 * 全部本地运行：流量历史只存本机文件，出口与诊断只走代理查公开接口，
 * 不上传任何数据。
 * 由 MoreActivity.java 迁移而来：类名、包名、行为不变。
 */
class MoreActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var tvTrafficToday: TextView
    private lateinit var tvTrafficTodayOwn: TextView
    private lateinit var tvTrafficMonth: TextView
    private lateinit var tvTrafficMonthOwn: TextView
    private lateinit var tvTrafficAlert: TextView
    private lateinit var etCapGb: EditText
    private lateinit var etThreshold: EditText
    private lateinit var cbBoot: CheckBox
    private lateinit var cbAutoReconnect: CheckBox
    private lateinit var cbSched: CheckBox
    private lateinit var btnSchedOn: Button
    private lateinit var btnSchedOff: Button
    private lateinit var tvExit: TextView
    private lateinit var tvSubs: TextView
    private lateinit var tvSubInfo: TextView
    private lateinit var tvApps: TextView
    private lateinit var tvAppsNodes: TextView
    private lateinit var tvGameBoost: TextView
    private lateinit var tvDiag: TextView
    private lateinit var tvNetlog: TextView
    /** 联网记录列表（有记录时显示，没记录时藏起来、只留上面那行空提示）。 */
    private lateinit var lvNetlog: ListView
    private lateinit var netlogAdapter: NetlogAdapter
    private lateinit var tvNetWhitelist: TextView
    private lateinit var btnDiag: Button
    private lateinit var cbAggregate: CheckBox
    /** 版本号连点计数器：连点 5 下弹出隐藏开关（平时界面上没有任何入口）。 */
    private val versionTapCounter = HiddenFriendAlert.TapCounter()
    /** 配置备份导出：密码对话框里拼好的文件内容，存在这里等用户在系统选框里选好位置再写。 */
    private var pendingBackupJson: String? = null
    private val REQ_BACKUP_EXPORT = 101
    private val REQ_BACKUP_IMPORT = 102
    /** 分流规则（三档 + 广告拦截开关；选法在这里，默认懒人规则）。 */
    private lateinit var rgRouting: RadioGroup
    private lateinit var tvRoutingDesc: TextView
    private lateinit var cbAdBlock: CheckBox
    private lateinit var tvRoutingGeoHint: TextView
    // 2b 步骤③：核心选择（默认核心 / 自研核）
    private lateinit var rgCoreChoice: RadioGroup
    private lateinit var tvCoreChoiceDesc: TextView

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_more)

        prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
        // 2.7：更多页也统一成液态玻璃（底渐变 + 光斑 + 玻璃卡片，按档位）
        SkinApplier.applyMore(this, prefs, findViewById(android.R.id.content))
        tvTrafficToday = findViewById(R.id.tv_traffic_today)
        tvTrafficTodayOwn = findViewById(R.id.tv_traffic_today_own)
        tvTrafficMonth = findViewById(R.id.tv_traffic_month)
        tvTrafficMonthOwn = findViewById(R.id.tv_traffic_month_own)
        tvTrafficAlert = findViewById(R.id.tv_traffic_alert)
        etCapGb = findViewById(R.id.et_cap_gb)
        etThreshold = findViewById(R.id.et_threshold)
        cbBoot = findViewById(R.id.cb_boot)
        cbAutoReconnect = findViewById(R.id.cb_auto_reconnect)
        cbSched = findViewById(R.id.cb_sched)
        btnSchedOn = findViewById(R.id.btn_sched_on)
        btnSchedOff = findViewById(R.id.btn_sched_off)
        tvExit = findViewById(R.id.tv_exit)
        tvSubs = findViewById(R.id.tv_subs)
        tvSubInfo = findViewById(R.id.tv_sub_info)
        tvApps = findViewById(R.id.tv_apps)
        tvAppsNodes = findViewById(R.id.tv_apps_nodes)
        tvGameBoost = findViewById(R.id.tv_game_boost)
        tvDiag = findViewById(R.id.tv_diag)
        tvNetlog = findViewById(R.id.tv_netlog)
        lvNetlog = findViewById(R.id.lv_netlog)
        netlogAdapter = NetlogAdapter()
        lvNetlog.adapter = netlogAdapter
        // 点一行 → 弹详情 + 复制（整条记录 / 只复制地址）。
        lvNetlog.onItemClickListener =
            AdapterView.OnItemClickListener { _, _, pos, _ ->
                val e = netlogAdapter.getItem(pos) as? NetGuard.NetlogEntry
                    ?: return@OnItemClickListener
                showNetlogDetail(e)
            }
        tvNetWhitelist = findViewById(R.id.tv_net_whitelist)
        btnDiag = findViewById(R.id.btn_diag)
        cbAggregate = findViewById(R.id.cb_aggregate)

        // ---- 流量统计 ----
        refreshTraffic()
        loadTrafficAlertInputs()
        findViewById<View>(R.id.btn_traffic_refresh).setOnClickListener { refreshTraffic() }
        findViewById<View>(R.id.btn_traffic_alert_save).setOnClickListener { saveTrafficAlert() }
        findViewById<View>(R.id.btn_traffic_calendar).setOnClickListener {
            showTrafficCalendarDialog()
        }

        // ---- 出口信息 ----
        refreshExit()
        findViewById<View>(R.id.btn_exit_refresh).setOnClickListener { refreshExit() }

        // ---- 一键诊断 ----
        btnDiag.setOnClickListener { runDiagnosis() }

        // ---- 网络测试（v2.7.5）----
        findViewById<View>(R.id.btn_net_test).setOnClickListener {
            startActivity(Intent(this@MoreActivity, NetTestActivity::class.java))
        }

        // ---- 连接记录 ----
        findViewById<View>(R.id.btn_conns).setOnClickListener {
            startActivity(Intent(this@MoreActivity, ConnectionsActivity::class.java))
        }

        // ---- 抓包（MitM，v3.0）----
        findViewById<View>(R.id.btn_mitm).setOnClickListener {
            startActivity(Intent(this@MoreActivity, MitmActivity::class.java))
        }

        // ---- v2.3.4 新功能入口 ----
        findViewById<View>(R.id.btn_v234_weekly).setOnClickListener { showWeeklyReportDialog() }
        findViewById<View>(R.id.btn_v234_monthly).setOnClickListener { showMonthlyReportDialog() }
        findViewById<View>(R.id.btn_v234_diag).setOnClickListener { shareDiagBundle() }
        findViewById<View>(R.id.btn_v234_dns).setOnClickListener { showCustomDnsDialog() }
        findViewById<View>(R.id.btn_v234_groups).setOnClickListener { showProxyGroupsDialog() }
        findViewById<View>(R.id.btn_v290_nodepool).setOnClickListener { showNodePoolDialog() }
        findViewById<View>(R.id.btn_v234_speedtest).setOnClickListener { showAutoSpeedTestDialog() }
        findViewById<View>(R.id.btn_v234_skin).setOnClickListener { showSkinDialog() }
        findViewById<View>(R.id.btn_v234_glass).setOnClickListener { showLiquidGlassDialog() }

        // ---- v2.3.4 追加新功能入口 ----
        findViewById<View>(R.id.btn_plus_subqr).setOnClickListener { showSubQrDialog() }
        findViewById<View>(R.id.btn_plus_bandwidth).setOnClickListener { showBandwidthDialog() }
        findViewById<View>(R.id.btn_plus_perproxy).setOnClickListener { showPerProxyDnsDialog() }
        findViewById<View>(R.id.btn_tun_mtu).setOnClickListener { showTunMtuDialog() }
        findViewById<View>(R.id.btn_ipv6_mode).setOnClickListener { showIpv6ModeDialog() }
        findViewById<View>(R.id.btn_health_check).setOnClickListener { showHealthCheckDialog() }
        findViewById<View>(R.id.btn_plus_threshold).setOnClickListener { showThresholdDialog() }
        findViewById<View>(R.id.btn_plus_leak).setOnClickListener { showLeakDialog() }
        findViewById<View>(R.id.btn_plus_preset).setOnClickListener { showPresetDialog() }
        findViewById<View>(R.id.btn_plus_chain).setOnClickListener { showChainDialog() }
        findViewById<View>(R.id.btn_plus_ssid).setOnClickListener { showSsidDialog() }
        findViewById<View>(R.id.btn_plus_subdiff).setOnClickListener { showSubDiffDialog() }
        findViewById<View>(R.id.btn_plus_notes).setOnClickListener { showNodeNotesDialog() }
        findViewById<View>(R.id.btn_plus_game).setOnClickListener { showGameDirectDialog() }
        findViewById<View>(R.id.btn_plus_netinfo).setOnClickListener { showNetInfoDialog() }
        findViewById<View>(R.id.btn_plus_log).setOnClickListener { showLogDialog() }
        findViewById<View>(R.id.btn_plus_proxymode).setOnClickListener { showProxyModeDialog() }
        findViewById<View>(R.id.btn_advanced_tools).setOnClickListener { showAdvancedToolsDialog() }
        findViewById<View>(R.id.btn_plus_ruleupdate).setOnClickListener { checkRuleUpdateNow() }
        findViewById<View>(R.id.btn_plus_timeslots).setOnClickListener { showTimeSlotsDialog() }
        findViewById<View>(R.id.btn_plus_apptraffic).setOnClickListener { showAppTrafficDialog() }
        findViewById<View>(R.id.btn_plus_mem).setOnClickListener { showMemDialog() }
        findViewById<View>(R.id.btn_plus_bento).setOnClickListener {
            startActivity(Intent(this, BentoActivity::class.java))
        }
        findViewById<View>(R.id.btn_plus_nodemap).setOnClickListener {
            startActivity(Intent(this, NodeMapActivity::class.java))
        }
        findViewById<View>(R.id.btn_plus_globe).setOnClickListener {
            startActivity(Intent(this, GlobeActivity::class.java))
        }

        // ---- 版本号：连点 5 下弹出隐藏开关（平时界面上没有任何入口）----
        val tvVersion = findViewById<TextView>(R.id.tv_app_version)
        tvVersion.text = getString(R.string.version_format, appVersionName())
        tvVersion.setOnClickListener {
            if (versionTapCounter.tap(System.currentTimeMillis())) {
                showHiddenFriendAlertDialog()
            }
        }

        // ---- 检查软件更新（v2.7.1：手动检查，一定给明确结果）----
        // 启动时那次只在失败时 toast；这里点了一定有结果：
        // 最新 → 明确说已是最新版；有新版 → 弹窗问下不下；
        // 失败 → 明说原因。下载与安装走 AppUpdateRunner（验签 +
        // 系统安装器，和主页同一套，不弱化安全规则）。
        val btnAppCheckUpdate = findViewById<Button>(R.id.btn_app_check_update)
        val tvAppUpdateResult = findViewById<TextView>(R.id.tv_app_update_result)
        var checkingAppUpdate = false
        btnAppCheckUpdate.setOnClickListener {
            if (checkingAppUpdate) return@setOnClickListener
            checkingAppUpdate = true
            btnAppCheckUpdate.isEnabled = false
            tvAppUpdateResult.visibility = View.VISIBLE
            tvAppUpdateResult.text = "正在检查更新…"
            toast("正在检查更新…")
            AppUpdateRunner.check(this) { r ->
                runOnUiThread {
                    checkingAppUpdate = false
                    btnAppCheckUpdate.isEnabled = true
                    when (r.status) {
                        "latest" -> {
                            val text = AppUpdate.checkResultText(r.status, r.tag, r.error)
                            tvAppUpdateResult.text = text
                            toast(text)
                        }
                        "new" -> {
                            val tag = r.tag ?: return@runOnUiThread
                            tvAppUpdateResult.text =
                                AppUpdate.checkResultText(r.status, tag, null)
                            showAppUpdateAskDialog(tag, tvAppUpdateResult)
                        }
                        else -> {
                            val text = AppUpdate.checkResultText(r.status, r.tag, r.error)
                            tvAppUpdateResult.text = text
                            toast(text)
                        }
                    }
                }
            }
        }

        // ---- 我的订阅 ----
        refreshSubs()
        refreshSubInfo()
        findViewById<View>(R.id.btn_backup_export).setOnClickListener { showBackupExportDialog() }
        findViewById<View>(R.id.btn_backup_import).setOnClickListener { startBackupImport() }
        cbAggregate.isChecked = SubStore.isAggregate(prefs)
        cbAggregate.setOnCheckedChangeListener { _, isChecked ->
            SubStore.setAggregate(prefs, isChecked)
            toast(
                if (isChecked) "已开启聚合：节点列表拼所有订阅并去重"
                else "已关闭聚合：只显示当前订阅"
            )
            if (MiniVpnService.running) {
                stopProxyForSubChange()
            }
        }
        findViewById<View>(R.id.btn_sub_switch).setOnClickListener { showSwitchDialog() }
        findViewById<View>(R.id.btn_sub_add).setOnClickListener { showAddDialog() }
        findViewById<View>(R.id.btn_sub_delete).setOnClickListener { showDeleteDialog() }

        // ---- 分流规则（懒人规则 / 全局代理 / 全局直连 + 广告拦截开关）----
        // 选法只放这里，不摆主界面；默认懒人规则、广告拦截开；切了立刻生效。
        rgRouting = findViewById(R.id.rg_routing)
        tvRoutingDesc = findViewById(R.id.tv_routing_desc)
        cbAdBlock = findViewById(R.id.cb_ad_block)
        tvRoutingGeoHint = findViewById(R.id.tv_routing_geo_hint)
        refreshRoutingUi()
        rgRouting.setOnCheckedChangeListener { _, checkedId ->
            val newMode = when (checkedId) {
                R.id.rb_routing_global -> ConfigGen.MODE_GLOBAL
                R.id.rb_routing_direct -> ConfigGen.MODE_DIRECT
                else -> ConfigGen.MODE_RULE
            }
            if (newMode == RoutingRules.normalizeMode(prefs.getString("mode", null))) {
                return@setOnCheckedChangeListener
            }
            prefs.edit().putString("mode", newMode).apply()
            refreshRoutingUi()
            toast("已切换到" + RoutingRules.label(newMode))
            applyRuleChange()
        }
        cbAdBlock.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked == prefs.getBoolean(
                    RoutingRules.PREF_AD_BLOCK, RoutingRules.DEFAULT_AD_BLOCK
                )
            ) {
                return@setOnCheckedChangeListener
            }
            prefs.edit().putBoolean(RoutingRules.PREF_AD_BLOCK, isChecked).apply()
            toast(if (isChecked) "广告拦截已开" else "广告拦截已关")
            applyRuleChange()
        }

        // ---- 核心选择（2b 步骤③）：默认核心 / 自研核 ----
        // 只记选择、不接自研核（第 5 步按选择启动对应核心）。
        // 选自研核且当前节点不适用：只提示原因、不切换节点；
        // 提示写“仍用默认核心”，下次启动按回落规则走。
        rgCoreChoice = findViewById(R.id.rg_core_choice)
        tvCoreChoiceDesc = findViewById(R.id.tv_core_choice_desc)
        refreshCoreChoiceUi()
        rgCoreChoice.setOnCheckedChangeListener { _, checkedId ->
            val newChoice = if (checkedId == R.id.rb_core_jc) {
                CoreChoice.CHOICE_JC_CORE
            } else {
                CoreChoice.CHOICE_MIHOMO
            }
            if (newChoice == CoreChoice.parseChoice(
                    prefs.getString(CoreChoice.PREF_CORE_CHOICE, null)
                )
            ) {
                return@setOnCheckedChangeListener
            }
            prefs.edit().putString(CoreChoice.PREF_CORE_CHOICE, newChoice).apply()
            refreshCoreChoiceUi()
            if (newChoice == CoreChoice.CHOICE_JC_CORE) {
                val sel = prefs.getString("selected_node", null)
                val proxies = try {
                    SubStore.loadProxies(prefs, filesDir)
                } catch (e: Exception) {
                    emptyList()
                }
                val map = proxies.firstOrNull { it["name"]?.toString() == sel }
                if (map != null && !CoreChoice.isEligible(map)) {
                    toast(
                        "当前节点不支持自研核：" + CoreChoice.explainIneligible(map) +
                            "，仍用默认核心；选一个自研核支持的节点后自动切过去"
                    )
                } else {
                    toast("已选自研核")
                }
            } else {
                toast("已切回默认核心")
            }
        }

        // ---- 2.6：匿名使用统计（opt-in，默认关闭）----
        // 开关旁边已写明只上报的 5 个匿名场；打开后立即补发一次（每天一次）。
        val cbUsageStats = findViewById<CheckBox>(R.id.cb_usage_stats)
        val usageStore = UsageStats.SharedPrefsStore(prefs)
        cbUsageStats.isChecked = UsageStats.isEnabled(usageStore)
        cbUsageStats.setOnCheckedChangeListener { _, isChecked ->
            usageStore.putBoolean(UsageStats.PREF_ENABLED, isChecked)
            if (isChecked) {
                Thread { reportUsageStats() }.start()
            }
        }

        // ---- 游戏加速：切到当前延迟最低的节点 + 全局代理；再点恢复原节点和规则 ----
        refreshGameBoost()
        findViewById<View>(R.id.btn_game_boost).setOnClickListener { toggleGameBoost() }

        // ---- 测速方式 + 测速地址（默认自动：先试 HTTP，不通补 TCP）----
        val rgDelayMode = findViewById<RadioGroup>(R.id.rg_delay_mode)
        val rgDelayUrl = findViewById<RadioGroup>(R.id.rg_delay_url)
        val etDelayUrlCustom = findViewById<EditText>(R.id.et_delay_url_custom)
        fun refreshDelayUi() {
            val mode = DelayTester.parseMode(
                prefs.getString(DelayTester.PREF_DELAY_MODE, null)
            )
            val checkedMode = when (mode) {
                DelayTester.Mode.HTTP -> R.id.rb_delay_http
                DelayTester.Mode.TCP -> R.id.rb_delay_tcp
                DelayTester.Mode.ICMP -> R.id.rb_delay_icmp
                else -> R.id.rb_delay_auto
            }
            if (rgDelayMode.checkedRadioButtonId != checkedMode) {
                rgDelayMode.check(checkedMode)
            }
            val preset = prefs.getString(
                DelayTester.PREF_DELAY_URL_PRESET, DelayTester.URL_PRESET_GSTATIC
            )
            val checkedUrl = when (preset) {
                DelayTester.URL_PRESET_CLOUDFLARE -> R.id.rb_delay_url_cloudflare
                DelayTester.URL_PRESET_APPLE -> R.id.rb_delay_url_apple
                DelayTester.URL_PRESET_CUSTOM -> R.id.rb_delay_url_custom
                else -> R.id.rb_delay_url_gstatic
            }
            if (rgDelayUrl.checkedRadioButtonId != checkedUrl) {
                rgDelayUrl.check(checkedUrl)
            }
            etDelayUrlCustom.visibility =
                if (preset == DelayTester.URL_PRESET_CUSTOM) View.VISIBLE else View.GONE
            val savedCustom = prefs.getString(DelayTester.PREF_DELAY_URL_CUSTOM, "") ?: ""
            if (etDelayUrlCustom.text.toString() != savedCustom) {
                etDelayUrlCustom.setText(savedCustom)
            }
            findViewById<View>(R.id.btn_delay_url_save).visibility =
                if (preset == DelayTester.URL_PRESET_CUSTOM) View.VISIBLE else View.GONE
        }
        refreshDelayUi()
        rgDelayMode.setOnCheckedChangeListener { _, checkedId ->
            val newMode = when (checkedId) {
                R.id.rb_delay_http -> DelayTester.MODE_HTTP
                R.id.rb_delay_tcp -> DelayTester.MODE_TCP
                R.id.rb_delay_icmp -> DelayTester.MODE_ICMP
                else -> DelayTester.MODE_AUTO
            }
            prefs.edit().putString(DelayTester.PREF_DELAY_MODE, newMode).apply()
            toast("测速方式已切到" + DelayTester.modeLabel(DelayTester.parseMode(newMode)))
        }
        rgDelayUrl.setOnCheckedChangeListener { _, checkedId ->
            val newPreset = when (checkedId) {
                R.id.rb_delay_url_cloudflare -> DelayTester.URL_PRESET_CLOUDFLARE
                R.id.rb_delay_url_apple -> DelayTester.URL_PRESET_APPLE
                R.id.rb_delay_url_custom -> DelayTester.URL_PRESET_CUSTOM
                else -> DelayTester.URL_PRESET_GSTATIC
            }
            prefs.edit().putString(DelayTester.PREF_DELAY_URL_PRESET, newPreset).apply()
            refreshDelayUi()
            toast("测速地址已切到" + DelayTester.presetLabel(newPreset))
        }
        findViewById<View>(R.id.btn_delay_url_save).setOnClickListener {
            val custom = etDelayUrlCustom.text.toString().trim()
            if (custom.isEmpty()) {
                toast("先填测速地址（http:// 或 https:// 开头）")
                return@setOnClickListener
            }
            if (!custom.startsWith("http://") && !custom.startsWith("https://")) {
                toast("测速地址要以 http:// 或 https:// 开头")
                return@setOnClickListener
            }
            prefs.edit().putString(DelayTester.PREF_DELAY_URL_CUSTOM, custom).apply()
            toast("自定义测速地址已保存")
        }

        // ---- 开关音效（默认开；关了点开关就不播；选择记 prefs）----
        val cbToggleSound = findViewById<CheckBox>(R.id.cb_toggle_sound)
        cbToggleSound.isChecked = ToggleSoundPlayer.isEnabled(prefs)
        cbToggleSound.setOnCheckedChangeListener { _, isChecked ->
            ToggleSoundPlayer.setEnabled(prefs, isChecked)
            toast(
                if (isChecked) getString(R.string.toast_toggle_sound_on)
                else getString(R.string.toast_toggle_sound_off)
            )
        }

        // ---- 按应用分流 ----
        refreshApps()
        findViewById<View>(R.id.btn_apps).setOnClickListener { showAppPicker() }
        refreshAppsNodes()
        findViewById<View>(R.id.btn_apps_nodes).setOnClickListener { showPerAppNodeDialog() }

        // ---- 深色模式 ----
        val rgTheme = findViewById<RadioGroup>(R.id.rg_theme)
        when (ThemeMode.currentMode(this)) {
            ThemeMode.MODE_LIGHT -> rgTheme.check(R.id.rb_theme_light)
            ThemeMode.MODE_DARK -> rgTheme.check(R.id.rb_theme_dark)
            else -> rgTheme.check(R.id.rb_theme_system)
        }
        rgTheme.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rb_theme_light -> ThemeMode.MODE_LIGHT
                R.id.rb_theme_dark -> ThemeMode.MODE_DARK
                else -> ThemeMode.MODE_SYSTEM
            }
            if (mode != ThemeMode.currentMode(this)) {
                prefs.edit().putString("theme_mode", mode).apply()
                toast(getString(R.string.toast_switching_applying))
                recreate()
            }
        }

        // ---- 语言（v2.3.7：中文/英文/日语/西班牙语 + 跟随系统五档）----
        // 默认跟随系统：系统中文→中文、英文→英文、日语→日语、
        // 西班牙语→西班牙语，其他语言→中文。手动选了就记住，
        // 下次打开还是那个；改了立即 recreate() 生效。
        val rgLanguage = findViewById<RadioGroup>(R.id.rg_language)
        val curLang = prefs.getString(
            LanguageKit.PREF_LANGUAGE, LanguageKit.DEFAULT_LANG
        ) ?: LanguageKit.DEFAULT_LANG
        when (curLang) {
            LanguageKit.LANG_ZH -> rgLanguage.check(R.id.rb_lang_zh)
            LanguageKit.LANG_EN -> rgLanguage.check(R.id.rb_lang_en)
            LanguageKit.LANG_JA -> rgLanguage.check(R.id.rb_lang_ja)
            LanguageKit.LANG_ES -> rgLanguage.check(R.id.rb_lang_es)
            else -> rgLanguage.check(R.id.rb_lang_system)
        }
        rgLanguage.setOnCheckedChangeListener { _, checkedId ->
            val lang = when (checkedId) {
                R.id.rb_lang_zh -> LanguageKit.LANG_ZH
                R.id.rb_lang_en -> LanguageKit.LANG_EN
                R.id.rb_lang_ja -> LanguageKit.LANG_JA
                R.id.rb_lang_es -> LanguageKit.LANG_ES
                else -> LanguageKit.LANG_SYSTEM
            }
            if (lang != curLang) {
                prefs.edit().putString(LanguageKit.PREF_LANGUAGE, lang).apply()
                toast(getString(R.string.toast_switching_applying))
                recreate()
            }
        }

        // ---- 核心更新 ----
        val tvCoreVersion = findViewById<TextView>(R.id.tv_core_version)
        val tvCoreResult = findViewById<TextView>(R.id.tv_core_result)
        val btnCoreCheck = findViewById<Button>(R.id.btn_core_check)
        val btnCoreDownload = findViewById<Button>(R.id.btn_core_download)
        var pendingCoreTag: String? = null
        var pendingCoreSha: String? = null
        /** 是否有 Tailscale 节点：有就不能更新官方核心——官方发布
         *  的 AAR 编译时带了 no_tailscale，换上去 Tailscale 节点
         *  就用不了了；内置的这份是重编过、带 Tailscale 的。 */
        fun hasTailscaleNode(): Boolean {
            val subs = SubStore.list(prefs)
            for (i in subs.indices) {
                for (p in SubStore.proxiesAt(filesDir, i)) {
                    if (p["type"]?.toString()?.trim()?.lowercase() == "tailscale") return true
                }
            }
            return false
        }
        fun refreshCoreVersion() {
            // 界面上不露核心名和版本号：只写已安装；有新版待启用也不写版本号
            val sb = StringBuilder("当前核心：已安装")
            val upd = CoreUpdate.installedDir(filesDir)
            val ver = upd?.let { CoreUpdate.readVersion(it) }
            if (ver != null) sb.append("\n已有新版核心待启用，下次启动代理时生效")
            tvCoreVersion.text = sb.toString()
        }
        refreshCoreVersion()
        btnCoreCheck.setOnClickListener {
            if (hasTailscaleNode()) {
                tvCoreResult.text = "你有 Tailscale 节点：官方核心不带 Tailscale 支持，更新会让它用不了，已跳过检查"
                return@setOnClickListener
            }
            tvCoreResult.text = "正在检查…"
            btnCoreCheck.isEnabled = false
            CoreUpdateRunner.check(filesDir) { r ->
                runOnUiThread {
                    btnCoreCheck.isEnabled = true
                    when (r.status) {
                        "latest" -> {
                            tvCoreResult.text = "已是最新版"
                            btnCoreDownload.visibility = View.GONE
                        }
                        "new" -> {
                            pendingCoreTag = r.tag
                            pendingCoreSha = r.sha256
                            tvCoreResult.text = "发现新版核心，点“下载并更新”"
                            btnCoreDownload.visibility = View.VISIBLE
                        }
                        "abi" -> {
                            tvCoreResult.text =
                                "新版接口变了，需等 App 更新"
                            btnCoreDownload.visibility = View.GONE
                        }
                        else -> {
                            tvCoreResult.text = "检查失败：${r.error}"
                            btnCoreDownload.visibility = View.GONE
                        }
                    }
                }
            }
        }
        btnCoreDownload.setOnClickListener {
            val tag = pendingCoreTag
            val sha = pendingCoreSha
            if (tag == null || sha == null) return@setOnClickListener
            tvCoreResult.text = "正在下载约 46MB，请在 Wi-Fi 下等一会儿…"
            btnCoreDownload.isEnabled = false
            btnCoreCheck.isEnabled = false
            CoreUpdateRunner.downloadAndInstall(this, tag, sha) { ok, msg ->
                runOnUiThread {
                    btnCoreDownload.isEnabled = true
                    btnCoreCheck.isEnabled = true
                    tvCoreResult.text = msg
                    if (ok) {
                        btnCoreDownload.visibility = View.GONE
                        refreshCoreVersion()
                    }
                }
            }
        }

        // ---- 定时开关 ----
        updateSchedButtons()
        cbSched.isChecked = prefs.getBoolean("sched_enabled", false)
        cbSched.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("sched_enabled", isChecked).apply()
            if (isChecked) {
                ScheduleManager.schedule(this)
                // 正好在开启时段内就现在开
                val nowMin = ScheduleLogic.minutesOfDay(System.currentTimeMillis())
                val onMin = prefs.getInt("sched_on_min", 8 * 60)
                val offMin = prefs.getInt("sched_off_min", 23 * 60)
                if (ScheduleLogic.shouldBeOn(nowMin, onMin, offMin)) {
                    if (!ProxyStarter.start(this)) {
                        toast("定时开关已开，但现在开代理失败（没授权或没订阅），回主界面开一次")
                    }
                }
                toast("定时开关已开启")
            } else {
                ScheduleManager.cancel(this)
                toast("定时开关已关闭")
            }
        }
        btnSchedOn.setOnClickListener { pickSchedTime(true) }
        btnSchedOff.setOnClickListener { pickSchedTime(false) }

        // ---- 开机自启 ----
        cbBoot.isChecked = prefs.getBoolean("boot_auto_start", false)
        cbBoot.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("boot_auto_start", isChecked).apply()
            toast(
                if (isChecked) "已开启机自启：下次开机自动启动代理"
                else "已关闭开机自启"
            )
        }

        // ---- 切网自动重连（v2.6.0，默认开） ----
        cbAutoReconnect.isChecked = prefs.getBoolean("auto_reconnect_on_net_change", true)
        cbAutoReconnect.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("auto_reconnect_on_net_change", isChecked).apply()
            toast(
                if (isChecked) "已开启切网自动重连：切 Wi-Fi/5G 时自动重建隧道"
                else "已关闭切网自动重连：切网后要手动重开"
            )
        }

        // ---- 保活引导（v2.6.0）：三件事各跳一个系统设置，App 只带路 ----
        findViewById<View>(R.id.btn_keepalive_autostart).setOnClickListener {
            openAutostartSettings()
        }
        findViewById<View>(R.id.btn_keepalive_vpn).setOnClickListener {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        }
        findViewById<View>(R.id.btn_keepalive_battery).setOnClickListener {
            openBatteryOptimizationSettings()
        }

        // ---- 断网保护 ----
        findViewById<View>(R.id.btn_killswitch).setOnClickListener {
            // 安卓系统功能：始终开启 VPN + 没有 VPN 时阻止连接。
            // 跳到系统 VPN 设置页，用户在 JC Clash 那一项里打开。
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        }

        // ---- 本软件联网记录 ----
        tvNetWhitelist.text = NetGuard.whitelistText()
        refreshNetlog()
        findViewById<View>(R.id.btn_netlog_refresh).setOnClickListener { refreshNetlog() }
    }

    override fun onResume() {
        super.onResume()
        refreshTraffic()
        refreshSubs()
        refreshSubInfo()
        refreshApps()
        refreshAppsNodes()
        refreshGameBoost()
        refreshNetlog()
        refreshRoutingUi()
    }

    /** 配置备份的系统选框结果：导出写文件 / 导入读文件后问密码。 */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        if (requestCode == REQ_BACKUP_EXPORT) {
            val json = pendingBackupJson ?: return
            try {
                contentResolver.openOutputStream(uri)?.use {
                    it.write(json.toByteArray(Charsets.UTF_8))
                }
                toast("备份已导出")
            } catch (e: Exception) {
                toast("导出失败：" + (e.message ?: "写不进文件"))
            } finally {
                pendingBackupJson = null
            }
        } else if (requestCode == REQ_BACKUP_IMPORT) {
            val text = try {
                contentResolver.openInputStream(uri)?.use {
                    it.bufferedReader(Charsets.UTF_8).readText()
                }
            } catch (e: Exception) {
                null
            }
            if (text.isNullOrEmpty()) {
                toast("打不开这个文件")
                return
            }
            val et = EditText(this)
            et.hint = "备份密码"
            et.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
                .setTitle("恢复配置备份")
                .setMessage("恢复会覆盖现在的设置和订阅，坏文件不恢复。")
                .setView(et)
                .setPositiveButton("恢复") { _, _ ->
                    restoreBackupFile(text, et.text.toString())
                }
                .setNegativeButton("取消", null)
                )
        }
    }

    /** 读安装包的版本号（读不到就回 2.3.3，页面上只显示版本号、不留别的字样）。 */
    private fun appVersionName(): String {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
            info.versionName ?: "2.3.3"
        } catch (e: Exception) {
            "2.3.3"
        }
    }

    /** 手动检查更新：有新版时弹窗问要不要下载（流量下也问，不偷偷下）。 */
    private fun showAppUpdateAskDialog(tag: String, tvResult: TextView) {
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("发现新版本 $tag")
            .setMessage(
                "当前版本 v${AppUpdate.CURRENT_VERSION}，有新版 $tag，" +
                    "是否下载并安装？（约 20MB，建议用 Wi-Fi）"
            )
            .setPositiveButton("下载更新") { _, _ ->
                tvResult.text = "正在下载新版 $tag… 0%"
                AppUpdateRunner.downloadAndInstall(this, tag,
                    onProgress = { d, t ->
                        runOnUiThread {
                            tvResult.text =
                                "正在下载新版 $tag… " + AppUpdate.formatProgress(d, t)
                        }
                    }) { ok, msg ->
                    runOnUiThread {
                        if (ok) {
                            tvResult.text = "已发起安装，按系统提示确认即可"
                            toast(msg)
                            return@runOnUiThread
                        }
                        if (msg == AppUpdateRunner.NEED_UNKNOWN_SOURCES) {
                            tvResult.text = "需要先在系统设置里允许安装未知应用"
                            showAppUnknownSourcesDialog()
                            return@runOnUiThread
                        }
                        tvResult.text = "下载失败：$msg"
                        toast("下载失败：$msg")
                    }
                }
            }
            .setNegativeButton("以后再说", null)
            )
    }

    /** 没开“允许安装未知应用”：引导用户去系统设置里开，App 不绕过。 */
    private fun showAppUnknownSourcesDialog() {
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("需要允许安装未知应用")
            .setMessage("安装新版要先在系统设置里允许本 App 安装未知应用，之后回来再点检查更新下载。")
            .setPositiveButton("去设置") { _, _ ->
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES
                )
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            }
            .setNegativeButton("取消", null)
            )
    }

    /**
     * 隐藏开关对话框：只有连点版本号 5 下才能到这里。
     * 里面的开关就是原来“更多”页上那个开关的唯一入口：默认开，
     * 关了就取消 15 分钟轮询闹钟、开就重新排上；状态提示与去开通知
     * 权限的入口也只在这里出现，平时界面上看不到。
     */
    private fun showHiddenFriendAlertDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(40, 20, 40, 0)
        val cbFriendAlert = CheckBox(this)
        cbFriendAlert.text = "有人用节点时提醒我"
        cbFriendAlert.isChecked = FriendEventPoller.isEnabled(prefs)
        layout.addView(cbFriendAlert)
        val tvHint = TextView(this)
        tvHint.setPadding(0, 16, 0, 0)
        layout.addView(tvHint)
        fun refreshHint() {
            tvHint.text = when {
                !FriendEventPoller.isEnabled(prefs) ->
                    "提醒已关：有人用节点时不通知。"
                FriendEventPoller.sanJoseSubUrl(prefs) == null ->
                    "没有圣何塞订阅，暂不轮询（点首页右上角 ＋ 添加订阅）。"
                !FriendEventNotifier.areNotificationsEnabled(this) ->
                    "通知权限还没开，提醒发不出来，点下面去开。"
                else -> "每 15 分钟检查一次，有新情况就通知你（服务器、IP、归属地）。"
            }
        }
        refreshHint()
        cbFriendAlert.setOnCheckedChangeListener { _, isChecked ->
            FriendEventPoller.setEnabled(prefs, isChecked)
            when (HiddenFriendAlert.actionFor(isChecked)) {
                HiddenFriendAlert.ToggleAction.SCHEDULE -> {
                    FriendEventScheduler.schedule(this)
                    toast("已开启：有人用节点时通知你")
                }
                HiddenFriendAlert.ToggleAction.CANCEL -> {
                    FriendEventScheduler.cancel(this)
                    toast("已关闭：不再提醒有人用节点")
                }
            }
            refreshHint()
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("有人用节点")
            .setView(layout)
            .setPositiveButton("确定", null)
        if (FriendEventPoller.isEnabled(prefs) &&
            !FriendEventNotifier.areNotificationsEnabled(this)
        ) {
            builder.setNeutralButton("去开通知权限") { _, _ ->
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                i.data = Uri.parse("package:$packageName")
                startActivity(i)
            }
        }
        SkinApplier.showGlassDialog(this, prefs, builder)
    }

    // ---- 流量统计（代理转发与 App 自身分开） ----

    private fun refreshTraffic() {
        val now = System.currentTimeMillis()
        val today = TrafficStats.today(filesDir, now)
        val todayOwn = TrafficStats.todayOwn(filesDir, now)
        val month = TrafficStats.month(filesDir, now)
        val monthOwn = TrafficStats.monthOwn(filesDir, now)
        tvTrafficToday.text = "今日代理转发：" + TrafficStats.formatTotal(today[0], today[1])
        tvTrafficTodayOwn.text = "今日 App 自身：" + TrafficStats.formatTotal(todayOwn[0], todayOwn[1])
        tvTrafficMonth.text = "本月代理转发：" + TrafficStats.formatTotal(month[0], month[1])
        tvTrafficMonthOwn.text = "本月 App 自身：" + TrafficStats.formatTotal(monthOwn[0], monthOwn[1])
        refreshTrafficAlert(month[0] + month[1], now)
    }

    /**
     * 流量日历：每天的流量按天列出来（上行/下行 + 占当月最多的那天的比例条），
     * 一个月一眼看到哪天吃得多；数据只留最近 90 天。
     */
    // ---- v2.3.4：每周体检报告 / 流量月报 / 诊断包 / 自定义 DNS /
    // 策略组 / 定时测速 / 主题换肤 / 液态玻璃 ----
    private fun showWeeklyReportDialog() {
        val names = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        if (names.isEmpty()) { toast("还没有节点，先导入订阅"); return }
        val now = System.currentTimeMillis()
        val rows = ArrayList<HistoryReports.ReportRow>()
        // 2.7.1：可用率一次读盘批量算（原来每节点读一次文件）。
        val availMap = NodeStability.availabilityMap(filesDir, now)
        for (n in names) {
            val avail = availMap[n]
            var avg: Int? = null
            for ((_, v) in HistoryReports.dailyAvg(filesDir, n, now)) {
                if (v != null) avg = v
            }
            rows.add(HistoryReports.buildRow(n, avail, avg))
        }
        rows.sortByDescending { it.score }
        val sb = StringBuilder("本周节点体检\n")
        for (r in rows) {
            sb.append(r.node).append("：").append(r.score).append("分（")
                .append(r.grade).append("）\n").append(r.advice).append("\n")
        }
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("每周体检报告")
            .setMessage(sb.toString().trim())
            .setPositiveButton("知道了", null)
            )
    }

    private fun showMonthlyReportDialog() {
        val ym = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())
        val days = TrafficStats.days(filesDir)
        val (total, busy) = HistoryReports.monthSummary(days, ym)
        var busyBytes = 0L
        if (busy != null) {
            val v = days[busy]
            if (v != null) busyBytes = v[0] + v[1]
        }
        var best: String? = null
        var bestScore = -1
        val now = System.currentTimeMillis()
        // 2.7.1：可用率一次读盘批量算（原来每节点读一次文件）。
        val availMap = NodeStability.availabilityMap(filesDir, now)
        for (n in SubParser.names(SubStore.loadProxies(prefs, filesDir))) {
            val avail = availMap[n] ?: continue
            val s = HistoryReports.score(avail, null)
            if (s > bestScore) { bestScore = s; best = n }
        }
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("流量月报")
            .setMessage(HistoryReports.monthlyText(ym, total, busy, busyBytes, best).trim())
            .setPositiveButton("知道了", null)
            )
    }

    private fun shareDiagBundle() {
        val sb = StringBuilder()
        sb.append(SyncShare.diagManifest(appVersionName(), SyncShare.DIAG_ENTRIES.size))
            .append("\n\n")
        val cfgFile = File(filesDir, "config.yaml")
        if (cfgFile.exists()) {
            sb.append("—— 配置（已脱敏）——\n")
                .append(SyncShare.redact(cfgFile.readText(Charsets.UTF_8))).append("\n")
        }
        val logFile = File(filesDir, "parse.log")
        if (logFile.exists()) {
            sb.append("—— 解析日志 ——\n").append(logFile.readText(Charsets.UTF_8)).append("\n")
        }
        val intent = Intent(Intent.ACTION_SEND)
        intent.type = "text/plain"
        intent.putExtra(Intent.EXTRA_SUBJECT, "JCGo 诊断包")
        intent.putExtra(Intent.EXTRA_TEXT, sb.toString())
        startActivity(Intent.createChooser(intent, "分享诊断包"))
    }

    private fun showCustomDnsDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val rg = RadioGroup(this)
        val kinds = arrayOf("DoH", "DoT", "明文")
        val curKind = prefs.getString("dns_kind", null) ?: "DOH"
        for (k in kinds) {
            val rb = android.widget.RadioButton(this)
            rb.text = k
            rb.isChecked = (k == curKind) || (k == "DoH" && curKind == "DOH")
            rg.addView(rb)
        }
        layout.addView(rg)
        val et = EditText(this)
        et.hint = "每行一个地址，如 https://dns.example.com/dns-query"
        et.setText(prefs.getString("dns_servers", "") ?: "")
        layout.addView(et)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("自定义 DNS")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val checked = rg.checkedRadioButtonId
                val kind = if (checked >= 0) {
                    val rb = rg.findViewById<android.widget.RadioButton>(checked)
                    when (rb.text.toString()) {
                        "DoT" -> "DOT"
                        "明文" -> "PLAIN"
                        else -> "DOH"
                    }
                } else "DOH"
                val setting = CustomDns.parse(kind, et.text.toString())
                val errs = CustomDns.validate(setting)
                if (errs.isNotEmpty()) { toast(errs[0]); return@setPositiveButton }
                prefs.edit()
                    .putString("dns_kind", kind)
                    .putString("dns_servers", et.text.toString())
                    .apply()
                toast("DNS 已保存，下次开启代理时生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun showProxyGroupsDialog() {
        val names = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        if (names.isEmpty()) { toast("还没有节点，先导入订阅"); return }
        val existing = ProxyGroups.parseStored(prefs.getString("custom_groups", null), names)
        val sb = StringBuilder()
        if (existing.isEmpty()) sb.append("还没有自建策略组\n")
        for (g in existing) {
            sb.append(g.name).append("（").append(g.type.label).append("）：")
                .append(g.members.joinToString("、")).append("\n")
        }
        sb.append("\n点“添加”新建一个策略组，下次开启代理时生效。")
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("策略组")
            .setMessage(sb.toString().trim())
            .setPositiveButton("添加") { _, _ -> showAddGroupDialog(names) }
            .setNegativeButton("知道了", null)
            )
    }

    private fun showAddGroupDialog(names: List<String>) {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val etName = EditText(this)
        etName.hint = "策略组名字，如 最快组"
        layout.addView(etName)
        val types = arrayOf("自动选最快", "故障切换", "负载均衡", "手动选")
        var typeIdx = 0
        val tvType = TextView(this)
        tvType.text = "类型：自动选最快（点这里换）"
        tvType.setPadding(0, 24, 0, 24)
        tvType.setOnClickListener {
            typeIdx = (typeIdx + 1) % types.size
            tvType.text = "类型：" + types[typeIdx] + "（点这里换）"
        }
        layout.addView(tvType)
        val picked = BooleanArray(names.size)
        val tvMembers = TextView(this)
        tvMembers.text = "成员：点这里选节点（已选 0 个）"
        tvMembers.setPadding(0, 24, 0, 24)
        tvMembers.setOnClickListener {
            SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
                .setTitle("选节点")
                .setMultiChoiceItems(names.toTypedArray(), picked) { _, which, isChecked ->
                    picked[which] = isChecked
                    var c = 0
                    for (b in picked) if (b) c++
                    tvMembers.text = "成员：点这里选节点（已选 " + c + " 个）"
                }
                .setPositiveButton("确定", null)
                )
        }
        layout.addView(tvMembers)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("添加策略组")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val type = when (types[typeIdx]) {
                    "故障切换" -> ProxyGroups.Type.FALLBACK
                    "负载均衡" -> ProxyGroups.Type.LOAD_BALANCE
                    "手动选" -> ProxyGroups.Type.SELECT
                    else -> ProxyGroups.Type.URL_TEST
                }
                val members = ArrayList<String>()
                for (i in names.indices) if (picked[i]) members.add(names[i])
                val def = ProxyGroups.GroupDef(etName.text.toString().trim(), type, members)
                val errs = ProxyGroups.validate(def, names)
                if (errs.isNotEmpty()) { toast(errs[0]); return@setPositiveButton }
                val old = ProxyGroups.parseStored(prefs.getString("custom_groups", null), names)
                val all = ArrayList(old)
                all.add(def)
                prefs.edit().putString("custom_groups", ProxyGroups.toStored(all)).apply()
                toast("策略组已保存，下次开启代理时生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    /**
     * v2.9.0：节点池 + 拼装配置。池里是各订阅汇进来的节点（按订阅分
     * 组列出来，带类型与服务器）；点“新建拼装分组”跨订阅挑节点拼
     * 一个自定义组（手动选 / 自动选最快），下次开启代理时生效；
     * 已有的拼装分组可以删。订阅刷新后分组靠节点 ID 认节点，改名
     * 不丢、删掉的成员自动跳过。
     */
    private fun showNodePoolDialog() {
        val pool = NodePool.Pool.fromJson(prefs.getString("node_pool_v1", null))
        val groups = NodePool.groupsFromJson(prefs.getString("composed_groups_v1", null))
        val allNames = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        val sb = StringBuilder()
        sb.append("节点池：共 ").append(pool.size()).append(" 个节点\n")
        val bySub = LinkedHashMap<String, ArrayList<NodePool.Entry>>()
        for (e in pool.all()) {
            val list = bySub.getOrPut(e.subKey) { ArrayList() }
            list.add(e)
        }
        for ((sub, list) in bySub) {
            val subName = if (sub == NodePool.LOCAL_SUB_KEY) "本地/扫码"
            else if (sub == "aggregate") "聚合订阅"
            else SubStore.list(prefs).firstOrNull { it.url == sub }?.name ?: sub
            sb.append("\n【").append(subName).append("】").append(list.size).append(" 个\n")
            for (e in list) sb.append("  ").append(e.name).append("（").append(e.type).append("）\n")
        }
        if (groups.isEmpty()) {
            sb.append("\n还没有拼装分组\n")
        } else {
            sb.append("\n拼装分组：\n")
            for (g in groups) {
                val (names, dropped) = g.resolveMembers(pool, allNames)
                sb.append("  ").append(g.name).append("（")
                    .append(if (g.type == "url-test") "自动选最快" else "手动选")
                    .append("）：").append(names.joinToString("、"))
                if (dropped > 0) sb.append("（").append(dropped).append(" 个成员已不在订阅里）")
                sb.append("\n")
            }
        }
        sb.append("\n点“新建分组”跨订阅挑节点拼一个自定义组，下次开启代理时生效。")
        val builder = AlertDialog.Builder(this)
            .setTitle("节点池")
            .setMessage(sb.toString().trim())
            .setPositiveButton("新建分组") { _, _ -> showAddComposedGroupDialog(pool) }
            .setNegativeButton("知道了", null)
        if (groups.isNotEmpty()) {
            builder.setNeutralButton("删分组") { _, _ -> showDeleteComposedGroupDialog(groups) }
        }
        SkinApplier.showGlassDialog(this, prefs, builder)
    }

    private fun showAddComposedGroupDialog(pool: NodePool.Pool) {
        val entries = pool.all()
        if (entries.isEmpty()) {
            toast("节点池还是空的，先导入订阅")
            return
        }
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val etName = EditText(this)
        etName.hint = "分组名字，如 港日快组"
        layout.addView(etName)
        val types = arrayOf("手动选", "自动选最快")
        var typeIdx = 0
        val tvType = TextView(this)
        tvType.text = "类型：手动选（点这里换）"
        tvType.setPadding(0, 24, 0, 24)
        tvType.setOnClickListener {
            typeIdx = (typeIdx + 1) % types.size
            tvType.text = "类型：" + types[typeIdx] + "（点这里换）"
        }
        layout.addView(tvType)
        val labels = entries.map { it.name + "（" + it.type + "）" }.toTypedArray()
        val picked = BooleanArray(entries.size)
        val tvMembers = TextView(this)
        tvMembers.text = "成员：点这里选节点（已选 0 个）"
        tvMembers.setPadding(0, 24, 0, 24)
        tvMembers.setOnClickListener {
            SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
                .setTitle("选节点（跨订阅）")
                .setMultiChoiceItems(labels, picked) { _, which, isChecked ->
                    picked[which] = isChecked
                    var c = 0
                    for (b in picked) if (b) c++
                    tvMembers.text = "成员：点这里选节点（已选 " + c + " 个）"
                }
                .setPositiveButton("确定", null)
                )
        }
        layout.addView(tvMembers)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("新建拼装分组")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val memberIds = ArrayList<String>()
                for (i in entries.indices) if (picked[i]) memberIds.add(entries[i].id)
                val type = if (typeIdx == 1) "url-test" else "select"
                val g = NodePool.ComposedGroup(etName.text.toString().trim(), type, memberIds)
                val allNames = SubParser.names(SubStore.loadProxies(prefs, filesDir))
                val errs = NodePool.validateGroup(g, pool, allNames)
                if (errs.isNotEmpty()) {
                    toast(errs[0])
                    return@setPositiveButton
                }
                val old = NodePool.groupsFromJson(prefs.getString("composed_groups_v1", null))
                if (old.any { it.name == g.name }) {
                    toast("已有同名拼装分组，换个名字")
                    return@setPositiveButton
                }
                if (old.size >= NodePool.MAX_GROUPS) {
                    toast("拼装分组最多 " + NodePool.MAX_GROUPS + " 个")
                    return@setPositiveButton
                }
                val all = ArrayList(old)
                all.add(g)
                prefs.edit().putString("composed_groups_v1", NodePool.groupsToJson(all)).apply()
                toast("拼装分组已保存，下次开启代理时生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun showDeleteComposedGroupDialog(groups: List<NodePool.ComposedGroup>) {
        val names = groups.map { it.name }.toTypedArray()
        val picked = BooleanArray(names.size)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("删拼装分组")
            .setMultiChoiceItems(names, picked) { _, which, isChecked -> picked[which] = isChecked }
            .setPositiveButton("删除") { _, _ ->
                val keep = ArrayList<NodePool.ComposedGroup>()
                for (i in groups.indices) if (!picked[i]) keep.add(groups[i])
                prefs.edit().putString("composed_groups_v1", NodePool.groupsToJson(keep)).apply()
                toast("已删除，下次开启代理时生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun showAutoSpeedTestDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val cbOn = CheckBox(this)
        cbOn.text = "开启定时自动测速"
        cbOn.isChecked = prefs.getBoolean("speedtest_on", false)
        layout.addView(cbOn)
        val cbWifi = CheckBox(this)
        cbWifi.text = "只在 Wi-Fi 下跑（省流量省电）"
        cbWifi.isChecked = prefs.getBoolean("speedtest_wifi_only", true)
        layout.addView(cbWifi)
        val hours = intArrayOf(1, 2, 6, 12, 24)
        var hourIdx = 0
        val curH = prefs.getInt("speedtest_interval_h", 1)
        for (i in hours.indices) if (hours[i] == curH) hourIdx = i
        val tvH = TextView(this)
        tvH.text = "间隔：每 " + hours[hourIdx] + " 小时（点这里换）"
        tvH.setPadding(0, 24, 0, 24)
        tvH.setOnClickListener {
            hourIdx = (hourIdx + 1) % hours.size
            tvH.text = "间隔：每 " + hours[hourIdx] + " 小时（点这里换）"
        }
        layout.addView(tvH)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("定时自动测速")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit()
                    .putBoolean("speedtest_on", cbOn.isChecked)
                    .putBoolean("speedtest_wifi_only", cbWifi.isChecked)
                    .putInt("speedtest_interval_h", hours[hourIdx])
                    .apply()
                // v2.3.5：定时测速改走 AlarmManager，保存后立即按新设置排闹钟
                SpeedTestScheduler.schedule(this)
                toast("已保存" + if (cbOn.isChecked) "，已排好定时测速闹钟" else "，定时测速已关")
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun showSkinDialog() {
        val labels = BeautyKit.SKINS.map { it.label }.toTypedArray()
        val cur = BeautyKit.skinOrDefault(prefs.getString("skin", null)).id
        var sel = BeautyKit.SKINS.indexOfFirst { it.id == cur }.coerceAtLeast(0)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("主题换肤")
            .setSingleChoiceItems(labels, sel) { _, which -> sel = which }
            .setPositiveButton("保存") { _, _ ->
                prefs.edit().putString("skin", BeautyKit.SKINS[sel].id).apply()
                toast("已换成" + BeautyKit.SKINS[sel].label + "，下次启动生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun showLiquidGlassDialog() {
        val labels = arrayOf("关", "轻量（默认）", "完整")
        val ids = arrayOf("off", "light", "full")
        val cur = prefs.getString("liquid_glass", "light") ?: "light"
        var sel = ids.indexOf(cur).coerceAtLeast(1)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("液态玻璃效果")
            .setMessage("iOS 27 风格的半透明毛玻璃。老机器上卡了可以关掉。")
            .setSingleChoiceItems(labels, sel) { _, which -> sel = which }
            .setPositiveButton("保存") { _, _ ->
                prefs.edit().putString("liquid_glass", ids[sel]).apply()
                toast("已保存：" + labels[sel])
            }
            .setNegativeButton("取消", null)
            )
    }

    /**
     * 高级工具二级入口：MCP / 规则源 / 订阅重写 / WebDAV / 局域网同步
     * 从“更多”首页移进这个对话框。“更多”首页只留日常用的 4 组
     * （报告、诊断、节点、自动化）+ 外观与工具里的皮肤/玻璃/卡片主页/TUN。
     * 对话框里的按钮 id 与原来一样，点一个先关本对话框、再开对应的设置框。
     */
    private fun showAdvancedToolsDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_advanced_tools, null)
        val dialog = SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle(getString(R.string.more_advanced_tools))
            .setView(view)
            .setNegativeButton("关闭", null)
            )
        view.findViewById<View>(R.id.btn_plus_mcp).setOnClickListener {
            dialog.dismiss(); showMcpDialog()
        }
        view.findViewById<View>(R.id.btn_plus_rulesrc).setOnClickListener {
            dialog.dismiss(); showRuleSourceDialog()
        }
        view.findViewById<View>(R.id.btn_plus_subrewrite).setOnClickListener {
            dialog.dismiss(); showSubRewriteDialog()
        }
        view.findViewById<View>(R.id.btn_plus_pipeline).setOnClickListener {
            dialog.dismiss(); showPipelineDialog()
        }
        view.findViewById<View>(R.id.btn_plus_websync).setOnClickListener {
            dialog.dismiss(); showWebdavDialog()
        }
        view.findViewById<View>(R.id.btn_plus_lansync).setOnClickListener {
            dialog.dismiss(); showLanSyncDialog()
        }
    }

    // ---- v2.3.4 追加：MCP 服务 ----
    private fun showMcpDialog() {
        val enabled = prefs.getBoolean(McpServer.PREF_ENABLED, false)
        val port = McpServer.clampPort(
            prefs.getInt(McpServer.PREF_PORT, McpServer.DEFAULT_PORT)
        )
        // v2.8.0：静态 token 鉴权（默认关闭）。开了但没 token 就生成一个。
        val tokenEnabled = prefs.getBoolean(McpServer.PREF_TOKEN_ENABLED, false)
        var token = prefs.getString(McpServer.PREF_TOKEN, null) ?: ""
        if (tokenEnabled && token.isEmpty()) {
            token = McpServer.generateToken()
            prefs.edit().putString(McpServer.PREF_TOKEN, token).apply()
        }
        val msg = "本机 HTTP API + MCP（JSON-RPC），只监听 127.0.0.1，" +
            "外网连不上；默认关闭。\n\n" +
            "接口：/status /nodes /diagnosis /connections /switch /mcp\n" +
            "端口：" + port + "\n当前：" + if (enabled) "已开启（重启 App 后生效）" else "已关闭" +
            "\n\n工具：状态、节点列表、切节点、诊断、连接、\n" +
            "规则、日志、测速、解释规则、流量、订阅、\n" +
            "故障转移记录、审计；\n" +
            "写操作（切节点、加规则、关连接、换模式、\n" +
            "切订阅、撤销切备）要二次确认，都记审计。" +
            "\n\nToken 鉴权：" + (if (tokenEnabled) "已开启" else "未开启（默认）") +
            (if (tokenEnabled) "\nToken：$token\n配 MCP 客户端时填这个 Token，别外发。" else "")
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("MCP 服务")
            .setMessage(msg)
            .setPositiveButton(if (enabled) "关闭服务" else "开启服务") { _, _ ->
                prefs.edit().putBoolean(McpServer.PREF_ENABLED, !enabled).apply()
                toast(if (!enabled) "MCP 已开启，重启 App 后监听本机 $port 端口" else "MCP 已关闭")
            }
            .setNeutralButton(if (tokenEnabled) "关闭 Token 鉴权" else "开启 Token 鉴权") { _, _ ->
                prefs.edit().putBoolean(McpServer.PREF_TOKEN_ENABLED, !tokenEnabled).apply()
                toast(if (!tokenEnabled) "Token 鉴权已开启" else "Token 鉴权已关闭")
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.8.0：配置管道（有序步骤：prepend-rules / append-rules / raw-yaml）----
    private fun showPipelineDialog() {
        val steps = ConfigPipeline.fromJson(prefs.getString("config_pipeline", null))
        val subs = SubStore.list(prefs)
        val curIdx = SubStore.currentIndex(prefs)
        val curName = subs.getOrNull(if (curIdx >= 0) curIdx else 0)?.name ?: ""
        if (steps.isEmpty()) {
            showPipelineAddDialog(steps, curName)
            return
        }
        val labels = steps.mapIndexed { i, st ->
            val lvl = if (st.level == "global") "全局" else "订阅：" + st.level.removePrefix("sub:")
            (if (st.enabled) "✓ " else "✗ ") + "${i + 1}. [$lvl] ${st.kind}\n   " +
                st.content.replace("\n", " / ").take(60)
        }.toTypedArray()
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("配置管道（${steps.size} 步）")
            .setItems(labels) { _, which ->
                showPipelineStepDialog(steps, which, curName)
            }
            .setPositiveButton("添加步骤") { _, _ -> showPipelineAddDialog(steps, curName) }
            .setNegativeButton("关闭", null)
            )
    }

    /** 配置管道：点某一步 → 启用/停用或删除。 */
    private fun showPipelineStepDialog(
        steps: List<ConfigPipeline.Step>, idx: Int, curName: String
    ) {
        val st = steps[idx]
        val lvl = if (st.level == "global") "全局" else st.level
        val actions = arrayOf(if (st.enabled) "停用这步" else "启用这步", "删除这步")
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("${st.kind}（$lvl）")
            .setMessage(st.content)
            .setItems(actions) { _, which ->
                val next = ArrayList(steps)
                when (which) {
                    0 -> st.enabled = !st.enabled
                    1 -> next.removeAt(idx)
                }
                savePipelineSteps(next)
                toast("配置管道已更新")
                if (MiniVpnService.running) applyRuleChange()
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 配置管道：新增一步（类型 + 作用范围 + 内容），校验不过不保存。 */
    private fun showPipelineAddDialog(steps: List<ConfigPipeline.Step>, curName: String) {
        val kinds = arrayOf("prepend-rules", "append-rules", "raw-yaml")
        val levels = arrayOf("全局", if (curName.isEmpty()) "当前订阅" else "当前订阅：$curName")
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val kindGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.VERTICAL
        }
        kinds.forEachIndexed { i, k ->
            kindGroup.addView(android.widget.RadioButton(this).apply {
                text = k
                id = i
                if (i == 0) isChecked = true
            })
        }
        val levelGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.VERTICAL
        }
        levels.forEachIndexed { i, l ->
            levelGroup.addView(android.widget.RadioButton(this).apply {
                text = l
                id = i
                if (i == 0) isChecked = true
            })
        }
        val input = android.widget.EditText(this).apply {
            hint = "规则行（每行一条）或 YAML"
            minLines = 4
        }
        layout.addView(android.widget.TextView(this).apply { text = "类型" })
        layout.addView(kindGroup)
        layout.addView(android.widget.TextView(this).apply { text = "作用范围" })
        layout.addView(levelGroup)
        layout.addView(input)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("添加管道步骤")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val kind = kinds[kindGroup.checkedRadioButtonId.coerceIn(0, kinds.size - 1)]
                val level = if (levelGroup.checkedRadioButtonId == 1 && curName.isNotEmpty()) {
                    ConfigPipeline.subLevel(curName)
                } else {
                    ConfigPipeline.LEVEL_GLOBAL
                }
                val step = ConfigPipeline.Step(kind, input.text.toString(), true, level)
                val err = ConfigPipeline.validateStep(step)
                if (err != null) {
                    toast(err)
                    return@setPositiveButton
                }
                val next = ArrayList(steps)
                next.add(step)
                savePipelineSteps(next)
                toast("已添加一步到配置管道")
                if (MiniVpnService.running) applyRuleChange()
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun savePipelineSteps(steps: List<ConfigPipeline.Step>) {
        prefs.edit().putString("config_pipeline", ConfigPipeline.toJson(steps)).apply()
    }

    // ---- v2.3.4 追加：订阅分享成二维码 ----
    private fun showSubQrDialog() {
        val subs = SubStore.list(prefs)
        if (subs.isEmpty()) { toast("还没有订阅"); return }
        val cur = SubStore.currentIndex(prefs)
        val sub = subs.getOrNull(if (cur >= 0) cur else 0) ?: subs[0]
        val err = SubQr.validateSubUrl(sub.url)
        if (err != null) { toast(err); return }
        val payload = SubQr.payloadFor(sub.url) ?: return
        val matrix = QrScan.encode(payload, 400)
        if (matrix == null) { toast("二维码生成失败，链接可能太长"); return }
        val bmp = android.graphics.Bitmap.createBitmap(400, 400, android.graphics.Bitmap.Config.ARGB_8888)
        val pixels = IntArray(400 * 400) { i ->
            if (matrix[i]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
        bmp.setPixels(pixels, 0, 400, 0, 0, 400, 400)
        val iv = android.widget.ImageView(this)
        iv.setImageBitmap(bmp)
        iv.setPadding(48, 24, 48, 24)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("订阅二维码：" + sub.name)
            .setMessage("对方扫码后直接拿到订阅链接。链接里带 token，只当面扫码，别截图外发。")
            .setView(iv)
            .setPositiveButton("知道了", null)
            )
    }

    // ---- v2.3.4 追加：带宽测试（iperf3） ----
    private var iperfServerProcess: Process? = null

    /** 已装好的 iperf3（验过哈希才认，否则返回 null）。 */
    private fun installedIperf3(): File? {
        return try {
            val bin = File(File(filesDir, "bin"), "iperf3")
            if (BandwidthTest.verifyBinary(bin)) bin else null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 按需下载 iperf3（v2.3.5 起不再随 APK 打包）：
     * 从上游 davidBar-On/android-iperf3 的 gh-pages 分支拉 3.22.2
     * arm64 版，下完验 SHA256，通过才装；失败返回中文原因，
     * 绝不静默回落到假数据（没下到就明确报错，用诊断页的 HTTP 测速代替）。
     */
    private fun downloadIperf3(onDone: (File?, String?) -> Unit) {
        Thread {
            var err: String? = null
            var bin: File? = null
            var conn: java.net.HttpURLConnection? = null
            try {
                val dest = File(File(filesDir, "bin"), "iperf3")
                conn = URL(BandwidthTest.DOWNLOAD_URL)
                    .openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "JCGo/2.3.5")
                if (conn.responseCode != 200) {
                    err = "下载失败：服务器返回 HTTP " + conn.responseCode
                } else {
                    conn.inputStream.use { ins ->
                        if (BandwidthTest.installFromStream(ins, dest)) bin = dest
                        else err = "下载完哈希对不上，已丢弃（请重试）"
                    }
                }
            } catch (e: Exception) {
                err = "下载失败：" + (e.message ?: e.toString())
            } finally {
                try { conn?.disconnect() } catch (ignored: Exception) { }
            }
            val f = bin
            val e2 = err
            runOnUiThread { onDone(f, e2) }
        }.start()
    }

    private fun showBandwidthDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val etHost = EditText(this)
        etHost.hint = "iperf3 服务器地址，如 192.168.1.10"
        layout.addView(etHost)
        val etPort = EditText(this)
        etPort.hint = "端口（默认 5201）"
        etPort.setText("5201")
        layout.addView(etPort)
        val cbUdp = CheckBox(this)
        cbUdp.text = "UDP 测试（默认 TCP）"
        layout.addView(cbUdp)
        val cbDown = CheckBox(this)
        cbDown.text = "测下行（默认测上行）"
        cbDown.isChecked = true
        layout.addView(cbDown)
        val tvResult = TextView(this)
        tvResult.text = "iperf3 3.22.2 按需下载（约 135KB，下载后验 SHA256 才用）。" +
            "没服务器时用 HTTP 测速代替，见诊断页。"
        tvResult.setPadding(0, 16, 0, 0)
        layout.addView(tvResult)
        // 操作按钮放布局里（对话框按钮点完会自动关闭，进度与结果就看不见了）
        val btnDownload = Button(this)
        btnDownload.text = "下载 iperf3（约 135KB）"
        btnDownload.setOnClickListener {
            tvResult.text = "正在下载 iperf3（约 135KB）…"
            downloadIperf3 { bin, err ->
                tvResult.text = if (bin != null) {
                    "iperf3 已下载并验过哈希，可以开始测了"
                } else {
                    err ?: "下载失败，请检查网络后重试"
                }
            }
        }
        layout.addView(btnDownload)
        val btnStart = Button(this)
        btnStart.text = "开始测"
        btnStart.setOnClickListener {
            val host = etHost.text.toString()
            val port = etPort.text.toString().toIntOrNull() ?: BandwidthTest.DEFAULT_PORT
            val err = BandwidthTest.validateTarget(host, port)
            if (err != null) { toast(err); return@setOnClickListener }
            tvResult.text = "正在测…"
            Thread {
                val bin = installedIperf3()
                val text = if (bin == null) {
                    "还没下载 iperf3：点“下载 iperf3”先下好（约 135KB，" +
                        "下完验 SHA256 才用），或者用诊断页的 HTTP 测速"
                } else {
                    try {
                        val args = ArrayList<String>()
                        args.add(bin.absolutePath)
                        args.addAll(
                            BandwidthTest.clientArgs(
                                host, port, BandwidthTest.DEFAULT_SECONDS,
                                cbUdp.isChecked, cbDown.isChecked
                            )
                        )
                        val proc = ProcessBuilder(args)
                            .redirectErrorStream(true).start()
                        val finished = proc.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
                        if (!finished) {
                            proc.destroyForcibly()
                            "测速超时（服务器没响应）"
                        } else {
                            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
                            val r = BandwidthTest.parseJsonResult(
                                out, if (cbDown.isChecked) "down" else "up"
                            )
                            BandwidthTest.displayText(r, cbUdp.isChecked)
                        }
                    } catch (e: Exception) {
                        "测速失败：" + (e.message ?: e.toString())
                    }
                }
                runOnUiThread { tvResult.text = text }
            }.start()
        }
        layout.addView(btnStart)
        val btnServer = Button(this)
        btnServer.text = "启动服务端（端口 5201，只接一次测完就退）"
        btnServer.setOnClickListener {
            Thread {
                val bin = installedIperf3()
                if (bin == null) {
                    runOnUiThread { toast("先点“下载 iperf3”下好再启动服务端") }
                    return@Thread
                }
                try {
                    iperfServerProcess?.destroyForcibly()
                    val args = ArrayList<String>()
                    args.add(bin.absolutePath)
                    args.addAll(BandwidthTest.serverArgs(BandwidthTest.DEFAULT_PORT))
                    iperfServerProcess = ProcessBuilder(args)
                        .redirectErrorStream(true).start()
                    runOnUiThread {
                        toast("iperf3 服务端已启动（端口 5201，只接一次测完就退）")
                    }
                } catch (e: Exception) {
                    runOnUiThread { toast("服务端启动失败：" + (e.message ?: "")) }
                }
            }.start()
        }
        layout.addView(btnServer)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("带宽测试")
            .setView(layout)
            .setNegativeButton("关闭", null)
            )
    }

    // ---- v2.3.4 追加：每代理单独指定 DNS ----
    private fun showPerProxyDnsDialog() {
        val names = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        if (names.isEmpty()) { toast("还没有节点，先导入订阅"); return }
        val perProxy = CustomDns.parsePerProxy(prefs.getString(CustomDns.PREF_PER_PROXY, null))
        val items = names.map { n ->
            val own = perProxy[n]
            if (own == null) n else "$n（已设 ${own.kind.label}）"
        }.toTypedArray()
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("每代理单独指定 DNS")
            .setMessage("给某个节点单独设 DNS：选中它时用它的 DNS，没设就用全局 DNS。")
            .setItems(items) { _, which ->
                showPerProxyDnsEdit(names[which], perProxy[names[which]])
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun showPerProxyDnsEdit(node: String, cur: CustomDns.DnsSetting?) {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val rg = RadioGroup(this)
        val kinds = arrayOf("DoH", "DoT", "明文")
        val curKind = cur?.kind?.name ?: "DOH"
        for (k in kinds) {
            val rb = android.widget.RadioButton(this)
            rb.text = k
            rb.isChecked = (k == curKind) || (k == "DoH" && curKind == "DOH")
            rg.addView(rb)
        }
        layout.addView(rg)
        val et = EditText(this)
        et.hint = "每行一个地址"
        et.setText(cur?.servers?.joinToString("\n") ?: "")
        layout.addView(et)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("节点「$node」的 DNS")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val checked = rg.checkedRadioButtonId
                val kind = if (checked >= 0) {
                    when ((rg.findViewById<android.widget.RadioButton>(checked)).text.toString()) {
                        "DoT" -> "DOT"
                        "明文" -> "PLAIN"
                        else -> "DOH"
                    }
                } else "DOH"
                val setting = CustomDns.parse(kind, et.text.toString())
                if (setting == null || setting.servers.isEmpty()) {
                    // 清空 = 删掉该节点的单独 DNS
                    val map = LinkedHashMap(CustomDns.parsePerProxy(prefs.getString(CustomDns.PREF_PER_PROXY, null)))
                    map.remove(node)
                    prefs.edit().putString(CustomDns.PREF_PER_PROXY, CustomDns.perProxyToStored(map)).apply()
                    toast("已清除该节点的单独 DNS，改用全局 DNS")
                    return@setPositiveButton
                }
                val errs = CustomDns.validate(setting)
                if (errs.isNotEmpty()) { toast(errs[0]); return@setPositiveButton }
                val map = LinkedHashMap(CustomDns.parsePerProxy(prefs.getString(CustomDns.PREF_PER_PROXY, null)))
                map[node] = setting
                prefs.edit().putString(CustomDns.PREF_PER_PROXY, CustomDns.perProxyToStored(map)).apply()
                toast("已保存，切到「$node」时用这个 DNS（重启代理生效）")
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.3.4 追加：流量阈值自动切节点 ----
    private fun showThresholdDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val et = EditText(this)
        et.hint = "MB 数，如 500；填 0 表示关闭"
        et.setText(prefs.getLong(TrafficThreshold.PREF_THRESHOLD_MB, 0L).toString())
        layout.addView(et)
        val tv = TextView(this)
        tv.text = TrafficThreshold.thresholdText(prefs.getLong(TrafficThreshold.PREF_THRESHOLD_MB, 0L))
        tv.setPadding(0, 16, 0, 0)
        layout.addView(tv)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("流量阈值自动切节点")
            .setMessage("单个节点今天用满阈值就自动换用量最少的节点。")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val mb = et.text.toString().toLongOrNull() ?: 0L
                prefs.edit().putLong(
                    TrafficThreshold.PREF_THRESHOLD_MB,
                    TrafficThreshold.clampThresholdMb(mb)
                ).apply()
                toast("已保存：" + TrafficThreshold.thresholdText(TrafficThreshold.clampThresholdMb(mb)))
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.3.4 追加：泄漏 / 解锁健康检查 ----
    private fun showLeakDialog() {
        val tv = TextView(this)
        tv.text = "正在检查…"
        tv.setPadding(48, 24, 48, 24)
        val sv = android.widget.ScrollView(this)
        sv.addView(tv)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("泄漏 / 解锁健康检查")
            .setView(sv)
            .setPositiveButton("知道了", null)
            )
        Thread {
            val report = runLeakCheck()
            val extra = ExitAlign.alignSummary(report.ipCountry, MiniVpnService.running)
            runOnUiThread {
                tv.text = report.summary() + "\n\n" +
                    "出口 IP：" + (report.exitIp ?: "查不到") + "\n" +
                    "出口地区：" + LeakCheck.countryName(report.ipCountry) + "\n" +
                    "DNS 地区：" + LeakCheck.countryName(report.dnsCountry) + "\n" +
                    "IPv6：" + (if (report.hasIpv6) "本机有 IPv6 地址" else "本机没有 IPv6 地址") + "\n" +
                    report.serviceRegions.entries.joinToString("\n") { (k, v) ->
                        "$k 眼里：" + LeakCheck.countryName(v)
                    } + "\n\n" + extra
            }
        }.start()
    }

    private fun runLeakCheck(): LeakCheck.Report {
        var exitIp: String? = null
        var ipCountry: String? = null
        var dnsCountry: String? = null
        val services = LinkedHashMap<String, String?>()
        try {
            val ipJson = httpGet(LeakCheck.URL_IP_API, 8000)
            val parsed = LeakCheck.parseIpApi(ipJson)
            exitIp = parsed.first
            ipCountry = parsed.second
        } catch (ignored: Exception) {
        }
        try {
            dnsCountry = LeakCheck.parseCfTrace(httpGet(LeakCheck.URL_CF_TRACE, 8000))
        } catch (ignored: Exception) {
        }
        try {
            val loc = httpHeadLocation(LeakCheck.URL_GOOGLE, 8000)
            services["Google"] = LeakCheck.parseGoogleRedirect(loc)
                ?: httpHeaderCountry(LeakCheck.URL_GOOGLE, 8000)
        } catch (ignored: Exception) {
            services["Google"] = null
        }
        try {
            val html = httpGet(LeakCheck.URL_YOUTUBE, 8000, 200 * 1024)
            services["YouTube"] = LeakCheck.parseYoutubeCountry(html)
                ?: httpHeaderCountry(LeakCheck.URL_YOUTUBE, 8000)
        } catch (ignored: Exception) {
            services["YouTube"] = null
        }
        try {
            services["ChatGPT"] = httpHeaderCountry(LeakCheck.URL_CHATGPT, 8000)
        } catch (ignored: Exception) {
            services["ChatGPT"] = null
        }
        var hasIpv6 = false
        try {
            val ifs = java.net.NetworkInterface.getNetworkInterfaces()
            while (ifs.hasMoreElements()) {
                val addrs = ifs.nextElement().inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is java.net.Inet6Address && !a.isLoopbackAddress &&
                        !a.isLinkLocalAddress
                    ) hasIpv6 = true
                }
            }
        } catch (ignored: Exception) {
        }
        return LeakCheck.buildReport(exitIp, ipCountry, dnsCountry, hasIpv6, services)
    }

    private fun httpGet(url: String, timeoutMs: Int, maxBytes: Int = 64 * 1024): String? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "JCGo")
            if (conn.responseCode !in 200..399) return null
            val bytes = conn.inputStream.readBytes()
            val cut = if (bytes.size > maxBytes) bytes.copyOf(maxBytes) else bytes
            String(cut, Charsets.UTF_8)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpHeadLocation(url: String, timeoutMs: Int): String? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = false
            conn.requestMethod = "GET"
            conn.responseCode
            conn.getHeaderField("Location")
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpHeaderCountry(url: String, timeoutMs: Int): String? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            conn.responseCode
            conn.getHeaderField("cf-ipcountry")?.takeIf { it.length == 2 }?.uppercase()
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    // ---- v2.3.4 追加：场景预设一键切 ----
    private fun showPresetDialog() {
        val presets = ScenePresets.all()
        val labels = presets.map { it.label + "：" + it.desc }.toTypedArray()
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("场景预设")
            .setItems(labels) { _, which ->
                val cfg = ScenePresets.configFor(presets[which])
                val e = prefs.edit()
                    .putString("mode", cfg.mode)
                    .putBoolean(RoutingRules.PREF_AD_BLOCK, cfg.adBlock)
                if (cfg.dnsKind != null) {
                    e.putString("dns_kind", cfg.dnsKind)
                    e.putString("dns_servers", cfg.dnsServers)
                }
                if (cfg.gameBoost) e.putBoolean(GameBoost.PREF_ACTIVE, true)
                e.apply()
                toast(cfg.note + "，重启代理后生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.3.4 追加：链式代理 ----
    private fun showChainDialog() {
        val names = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        if (names.isEmpty()) { toast("还没有节点，先导入订阅"); return }
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val et = EditText(this)
        et.hint = "一行一个节点名，顺序就是链的顺序（第 1 个是入口，最后 1 个是落地）"
        et.setText(ProxyChain.parseStored(prefs.getString(ProxyChain.PREF_CHAIN, null)).joinToString("\n"))
        et.minLines = 3
        layout.addView(et)
        val tv = TextView(this)
        tv.text = "如：机场入口 → 自建 VPS 落地。网站看到的是落地节点的 IP。"
        tv.setPadding(0, 16, 0, 0)
        layout.addView(tv)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("链式代理")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                val chain = et.text.toString().split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                if (chain.isEmpty()) {
                    prefs.edit().remove(ProxyChain.PREF_CHAIN).apply()
                    toast("已清除链式代理")
                    return@setPositiveButton
                }
                val errs = ProxyChain.validate(chain, names)
                if (errs.isNotEmpty()) { toast(errs[0]); return@setPositiveButton }
                prefs.edit().putString(ProxyChain.PREF_CHAIN, ProxyChain.toStored(chain)).apply()
                toast("链已保存：" + ProxyChain.displayText(chain) + "，重启代理生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.3.4 追加：SSID 自动开关 ----
    private fun showSsidDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val et = EditText(this)
        et.hint = "家里 Wi-Fi 名字，多个用逗号分隔"
        et.setText(prefs.getString(SsidAuto.PREF_HOME_SSIDS, "") ?: "")
        layout.addView(et)
        val cbHomeOff = CheckBox(this)
        cbHomeOff.text = "到家连上家里 Wi-Fi 自动关代理"
        cbHomeOff.isChecked = prefs.getBoolean(SsidAuto.PREF_HOME_OFF, false)
        layout.addView(cbHomeOff)
        val cbAwayOn = CheckBox(this)
        cbAwayOn.text = "出门（离开家里 Wi-Fi）自动开代理"
        cbAwayOn.isChecked = prefs.getBoolean(SsidAuto.PREF_AWAY_ON, false)
        layout.addView(cbAwayOn)
        val tv = TextView(this)
        tv.text = "读当前 Wi-Fi 名字要位置权限，没给权限时本功能不可用。手动点过开关后 10 分钟内不自动动。"
        tv.setPadding(0, 16, 0, 0)
        layout.addView(tv)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("SSID 自动开关")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit()
                    .putString(SsidAuto.PREF_HOME_SSIDS, et.text.toString())
                    .putBoolean(SsidAuto.PREF_HOME_OFF, cbHomeOff.isChecked)
                    .putBoolean(SsidAuto.PREF_AWAY_ON, cbAwayOn.isChecked)
                    .apply()
                toast("已保存")
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.3.4 追加：订阅更新差异 ----
    private fun showSubDiffDialog() {
        val text = prefs.getString(SubDiff.PREF_LAST_DIFF, null)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("上次订阅更新差异")
            .setMessage(text ?: "还没有更新记录（自动更新成功后这里会记一笔改了啥）")
            .setPositiveButton("知道了", null)
            )
    }

    // ---- v2.3.4 追加：节点备注与搜索 ----
    private fun showNodeNotesDialog() {
        val names = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        if (names.isEmpty()) { toast("还没有节点，先导入订阅"); return }
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val etSearch = EditText(this)
        etSearch.hint = "搜节点名或备注"
        layout.addView(etSearch)
        val tv = TextView(this)
        tv.text = "点“搜索”列出匹配的节点，点一个节点就能写备注；故障转移组的成员顺序在下面改。"
        tv.setPadding(0, 16, 0, 0)
        layout.addView(tv)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("节点备注与搜索")
            .setView(layout)
            .setPositiveButton("搜索") { _, _ ->
                val notes = NodeNotes.parseNotes(prefs.getString(NodeNotes.PREF_NOTES, null))
                val found = NodeNotes.search(names, notes, etSearch.text.toString())
                if (found.isEmpty()) { toast("没搜到"); return@setPositiveButton }
                val items = found.map { NodeNotes.displayText(it, notes) }.toTypedArray()
                SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
                    .setTitle("搜到 " + found.size + " 个")
                    .setItems(items) { _, which ->
                        showEditNoteDialog(found[which])
                    }
                    .setNegativeButton("取消", null)
                    )
            }
            .setNeutralButton("改转移组顺序") { _, _ -> showFallbackOrderDialog(names) }
            .setNegativeButton("取消", null)
            )
    }

    private fun showEditNoteDialog(node: String) {
        val notes = NodeNotes.parseNotes(prefs.getString(NodeNotes.PREF_NOTES, null))
        val et = EditText(this)
        et.hint = "给「$node」写一句备注，留空就是删掉备注"
        et.setText(notes[node] ?: "")
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("节点备注")
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                val updated = NodeNotes.setNote(notes, node, et.text.toString())
                prefs.edit().putString(NodeNotes.PREF_NOTES, NodeNotes.notesToStored(updated)).apply()
                toast("备注已保存")
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun showFallbackOrderDialog(names: List<String>) {
        val existing = ProxyGroups.parseStored(prefs.getString("custom_groups", null), names)
        val fallback = existing.firstOrNull { it.type == ProxyGroups.Type.FALLBACK }
        if (fallback == null) {
            toast("还没有故障转移组，先在“策略组”里建一个 fallback 组")
            return
        }
        val et = EditText(this)
        et.hint = "一行一个节点名，顺序就是优先级（排前面的先试）"
        et.setText(fallback.members.joinToString("\n"))
        et.minLines = 3
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("故障转移组优先级：" + fallback.name)
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                val members = et.text.toString().split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                val def = ProxyGroups.GroupDef(fallback.name, fallback.type, members)
                val errs = ProxyGroups.validate(def, names)
                if (errs.isNotEmpty()) { toast(errs[0]); return@setPositiveButton }
                val updated = existing.map { if (it.name == fallback.name) def else it }
                prefs.edit().putString("custom_groups", ProxyGroups.toStored(updated)).apply()
                toast("优先级已保存，下次开启代理时生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.3.4 追加：游戏直连规则 ----
    private fun showGameDirectDialog() {
        val games = installedGames()
        if (games.isEmpty()) {
            toast("没找到已安装的游戏（或拿不到应用列表）")
            return
        }
        val labels = games.map { it.second + "\n" + it.first }.toTypedArray()
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("给游戏加直连规则")
            .setMessage("点一个游戏就问要不要加直连（PROCESS-NAME,包名,DIRECT），游戏流量不走代理。")
            .setItems(labels) { _, which ->
                val pkg = games[which].first
                val rule = GameRulePrompt.directRuleFor(pkg) ?: return@setItems
                SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
                    .setTitle(games[which].second)
                    .setMessage(GameRulePrompt.promptText(pkg) + "\n\n规则：" + rule)
                    .setPositiveButton("加直连") { _, _ ->
                        val cur = ConnRuleBuilder.parseStored(
                            prefs.getString(ConnRuleBuilder.PREF_CUSTOM_RULES, null)
                        )
                        val updated = ConnRuleBuilder.addRule(cur, rule)
                        prefs.edit().putString(
                            ConnRuleBuilder.PREF_CUSTOM_RULES,
                            ConnRuleBuilder.toStored(updated)
                        ).apply()
                        toast("已加直连规则，重启代理后生效")
                    }
                    .setNegativeButton("不加", null)
                    )
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 已安装的游戏列表（包名，显示名）。 */
    private fun installedGames(): List<Pair<String, String>> {
        return try {
            val pm = packageManager
            val apps = pm.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
            val out = ArrayList<Pair<String, String>>()
            for (a in apps) {
                if (a.category == android.content.pm.ApplicationInfo.CATEGORY_GAME) {
                    out.add(Pair(a.packageName, pm.getApplicationLabel(a).toString()))
                }
            }
            out.sortBy { it.second }
            out.take(50)
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ---- v2.3.4 新加⑤：本地网络 ----
    private fun showNetInfoDialog() {
        val snap = currentNetSnapshot()
        val lastDiff = prefs.getString(SubDiff.PREF_LAST_DIFF, null)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("本地网络")
            .setMessage(
                snap.displayText() +
                    "\n\n网络变化时主界面会提醒一次（Wi-Fi 换了、切到流量、断网）。"
            )
            .setPositiveButton("知道了", null)
            )
    }

    private fun currentNetSnapshot(): NetInfo.Snapshot {
        var ssid: String? = null
        var localIp: String? = null
        var type = "NONE"
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val info = cm.activeNetworkInfo
            if (info != null && info.isConnected) {
                type = if (info.type == android.net.ConnectivityManager.TYPE_WIFI) "WIFI" else "MOBILE"
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            val wifiInfo = wm.connectionInfo
            if (wifiInfo != null && wifiInfo.ssid != null && wifiInfo.ssid != "<unknown ssid>") {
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
        var dns: String? = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val props = cm.getLinkProperties(cm.activeNetwork)
            val servers = props?.dnsServers?.map { it.hostAddress } ?: emptyList()
            if (servers.isNotEmpty()) dns = servers.joinToString("、")
        } catch (ignored: Exception) {
        }
        return NetInfo.Snapshot(ssid, localIp, gateway, dns, type)
    }

    // ---- v2.3.4 新加⑥：日志面板 ----
    private fun showLogDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val etFilter = EditText(this)
        etFilter.hint = "关键词筛选，留空看全部"
        layout.addView(etFilter)
        val tv = TextView(this)
        tv.text = loadLogText(null)
        tv.setPadding(0, 16, 0, 0)
        val sv = android.widget.ScrollView(this)
        sv.addView(tv)
        layout.addView(sv)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("日志面板（parse.log）")
            .setView(layout)
            .setPositiveButton("筛选") { _, _ ->
                tv.text = loadLogText(etFilter.text.toString())
            }
            .setNeutralButton("分享") { _, _ ->
                val text = LogPanel.shareText(
                    LogPanel.filter(
                        LogPanel.tailLines(File(filesDir, "parse.log"), LogPanel.MAX_LINES),
                        etFilter.text.toString()
                    )
                )
                val i = Intent(Intent.ACTION_SEND)
                i.type = "text/plain"
                i.putExtra(Intent.EXTRA_TEXT, text)
                startActivity(Intent.createChooser(i, "分享日志"))
            }
            .setNegativeButton("关闭", null)
            )
    }

    private fun loadLogText(keyword: String?): String {
        val lines = LogPanel.tailLines(File(filesDir, "parse.log"), LogPanel.MAX_LINES)
        val filtered = LogPanel.filter(lines, keyword)
        if (filtered.isEmpty()) return "没有日志（parse.log 为空或没筛到）"
        return filtered.joinToString("\n")
    }

    // ---- v2.3.4 新加④：TUN / 代理双模式 ----
    private fun showProxyModeDialog() {
        val cur = ProxyMode.modeFrom(prefs.getString(ProxyMode.PREF_MODE, null))
        val labels = arrayOf(
            ProxyMode.Mode.TUN.label + "（默认，全机流量都走代理）",
            ProxyMode.Mode.PROXY.label + "（本机 127.0.0.1:7890 端口）"
        )
        var sel = if (cur == ProxyMode.Mode.PROXY) 1 else 0
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("TUN / 代理双模式")
            .setMessage(ProxyMode.describe(ProxyMode.Mode.PROXY))
            .setSingleChoiceItems(labels, sel) { _, which -> sel = which }
            .setPositiveButton("保存") { _, _ ->
                prefs.edit().putString(
                    ProxyMode.PREF_MODE,
                    if (sel == 1) "proxy" else "tun"
                ).apply()
                toast(
                    if (sel == 1) "已切到代理模式：" + ProxyMode.proxyAddressText() + "，重启代理生效"
                    else "已切回 TUN 模式，重启代理生效"
                )
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.6.0：TUN MTU / IPv6 策略 / 健康检查 ----

    /** TUN MTU：自动（1400）/ 1500 / 1400 / 1280，存 tun_mtu（0=自动）。 */
    private fun showTunMtuDialog() {
        val options = intArrayOf(0, 1500, 1400, 1280)
        val labels = arrayOf("自动（1400）", "1500", "1400", "1280")
        var sel = 0
        val cur = prefs.getInt("tun_mtu", 0)
        for (i in options.indices) if (options[i] == cur) sel = i
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("TUN MTU")
            .setMessage("5G/PPPoE/嵌套隧道下大 MTU 会触发 PMTU 黑洞（网页能开文字、大图视频一直转圈），降到 1400 或 1280 就好。改完重启代理生效。")
            .setSingleChoiceItems(labels, sel) { _, which -> sel = which }
            .setPositiveButton("保存") { _, _ ->
                prefs.edit().putInt("tun_mtu", options[sel]).apply()
                toast("MTU 已设为" + labels[sel] + "，重启代理生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    /** IPv6 策略：0=自动（当前行为，不用 IPv6）/ 1=禁用 / 2=偏好 IPv4。 */
    private fun showIpv6ModeDialog() {
        val labels = arrayOf(
            "自动（当前行为：核心与 DNS 都不用 IPv6）",
            "禁用 IPv6（IPv6 流量也吸进 TUN 丢掉，不直连泄漏）",
            "偏好 IPv4（核心可用 IPv6，DNS 只解析 A 记录、连接优先走 IPv4）"
        )
        var sel = prefs.getInt("ipv6_mode", 0).coerceIn(0, 2)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("IPv6 策略")
            .setMessage("无纯净双栈节点时，禁用或偏好 IPv4 可防止 5G 下发的原生 IPv6 绕过代理、或 AAAA 解析超时拖慢打开速度。改完重启代理生效。")
            .setSingleChoiceItems(labels, sel) { _, which -> sel = which }
            .setPositiveButton("保存") { _, _ ->
                prefs.edit().putInt("ipv6_mode", sel).apply()
                toast("IPv6 策略已保存，重启代理生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 健康检查：容差（30/50/80/120ms）+ lazy 开关，写进 url-test 组配置。 */
    private fun showHealthCheckDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val tolerances = intArrayOf(30, 50, 80, 120)
        var tolIdx = 1
        val curTol = prefs.getInt("health_tolerance", 50)
        for (i in tolerances.indices) if (tolerances[i] == curTol) tolIdx = i
        val tvTol = TextView(this)
        tvTol.text = "容差：差值小于它不切换（防抖动），当前 " + tolerances[tolIdx] + "ms（点这里换）"
        tvTol.setPadding(0, 0, 0, 24)
        tvTol.setOnClickListener {
            tolIdx = (tolIdx + 1) % tolerances.size
            tvTol.text = "容差：差值小于它不切换（防抖动），当前 " + tolerances[tolIdx] + "ms（点这里换）"
        }
        layout.addView(tvTol)
        val cbLazy = CheckBox(this)
        cbLazy.text = "lazy：组里没活跃流量时不测速（省电，默认开）"
        cbLazy.isChecked = prefs.getBoolean("health_lazy", true)
        layout.addView(cbLazy)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("健康检查（容差/lazy）")
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit()
                    .putInt("health_tolerance", tolerances[tolIdx])
                    .putBoolean("health_lazy", cbLazy.isChecked)
                    .apply()
                toast("健康检查已保存，重启代理生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    /**
     * 自启动管理：各家 ROM 的入口不一样，按常见机型逐个试，打不开就退到
     * 应用信息页（自启动开关一般就在那一页上）。App 只能带路，不能代劳。
     */
    private fun openAutostartSettings() {
        val candidates = listOf(
            // 小米 / 红米
            "com.miui.securitycenter" to
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
            // 华为 / 荣耀
            "com.huawei.systemmanager" to
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            // OPPO / 一加（ColorOS）
            "com.coloros.oppoguardelf" to
                "com.coloros.oppoguardelf.StartupAppListActivity",
            "com.oppo.safe" to
                "com.oppo.safe.permission.startup.StartupAppListActivity",
            // vivo / iQOO
            "com.iqoo.secure" to
                "com.iqoo.secure.safeguard.PurviewTabActivity",
            "com.vivo.permissionmanager" to
                "com.vivo.permissionmanager.activity.PurviewTabActivity",
            // 一加（氢 OS）
            "com.oneplus.security" to
                "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"
        )
        for ((pkg, cls) in candidates) {
            try {
                val i = Intent()
                i.setClassName(pkg, cls)
                startActivity(i)
                return
            } catch (ignored: Exception) {
            }
        }
        // 都打不开：退到应用信息页，用户在那页找“自启动”。
        try {
            val i = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + packageName)
            )
            startActivity(i)
        } catch (ignored: Exception) {
            toast("打不开自启动设置，请手动去设置 → 应用 → JCGo 里找")
        }
    }

    /** 电池优化设“不受限”：系统弹框由用户自己点，允许后锁屏也不杀服务。 */
    private fun openBatteryOptimizationSettings() {
        try {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            i.data = Uri.parse("package:" + packageName)
            startActivity(i)
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (ignored: Exception) {
                toast("打不开电池优化设置，请手动去设置 → 电池里找")
            }
        }
    }

    // ---- v2.3.4 并入：局域网同步 ----
    private var lanSyncServer: LanSync.Server? = null

    private fun showLanSyncDialog() {
        val snap = currentNetSnapshot()
        val enabled = prefs.getBoolean(LanSync.PREF_ENABLED, false)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val etTarget = EditText(this)
        etTarget.hint = "对方设备的局域网 IP，如 192.168.1.5"
        layout.addView(etTarget)
        val tv = TextView(this)
        tv.text = "本机 IP：" + (snap.localIp ?: "未知") + "（同一 Wi-Fi 下才能同步）\n" +
            "同步内容：订阅链接、当前节点、分流模式、自建规则。不同步密码。\n" +
            "iCloud：安卓上没有 iCloud，这部分做不了。"
        tv.setPadding(0, 16, 0, 0)
        layout.addView(tv)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("局域网同步")
            .setView(layout)
            .setPositiveButton(if (enabled) "关闭同步服务" else "开启同步服务") { _, _ ->
                if (enabled) {
                    try { lanSyncServer?.stop() } catch (ignored: Exception) { }
                    lanSyncServer = null
                    prefs.edit().putBoolean(LanSync.PREF_ENABLED, false).apply()
                    toast("局域网同步服务已关闭")
                } else {
                    val bindIp = snap.localIp
                    if (bindIp.isNullOrBlank()) { toast("本机 IP 未知，连上 Wi-Fi 再开"); return@setPositiveButton }
                    val server = LanSync.Server(bindIp, LanSync.DEFAULT_PORT) { payload ->
                        val e = prefs.edit()
                            .putString("mode", RoutingRules.normalizeMode(payload.mode))
                            .putString("selected_node", payload.selectedNode)
                            .putString(ConnRuleBuilder.PREF_CUSTOM_RULES, payload.customRules)
                        e.apply()
                        runOnUiThread {
                            toast("收到「${payload.device}」的同步：${payload.subUrls.size} 条订阅，节点 ${payload.selectedNode}")
                        }
                        "{\"ok\":true}"
                    }
                    if (server.start()) {
                        lanSyncServer = server
                        prefs.edit().putBoolean(LanSync.PREF_ENABLED, true).apply()
                        toast("同步服务已开：$bindIp:${LanSync.DEFAULT_PORT}")
                    } else {
                        toast("同步服务启动失败（端口被占或没连 Wi-Fi）")
                    }
                }
            }
            .setNeutralButton("推送配置给对方") { _, _ ->
                val target = etTarget.text.toString()
                val err = LanSync.validateTarget(target, LanSync.DEFAULT_PORT)
                if (err != null) { toast(err); return@setNeutralButton }
                Thread {
                    val payload = LanSync.Payload(
                        android.os.Build.MODEL ?: "JCGo",
                        SubStore.list(prefs).map { it.url },
                        prefs.getString("selected_node", "") ?: "",
                        RoutingRules.normalizeMode(prefs.getString("mode", null)),
                        prefs.getString(ConnRuleBuilder.PREF_CUSTOM_RULES, "") ?: "",
                        System.currentTimeMillis()
                    )
                    val resp = LanSync.push(target, LanSync.DEFAULT_PORT, payload, 8000)
                    runOnUiThread {
                        toast(if (resp != null) "已推送给 $target" else "推送失败（对方没开同步服务或 IP 不对）")
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.3.4 并入：规则源与 lite 版 ----
    private fun showRuleSourceDialog() {
        val sources = RuleSources.allSources()
        val labels = sources.map { it.label }.toTypedArray()
        var sel = sources.indexOfFirst { it.id == prefs.getString(RuleSources.PREF_SOURCE, "meta") }
            .coerceAtLeast(0)
        val lite = prefs.getBoolean(RuleSources.PREF_LITE, false)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val cbLite = CheckBox(this)
        cbLite.text = "lite 版（规则只含 CN / JP 分类，给老机器省内存）"
        cbLite.isChecked = lite
        layout.addView(cbLite)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("规则源")
            .setSingleChoiceItems(labels, sel) { _, which -> sel = which }
            .setView(layout)
            .setPositiveButton("保存") { _, _ ->
                prefs.edit()
                    .putString(RuleSources.PREF_SOURCE, sources[sel].id)
                    .putBoolean(RuleSources.PREF_LITE, cbLite.isChecked)
                    .apply()
                toast("已保存：" + sources[sel].label + if (cbLite.isChecked) " + lite 版" else "")
            }
            .setNeutralButton("检查规则更新") { _, _ ->
                // v2.3.5：规则订阅下载已接线，点这里立即检查一次（不用等每天的闹钟）
                checkRuleUpdateNow()
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 立即检查一次规则更新（手动触发，不用等每天的闹钟）。 */
    private fun checkRuleUpdateNow() {
        val i = Intent(this, RuleUpdateService::class.java)
        i.putExtra(RuleUpdateService.EXTRA_FORCE, true)
        try {
            startForegroundService(i)
            toast("正在检查规则更新，好了会通知你")
        } catch (e: Exception) {
            toast("启动规则更新失败：" + (e.message ?: ""))
        }
    }

    // ---- v2.3.5：按时间段换节点（编辑时间段，闹钟到点自动切） ----
    private fun showTimeSlotsDialog() {
        val et = EditText(this)
        et.hint = "一行一个，如 480-1080|节点A（480=08:00，开始>结束表示跨夜）"
        et.setText(prefs.getString("time_slots", "") ?: "")
        et.minLines = 3
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("按时间段换节点")
            .setMessage("到了时间段就自动切到对应节点（走系统闹钟，主界面关了也能切）。" +
                "一行一个“开始分钟-结束分钟|节点名”，分钟是当天 0–1439，" +
                "开始比结束大表示跨夜，如 1320-420|节点B。没给精确闹钟权限时可能晚几分钟。")
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                val text = et.text.toString()
                val slots = SlotAlarm.parseSlots(text)
                prefs.edit().putString("time_slots", text).apply()
                // 保存后立即按新时间段排闹钟；没设时间段就取消
                SlotScheduler.schedule(this)
                toast(
                    if (slots.isEmpty()) "已清空时间段，自动换节点已关"
                    else "已保存 " + slots.size + " 个时间段，到点自动切节点"
                )
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.3.5：配置云同步（WebDAV） ----
    private fun showWebdavDialog() {
        val (savedUrl, savedUser, savedPass) = WebdavSyncRunner.loadCreds(this)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val etUrl = EditText(this)
        etUrl.hint = "WebDAV 地址（必须是 https:// 开头）"
        etUrl.setText(savedUrl ?: "")
        layout.addView(etUrl)
        val etUser = EditText(this)
        etUser.hint = "WebDAV 账号"
        etUser.setText(savedUser ?: "")
        layout.addView(etUser)
        val etPass = EditText(this)
        etPass.hint = "WebDAV 密码"
        etPass.setText(savedPass ?: "")
        layout.addView(etPass)
        val etSyncPass = EditText(this)
        etSyncPass.hint = "同步密码（加密同步内容用，自己设一个，恢复时也要它）"
        layout.addView(etSyncPass)
        val tvResult = TextView(this)
        tvResult.text = "同步订阅（名 + 链接）与设置（模式 + 当前节点），不走第三方中转。" +
            "上传前校验、下载后校验；下载恢复会替换本机全部订阅，之后自动重新拉取。"
        tvResult.setPadding(0, 16, 0, 0)
        layout.addView(tvResult)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("配置云同步（WebDAV）")
            .setView(layout)
            .setPositiveButton("上传") { _, _ ->
                val url = etUrl.text.toString()
                val user = etUser.text.toString()
                val pass = etPass.text.toString()
                val syncPass = etSyncPass.text.toString()
                val errs = SyncShare.validateWebdav(url, user, pass)
                if (errs.isNotEmpty()) { toast(errs[0]); return@setPositiveButton }
                if (syncPass.isBlank()) { toast("请填同步密码"); return@setPositiveButton }
                WebdavSyncRunner.saveCreds(this, url, user, pass)
                tvResult.text = "正在上传…"
                WebdavSyncRunner.uploadAsync(this, syncPass) { r ->
                    runOnUiThread { tvResult.text = r.message }
                }
            }
            .setNeutralButton("下载并恢复") { _, _ ->
                val url = etUrl.text.toString()
                val user = etUser.text.toString()
                val pass = etPass.text.toString()
                val syncPass = etSyncPass.text.toString()
                val errs = SyncShare.validateWebdav(url, user, pass)
                if (errs.isNotEmpty()) { toast(errs[0]); return@setNeutralButton }
                if (syncPass.isBlank()) { toast("请填同步密码"); return@setNeutralButton }
                WebdavSyncRunner.saveCreds(this, url, user, pass)
                tvResult.text = "正在下载…"
                WebdavSyncRunner.downloadAsync(this, syncPass) { r ->
                    runOnUiThread {
                        if (!r.ok || r.json == null) {
                            tvResult.text = r.message
                            return@runOnUiThread
                        }
                        val subs = WebdavSyncRunner.parseSubs(r.json)
                        val settings = WebdavSyncRunner.parseSettings(r.json)
                        if (subs.isEmpty()) {
                            tvResult.text = "云端同步数据里没有订阅，没恢复任何东西"
                            return@runOnUiThread
                        }
                        // 恢复：替换本机全部订阅（名 + 链接），设置只恢复模式与当前节点，
                        // 然后走订阅自动更新把节点内容重新拉下来
                        val count = prefs.getInt("sub_count", 0)
                        for (i in count - 1 downTo 0) {
                            try { SubStore.remove(prefs, filesDir, i) } catch (ignored: Exception) { }
                        }
                        for (s in subs) {
                            try { SubStore.add(prefs, filesDir, s.name, s.url, "") } catch (ignored: Exception) { }
                        }
                        // 当前订阅切到第 0 条（同步 sub_current 与 sub_url，
                        // 否则下次自动更新还会去拉恢复前的旧链接）
                        try { SubStore.setCurrent(prefs, filesDir, 0) } catch (ignored: Exception) { }
                        val mode = settings["mode"]
                        if (!mode.isNullOrBlank()) {
                            prefs.edit().putString("mode", RoutingRules.normalizeMode(mode)).apply()
                        }
                        val node = settings["selected_node"]
                        if (!node.isNullOrBlank()) {
                            prefs.edit().putString("selected_node", node).apply()
                        }
                        tvResult.text = "已恢复 " + subs.size + " 条订阅，正在重新拉取节点…"
                        try {
                            startForegroundService(Intent(this, SubUpdateService::class.java))
                        } catch (ignored: Exception) {
                        }
                    }
                }
            }
            .setNegativeButton("关闭", null)
            )
    }

    // ---- v2.3.5：分应用流量排行（系统 UID 统计） ----
    private fun showAppTrafficDialog() {
        val tv = TextView(this)
        tv.setPadding(48, 24, 48, 24)
        tv.text = "正在读系统统计…"
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("分应用流量排行（今天）")
            .setView(tv)
            .setPositiveButton("刷新") { _, _ ->
                showAppTrafficDialog()
            }
            .setNeutralButton("去开启用量访问权限") { _, _ ->
                try {
                    startActivity(PerAppTrafficReader.usageAccessIntent())
                } catch (e: Exception) {
                    toast("打不开系统设置，请手动去设置里搜“用量访问权限”")
                }
            }
            .setNegativeButton("关闭", null)
            )
        Thread {
            val result = PerAppTrafficReader.readToday(this)
            val text = PerAppTraffic.displayText(result) +
                if (result.note.isNotEmpty()) "\n" + result.note else ""
            runOnUiThread { tv.text = text }
        }.start()
    }

    // ---- v2.3.4 新加①：订阅合成 ----
    private fun showSubRewriteDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 24)
        val etProto = EditText(this)
        etProto.hint = "只留这些协议，逗号分隔，留空不限，如 vless,hy2"
        layout.addView(etProto)
        val etRegion = EditText(this)
        etRegion.hint = "只留这些地区码，逗号分隔，留空不限，如 US,JP"
        layout.addView(etRegion)
        val etPrefix = EditText(this)
        etPrefix.hint = "节点名前缀，留空不加，如 合成-"
        layout.addView(etPrefix)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("订阅合成（合并/过滤/重写）")
            .setMessage("把全部订阅合成一条干净的：按协议/地区过滤、重命名去重。")
            .setView(layout)
            .setPositiveButton("合成并保存") { _, _ ->
                Thread {
                    val subs = ArrayList<List<Map<String, Any?>>>()
                    val count = prefs.getInt("sub_count", 0)
                    for (i in 0 until count) {
                        try { subs.add(SubStore.proxiesAt(filesDir, i)) } catch (ignored: Exception) { }
                    }
                    if (subs.isEmpty()) {
                        try { subs.add(SubStore.loadProxies(prefs, filesDir)) } catch (ignored: Exception) { }
                    }
                    val merged = SubMerge.merge(subs)
                    val before = merged.proxies.size
                    val filter = SubRewrite.Filter(
                        etProto.text.toString().split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet(),
                        etRegion.text.toString().split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet(),
                        "", emptySet()
                    )
                    val filtered = SubRewrite.filter(merged.proxies, filter)
                    val rewritten = SubRewrite.rewriteNames(filtered, etPrefix.text.toString().ifEmpty { null })
                    val summary = SubRewrite.summaryText(before, filtered.size, rewritten.size)
                    val yaml = try {
                        org.yaml.snakeyaml.Yaml().dump(mapOf<String, Any?>("proxies" to rewritten))
                    } catch (e: Exception) {
                        null
                    }
                    runOnUiThread {
                        if (yaml == null) { toast("合成失败"); return@runOnUiThread }
                        SubStore.add(prefs, filesDir, "合成订阅", null, yaml)
                        toast(summary + "，已保存为新订阅“合成订阅”")
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            )
    }

    // ---- v2.3.4 新加③：内存实时读数 ----
    private fun showMemDialog() {
        val reading = MemStats.Reading(MemStats.readSelfMb(), -1)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("内存实时读数")
            .setMessage(
                MemStats.displayText(reading) + "\n\n" +
                    "App 自身是实测的 /proc 读数；核心进程的数要核心跑起来、拿到 pid 才能读，" +
                    "这里只给 App 自身。优化目标：合计压到 100MB 以内（现在基线约 147MB）。"
            )
            .setPositiveButton("知道了", null)
            )
    }

    private fun showTrafficCalendarDialog() {
        val days = TrafficStats.days(filesDir)
        if (days.isEmpty()) {
            toast("还没有流量记录（代理跑起来后才开始记）")
            return
        }
        var maxTotal = 1L
        for ((_, v) in days) {
            val t = v[0] + v[1]
            if (t > maxTotal) maxTotal = t
        }
        val sb = StringBuilder()
        for ((date, v) in days) {
            val total = v[0] + v[1]
            val bars = ((total * 20L / maxTotal).toInt()).coerceAtLeast(if (total > 0) 1 else 0)
            sb.append(date).append("  ")
                .append(TrafficStats.formatTotal(v[0], v[1])).append("\n")
            if (bars > 0) {
                sb.append("█".repeat(bars)).append("\n")
            }
        }
        val tv = TextView(this)
        tv.text = sb.toString().trim()
        tv.setPadding(48, 24, 48, 24)
        val sv = android.widget.ScrollView(this)
        sv.addView(tv)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("流量日历（最近 90 天）")
            .setView(sv)
            .setPositiveButton("知道了", null)
            )
    }

    // ---- 定时开关 ----

    /** 把保存的开关时间填到两个按钮上（08:00 / 23:00 这种格式）。 */
    private fun updateSchedButtons() {
        val onMin = prefs.getInt("sched_on_min", 8 * 60)
        val offMin = prefs.getInt("sched_off_min", 23 * 60)
        btnSchedOn.text = "开启时间：" + String.format("%02d:%02d", onMin / 60, onMin % 60)
        btnSchedOff.text = "关闭时间：" + String.format("%02d:%02d", offMin / 60, offMin % 60)
    }

    /** 弹时间选择器改开启/关闭时间，改完重新排闹钟。 */
    private fun pickSchedTime(isOn: Boolean) {
        val key = if (isOn) "sched_on_min" else "sched_off_min"
        val cur = prefs.getInt(key, if (isOn) 8 * 60 else 23 * 60)
        android.app.TimePickerDialog(
            this,
            { _, hour, minute ->
                prefs.edit().putInt(key, hour * 60 + minute).apply()
                updateSchedButtons()
                if (prefs.getBoolean("sched_enabled", false)) {
                    ScheduleManager.schedule(this)
                }
                toast("已保存")
            },
            cur / 60, cur % 60, true
        ).show()
    }

    // ---- 流量提醒 ----

    /** 把已保存的上限/阈值填进输入框（没设过就留空）。 */
    private fun loadTrafficAlertInputs() {
        val capGb = prefs.getFloat("traffic_cap_gb", 0f)
        if (capGb > 0) etCapGb.setText(capGb.toString())
        val threshold = prefs.getInt(
            "traffic_threshold_pct", TrafficAlert.DEFAULT_THRESHOLD_PCT
        )
        etThreshold.setText(threshold.toString())
    }

    /** 保存提醒设置：上限（GB）与阈值（%）。 */
    private fun saveTrafficAlert() {
        val capGb = etCapGb.text.toString().trim().toDoubleOrNull()
        if (capGb == null || capGb <= 0) {
            toast("上限填个大于 0 的数字（GB），比如 100")
            return
        }
        val threshold = etThreshold.text.toString().trim().toIntOrNull()
            ?: TrafficAlert.DEFAULT_THRESHOLD_PCT
        if (threshold < 1 || threshold > 100) {
            toast("阈值填 1–100 之间的整数")
            return
        }
        prefs.edit()
            .putFloat("traffic_cap_gb", capGb.toFloat())
            .putInt("traffic_threshold_pct", threshold)
            .apply()
        toast("提醒已保存：本月用到 $capGb GB 的 $threshold% 就提醒")
        refreshTraffic()
    }

    /** 更新提醒那行小字；到阈值就发通知（一个月只提醒一次）。 */
    private fun refreshTrafficAlert(monthBytes: Long, now: Long) {
        val capGb = prefs.getFloat("traffic_cap_gb", 0f)
        if (capGb <= 0) {
            tvTrafficAlert.text = "流量提醒：未设本月上限"
            tvTrafficAlert.setTextColor(resources.getColor(R.color.text_muted))
            return
        }
        val threshold = prefs.getInt(
            "traffic_threshold_pct", TrafficAlert.DEFAULT_THRESHOLD_PCT
        )
        val capBytes = TrafficAlert.gbToBytes(capGb.toDouble())
        val pct = TrafficAlert.percentUsed(monthBytes, capBytes)
        val curMonth = TrafficAlert.monthKey(now)
        val alerted = prefs.getString("traffic_alerted_month", null)
        tvTrafficAlert.text = "流量提醒：本月已用 " + TrafficStats.formatBytes(monthBytes) +
            " / 上限 " + capGb + " GB（" + pct + "%，阈值 " + threshold + "%）" +
            if (pct >= threshold) "，已到阈值" else ""
        if (pct >= threshold) {
            tvTrafficAlert.setTextColor(resources.getColor(R.color.red_warn))
        } else {
            tvTrafficAlert.setTextColor(resources.getColor(R.color.text_muted))
        }
        if (TrafficAlert.shouldAlert(monthBytes, capBytes, threshold, alerted, curMonth)) {
            TrafficAlertNotifier.notify(
                this,
                "本月代理流量已用 $pct%，共 " + TrafficStats.formatBytes(monthBytes) +
                    "，上限 " + capGb + " GB"
            )
            prefs.edit().putString("traffic_alerted_month", curMonth).apply()
        }
    }

    // ---- 本软件联网记录 ----

    private fun refreshNetlog() {
        val blocked = NetGuard.countBlocked(filesDir)
        if (blocked > 0) {
            tvNetWhitelist.text = NetGuard.whitelistText() +
                "\n已拦截 " + blocked + " 次（见下面带[已拦截]的记录）"
            tvNetWhitelist.setTextColor(resources.getColor(R.color.red_warn))
        } else {
            tvNetWhitelist.text = NetGuard.whitelistText()
            tvNetWhitelist.setTextColor(resources.getColor(R.color.text_muted))
        }
        val entries = NetGuard.readRecentParsed(filesDir, 15)
        if (entries.isEmpty()) {
            tvNetlog.text = "还没有联网记录"
            tvNetlog.visibility = View.VISIBLE
            lvNetlog.visibility = View.GONE
            return
        }
        tvNetlog.visibility = View.GONE
        lvNetlog.visibility = View.VISIBLE
        netlogAdapter.setEntries(entries)
        // 列表在 ScrollView 里，自己不滚：按行数把高度算满，外层负责滚。
        lvNetlog.post { setListViewHeightBasedOnChildren(lvNetlog) }
    }

    /** 点一行联网记录：弹详情，选复制整条还是只复制地址。 */
    private fun showNetlogDetail(e: NetGuard.NetlogEntry) {
        val detail = "时间：" + e.timestamp + "\n类型：" + e.category +
            "\n地址：" + e.host +
            if (e.note.isEmpty()) "" else "\n备注：" + e.note
        val items = arrayOf("复制整条记录", "复制地址")
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle(e.host.ifEmpty { e.category })
            .setMessage(detail)
            .setItems(items) { _, which ->
                val text = if (which == 0) e.raw else e.host
                if (text.isEmpty()) {
                    Toast.makeText(this, "没什么可复制的", Toast.LENGTH_SHORT).show()
                    return@setItems
                }
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("联网记录", text))
                Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
        )
    }

    /** ListView 塞进 ScrollView 时高度只量第一行，手动按全部行高撑满。 */
    private fun setListViewHeightBasedOnChildren(lv: ListView) {
        val adapter = lv.adapter ?: return
        if (adapter.count == 0) return
        var totalHeight = 0
        val widthSpec = View.MeasureSpec.makeMeasureSpec(
            lv.width, View.MeasureSpec.EXACTLY
        )
        val heightSpec = View.MeasureSpec.makeMeasureSpec(
            0, View.MeasureSpec.UNSPECIFIED
        )
        for (i in 0 until adapter.count) {
            val item = adapter.getView(i, null, lv)
            item.measure(widthSpec, heightSpec)
            totalHeight += item.measuredHeight
        }
        val params = lv.layoutParams
        params.height = totalHeight + lv.dividerHeight * (adapter.count - 1)
        lv.layoutParams = params
    }

    /** 联网记录列表：一行横排（时间 | 类型 | 地址 | 备注），失败/拦截备注变红。 */
    private inner class NetlogAdapter : BaseAdapter() {
        private val items = ArrayList<NetGuard.NetlogEntry>()

        fun setEntries(entries: List<NetGuard.NetlogEntry>) {
            items.clear()
            items.addAll(entries)
            notifyDataSetChanged()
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

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            var v = convertView
            if (v == null) {
                v = LayoutInflater.from(this@MoreActivity)
                    .inflate(R.layout.item_netlog, parent, false)
            }
            val e = items[position]
            val tvTime = v.findViewById<TextView>(R.id.tv_netlog_time)
            val tvCategory = v.findViewById<TextView>(R.id.tv_netlog_category)
            val tvHost = v.findViewById<TextView>(R.id.tv_netlog_host)
            val tvNote = v.findViewById<TextView>(R.id.tv_netlog_note)
            tvTime.text = e.timeOnly
            tvCategory.text = e.category
            tvHost.text = e.host
            tvNote.text = e.note
            tvNote.setTextColor(
                resources.getColor(
                    if (e.isProblem) R.color.red_warn else R.color.text_muted
                )
            )
            return v
        }
    }

    // ---- 出口信息 ----

    private fun refreshExit() {
        val node = prefs.getString("selected_node", "无") ?: "无"
        tvExit.text = "当前节点：" + node + "\n出口信息：查询中…"
        Thread {
            val r: ExitInfo.Result =
                if (MiniVpnService.running) {
                    // v2.3.7：出口归属多源回落（6 个源轮着查，ipinfo 兜底）
                    ExitInfo.fetchMulti("127.0.0.1", ConfigGen.MIXED_PORT, 8000)
                } else {
                    ExitInfo.Result("", "", "", false)
                }
            runOnUiThread {
                if (!MiniVpnService.running) {
                    tvExit.text = "当前节点：" + node +
                        "\n出口信息：代理未启动，先回主界面开启"
                    return@runOnUiThread
                }
                if (!r.ok) {
                    tvExit.text = "当前节点：" + node +
                        "\n出口信息：查不到（接口无响应或网络不通）"
                    return@runOnUiThread
                }
                val sb = StringBuilder()
                sb.append("当前节点：").append(node).append("\n")
                sb.append("出口 IP：").append(r.maskedIp).append("（只显示一部分）\n")
                sb.append("国家：").append(if (r.country.isEmpty()) "未知" else r.country).append("\n")
                sb.append("运营商：").append(if (r.org.isEmpty()) "未知" else r.org)
                tvExit.text = sb.toString()
            }
        }.start()
    }

    // ---- 一键诊断 ----

    private fun runDiagnosis() {
        if (!MiniVpnService.running) {
            toast("先回主界面启动代理再诊断")
            return
        }
        btnDiag.isEnabled = false
        btnDiag.text = "诊断中…"
        tvDiag.text = ""
        Thread {
            val proxy = java.net.Proxy(
                java.net.Proxy.Type.HTTP,
                java.net.InetSocketAddress("127.0.0.1", ConfigGen.MIXED_PORT)
            )
            // 一个一个跑，跑完一项就显示一项
            for (s in DiagnosisRunner.DEFAULT_SITES) {
                appendDiag(DiagnosisRunner.checkSite(proxy, s[0], s[1]))
            }
            for (s in DiagnosisRunner.DEFAULT_STREAMING) {
                appendDiag(DiagnosisRunner.checkStreaming(proxy, s[0], s[1]))
            }
            appendDiag(
                DiagnosisRunner.checkDownloadSpeed(
                    proxy, DiagnosisRunner.DEFAULT_SPEED_URL
                )
            )
            runOnUiThread {
                btnDiag.isEnabled = true
                btnDiag.text = "一键诊断"
                // v2.3.4 新加③：诊断最后附一句内存实测数字
                val reading = MemStats.Reading(MemStats.readSelfMb(), -1)
                val old = tvDiag.text.toString()
                tvDiag.text = if (old.isEmpty()) "内存：" + MemStats.displayText(reading)
                else old + "\n内存：" + MemStats.displayText(reading)
                toast("诊断完成")
            }
        }.start()
    }

    private fun appendDiag(c: DiagnosisRunner.Check) {
        runOnUiThread {
            val old = tvDiag.text.toString()
            tvDiag.text = if (old.isEmpty()) c.line() else old + "\n" + c.line()
        }
    }

    // ---- 我的订阅 ----

    private fun refreshSubs() {
        val subs = SubStore.list(prefs)
        val cur = SubStore.currentIndex(prefs)
        if (subs.isEmpty()) {
            tvSubs.text = "还没有订阅，点主界面右上角 ＋ 添加"
            return
        }
        val sb = StringBuilder()
        for (i in subs.indices) {
            sb.append(if (i == cur) "● " else "○ ")
            sb.append(subs[i].name)
            if (i < subs.size - 1) sb.append("\n")
        }
        if (SubStore.isAggregate(prefs)) {
            val dup = SubStore.aggregateDupCount(prefs, filesDir)
            sb.append("\n聚合已开")
            if (dup > 0) sb.append("（去重 ").append(dup).append(" 个同名节点）")
        }
        tvSubs.text = sb.toString()
    }

    /** 订阅到期 / 剩余流量：每条订阅一行（有 userinfo 的才显示；没有的不瞎写）。 */
    private fun refreshSubInfo() {
        val subs = SubStore.list(prefs)
        if (subs.isEmpty()) {
            tvSubInfo.text = "订阅到期 / 剩余流量：没有相关信息"
            return
        }
        val now = System.currentTimeMillis()
        val lines = ArrayList<String>()
        for (i in subs.indices) {
            val header = SubStore.userinfo(prefs, i) ?: continue
            val info = SubReminder.parseUserinfo(header) ?: continue
            val c = SubReminder.check(info, now)
            val parts = ArrayList<String>()
            if (info.expireSec > 0) {
                parts.add(SubReminder.expireText(c.expireRemainingMs ?: 0))
            }
            if (info.total > 0) {
                parts.add(SubReminder.trafficText(c.remainingPct ?: 0.0))
            }
            if (parts.isNotEmpty()) {
                lines.add(subs[i].name + "：" + parts.joinToString("；"))
            }
        }
        tvSubInfo.text =
            if (lines.isEmpty()) "订阅到期 / 剩余流量：没有相关信息"
            else lines.joinToString("\n")
    }

    // ---- 配置一键备份（.jcgo 文件：设置 + 订阅，链接加密，不明文） ----

    /** 导出：先设密码（两次确认），拼好文件内容，再让系统选保存位置。 */
    private fun showBackupExportDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(48, 24, 48, 0)
        val et1 = EditText(this)
        et1.hint = "备份密码（恢复时要用）"
        et1.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        val et2 = EditText(this)
        et2.hint = "再输一次密码"
        et2.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        layout.addView(et1)
        layout.addView(et2)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("导出配置备份")
            .setView(layout)
            .setPositiveButton("导出") { _, _ ->
                val p1 = et1.text.toString()
                val p2 = et2.text.toString()
                if (p1.length < 4) {
                    toast("备份密码至少 4 位")
                    return@setPositiveButton
                }
                if (p1 != p2) {
                    toast("两次密码不一样")
                    return@setPositiveButton
                }
                pendingBackupJson = BackupFile.build(
                    collectBackupSettings(), collectBackupSubs(), p1,
                    System.currentTimeMillis()
                )
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
                i.addCategory(Intent.CATEGORY_OPENABLE)
                i.type = "application/json"
                i.putExtra(
                    Intent.EXTRA_TITLE,
                    "jcgo-backup-" + java.text.SimpleDateFormat(
                        "yyyyMMdd", java.util.Locale.US
                    ).format(java.util.Date()) + BackupFile.EXT
                )
                startActivityForResult(i, REQ_BACKUP_EXPORT)
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 导出时收集的设置（只收字符串值；恢复时按已知键转回原来的类型）。 */
    private fun collectBackupSettings(): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        fun s(key: String, def: String?) {
            val v = prefs.getString(key, def)
            if (v != null) m[key] = v
        }
        fun b(key: String, def: Boolean) {
            m[key] = prefs.getBoolean(key, def).toString()
        }
        fun f(key: String, def: Float) {
            m[key] = prefs.getFloat(key, def).toString()
        }
        fun i(key: String, def: Int) {
            m[key] = prefs.getInt(key, def).toString()
        }
        s("mode", null)
        b(RoutingRules.PREF_AD_BLOCK, RoutingRules.DEFAULT_AD_BLOCK)
        s(DelayTester.PREF_DELAY_MODE, null)
        s(DelayTester.PREF_DELAY_URL_PRESET, null)
        s(DelayTester.PREF_DELAY_URL_CUSTOM, null)
        s("theme_mode", null)
        b(ToggleSound.PREF_ENABLED, ToggleSound.DEFAULT_ENABLED)
        b("hide_dead", true)
        b("sort_by_delay", false)
        f("traffic_cap_gb", 0f)
        i("traffic_threshold_pct", TrafficAlert.DEFAULT_THRESHOLD_PCT)
        s(PerAppNodes.PREF_KEY, null)
        val excluded = prefs.getStringSet("excluded_apps", null)
        if (excluded != null) m["excluded_apps"] = excluded.sorted().joinToString(",")
        val fav = prefs.getStringSet("fav_nodes", null)
        if (fav != null) m["fav_nodes"] = fav.sorted().joinToString(",")
        s("selected_node", null)
        b("friend_alert_enabled", HiddenFriendAlert.DEFAULT_ENABLED)
        return m
    }

    /** 导出时收集的订阅（名 + 链接原文；链接在 build 里加密）。 */
    private fun collectBackupSubs(): List<BackupFile.Sub> {
        val out = ArrayList<BackupFile.Sub>()
        for (sub in SubStore.list(prefs)) {
            val url = sub.url ?: continue
            out.add(BackupFile.Sub(sub.name, url))
        }
        return out
    }

    /** 恢复：让系统选 .jcgo 文件，读出来再问密码。 */
    private fun startBackupImport() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        startActivityForResult(i, REQ_BACKUP_IMPORT)
    }

    /** 恢复：按密码校验文件（格式/版本/校验和/解密全过才恢复，坏文件一个都不动）。 */
    private fun restoreBackupFile(text: String, password: String) {
        try {
            val parsed = BackupFile.parse(text, password)
            applyBackupSettings(parsed.settings)
            // 订阅：先清掉现有的，再按备份里的重建（节点要重新拉取才回来）
            val old = SubStore.list(prefs)
            for (i in old.indices.reversed()) {
                SubStore.remove(prefs, filesDir, i)
            }
            for (sub in parsed.subs) {
                SubStore.add(prefs, filesDir, sub.name, sub.url, "")
            }
            prefs.edit().putInt("sub_current", 0).apply()
            refreshSubs()
            refreshSubInfo()
            refreshApps()
            refreshAppsNodes()
            refreshRoutingUi()
            toast("已恢复 " + parsed.subs.size + " 条订阅与设置，订阅要重新拉取节点")
            if (MiniVpnService.running) {
                stopProxyForSubChange()
            }
        } catch (e: Exception) {
            toast("恢复失败：" + (e.message ?: "文件有问题"))
        }
    }

    /** 恢复设置：只认白名单里的键，按原来的类型写回去。 */
    private fun applyBackupSettings(settings: Map<String, String>) {
        val e = prefs.edit()
        val boolKeys = setOf(
            RoutingRules.PREF_AD_BLOCK, ToggleSound.PREF_ENABLED,
            "hide_dead", "sort_by_delay", "friend_alert_enabled"
        )
        val floatKeys = setOf("traffic_cap_gb")
        val intKeys = setOf("traffic_threshold_pct")
        val setKeys = setOf("excluded_apps", "fav_nodes")
        val stringKeys = setOf(
            "mode", DelayTester.PREF_DELAY_MODE,
            DelayTester.PREF_DELAY_URL_PRESET, DelayTester.PREF_DELAY_URL_CUSTOM,
            "theme_mode", PerAppNodes.PREF_KEY, "selected_node"
        )
        for ((k, v) in settings) {
            when {
                boolKeys.contains(k) -> e.putBoolean(k, v == "true")
                floatKeys.contains(k) -> v.toFloatOrNull()?.let { e.putFloat(k, it) }
                intKeys.contains(k) -> v.toIntOrNull()?.let { e.putInt(k, it) }
                setKeys.contains(k) -> e.putStringSet(
                    k, if (v.isEmpty()) emptySet() else v.split(",").toSet()
                )
                stringKeys.contains(k) -> e.putString(k, v)
                else -> { /* 不认识的键不恢复 */ }
            }
        }
        e.apply()
    }

    private fun showSwitchDialog() {
        val subs = SubStore.list(prefs)
        if (subs.isEmpty()) {
            toast("还没有订阅")
            return
        }
        val names = Array(subs.size) { i -> subs[i].name }
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("切换订阅")
            .setSingleChoiceItems(names, SubStore.currentIndex(prefs)) { dialog, which ->
                SubStore.setCurrent(prefs, filesDir, which)
                dialog.dismiss()
                refreshSubs()
                toast("已切换到：" + subs[which].name)
                if (MiniVpnService.running) {
                    stopProxyForSubChange()
                }
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun showAddDialog() {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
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
                addSubscription(name, url)
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun addSubscription(name: String, url: String) {
        toast("正在下载订阅…")
        Thread {
            try {
                val dl = SubFetcher.downloadDetailed(url)
                // v2.7.2：与主界面同一入口（YAML / URI 列表 / sing-box /
                // Surge 都认；失败抛回原错、不写文件）。
                val sub = LinkConvert.parseSubscriptionDownload(dl.body)
                val yaml = sub.yaml
                val result = sub.result
                val idx = SubStore.add(
                    prefs, filesDir,
                    if (name.isEmpty()) null else name, url, yaml
                )
                SubStore.setUserinfo(prefs, idx, dl.userinfo)
                runOnUiThread {
                    refreshSubs()
                    toast(
                        "已添加，共 " + result.proxies.size +
                            " 个节点（在“切换订阅”里切过去）"
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("添加失败：" + e.message)
                }
            }
        }.start()
    }

    private fun showDeleteDialog() {
        val subs = SubStore.list(prefs)
        if (subs.isEmpty()) {
            toast("还没有订阅")
            return
        }
        val names = Array(subs.size) { i -> subs[i].name }
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("删除订阅")
            .setSingleChoiceItems(names, -1) { dialog, which ->
                SubStore.remove(prefs, filesDir, which)
                dialog.dismiss()
                refreshSubs()
                toast("已删除：" + subs[which].name)
                if (MiniVpnService.running) {
                    stopProxyForSubChange()
                }
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 订阅变了：正在跑的代理用的还是旧节点，先停掉，提示用户回主界面重开。 */
    private fun stopProxyForSubChange() {
        stopService(Intent(this, MiniVpnService::class.java))
        toast("订阅已变，代理已停止，回到主界面重新开启")
    }

    // ---- 分流规则 ----

    /** 按当前选择刷新分流规则区（三档选中态 + 说明 + 广告开关 + 缺库提示）。 */
    private fun refreshRoutingUi() {
        val mode = RoutingRules.normalizeMode(prefs.getString("mode", null))
        val checkedId = when (mode) {
            ConfigGen.MODE_GLOBAL -> R.id.rb_routing_global
            ConfigGen.MODE_DIRECT -> R.id.rb_routing_direct
            else -> R.id.rb_routing_lazy
        }
        if (rgRouting.checkedRadioButtonId != checkedId) {
            rgRouting.check(checkedId)
        }
        tvRoutingDesc.text = RoutingRules.describe(mode)
        val adBlock = prefs.getBoolean(
            RoutingRules.PREF_AD_BLOCK, RoutingRules.DEFAULT_AD_BLOCK
        )
        if (cbAdBlock.isChecked != adBlock) cbAdBlock.isChecked = adBlock
        // 广告拦截只在懒人规则下生效，其他档灰掉
        cbAdBlock.isEnabled = mode == ConfigGen.MODE_RULE
        // 分流数据库缺失时提示：懒人规则暂按全部走代理
        val geoReady = ensureGeoDataHere()
        tvRoutingGeoHint.visibility =
            if (mode == ConfigGen.MODE_RULE && !geoReady) View.VISIBLE else View.GONE
    }

    /** 核心选择回显（2b 步骤③）：按存下来的选择打勾、写说明。 */
    private fun refreshCoreChoiceUi() {
        val choice = CoreChoice.parseChoice(
            prefs.getString(CoreChoice.PREF_CORE_CHOICE, null)
        )
        val checkedId = if (choice == CoreChoice.CHOICE_JC_CORE) {
            R.id.rb_core_jc
        } else {
            R.id.rb_core_mihomo
        }
        if (rgCoreChoice.checkedRadioButtonId != checkedId) {
            rgCoreChoice.check(checkedId)
        }
        tvCoreChoiceDesc.text = if (choice == CoreChoice.CHOICE_JC_CORE) {
            getString(R.string.core_choice_desc_jc)
        } else {
            getString(R.string.core_choice_desc_mihomo)
        }
    }

    /**
     * 2.6：匿名使用统计上报一次（每天一次，由 UsageStats 去重）。
     * 只发约定的 5 个匿名场（版本、核心、协议、随机设备 ID、时间戳）；
     * 解析失败时协议记 "none"，不上报节点地址与订阅内容。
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

    /**
     * 切了规则 / 广告开关立刻生效：代理在跑就重写配置并重启核心；
     * 没在跑就只记下来，下次开启时生效。
     * 重启同样记用户点关的代数：用户在 800ms 内点了关就不重开。
     */
    /** 当前订阅的名字（没有订阅返回 null；管道的单订阅级别用）。 */
    private fun currentSubName(): String? {
        val subs = SubStore.list(prefs)
        val cur = SubStore.currentIndex(prefs)
        return subs.getOrNull(if (cur >= 0) cur else 0)?.name
    }

    private fun applyRuleChange() {
        if (!MiniVpnService.lifecycle.isAlive()) {
            toast("已保存，下次开启代理时生效")
            return
        }
        try {
            val proxies = SubStore.loadProxies(prefs, filesDir)
            val mode = RoutingRules.normalizeMode(prefs.getString("mode", null))
            val adBlock = prefs.getBoolean(
                RoutingRules.PREF_AD_BLOCK, RoutingRules.DEFAULT_AD_BLOCK
            )
            // v2.7.5 配置守卫：先校验候选配置、备份旧配置；校验不过不写盘、不重启。
            val built = ConfigGen.buildConfig(
                proxies, mode, ensureGeoDataHere(mode), adBlock,
                PerAppNodes.rulesFor(
                    PerAppNodes.parse(prefs.getString(PerAppNodes.PREF_KEY, null)),
                    SubParser.names(proxies).toSet()
                )
            )
            // v2.8.0 配置管道：全局步骤 → 当前订阅步骤；应用后再校验，
            // 校验不过整份不应用（管道本身不绕过任何校验）。
            val steps = ConfigPipeline.fromJson(prefs.getString("config_pipeline", null))
            val candidate = try {
                ConfigPipeline.applyForCurrentSub(built, steps, currentSubName())
            } catch (e: Exception) {
                toast("配置管道应用失败，未应用：" + e.message)
                return
            }
            val guardErr = ConfigGuard.validateYaml(candidate)
            if (guardErr != null) {
                toast("新配置校验失败，未应用：" + guardErr)
                return
            }
            ConfigGuard.backupConfig(filesDir)
            try {
                saveFile("config.yaml", candidate)
            } catch (e: Exception) {
                ConfigGuard.restoreBackup(filesDir)
                toast("生成配置失败，已恢复旧配置：" + e.message)
                return
            }
        } catch (e: Exception) {
            toast("生成配置失败：" + e.message)
            return
        }
        val gen = MiniVpnService.lifecycle.currentUserStopGeneration()
        stopService(Intent(this, MiniVpnService::class.java))
        Handler(Looper.getMainLooper()).postDelayed({
            if (MiniVpnService.lifecycle.isUserStopGenerationCurrent(gen)) {
                val i = Intent(this, MiniVpnService::class.java)
                i.putExtra("node", prefs.getString("selected_node", ""))
                // minSdk 26：不用再分 O 上下，一律 startForegroundService
                startForegroundService(i)
            }
        }, 800)
        toast("已切换，正在重启代理…")
    }

    /**
     * Geo 分流数据库：后台拷过来的直接用，没有就从 assets 拷一份。
     * 省内存：只有分流规则模式才需要地理库，全局/直连模式直接返回
     * false、不拷文件。
     */
    private fun ensureGeoDataHere(mode: String? = null): Boolean {
        val m = mode ?: RoutingRules.normalizeMode(prefs.getString("mode", null))
        if (m != ConfigGen.MODE_RULE) return false
        return try {
            assets.open(GeoData.GEOSITE_FILE).use { a ->
                assets.open(GeoData.GEOIP_FILE).use { b ->
                    GeoData.ensureFiles(a, b, filesDir)
                }
            }
        } catch (ignored: Exception) {
            false
        }
    }

    private fun saveFile(name: String, content: String) {
        openFileOutput(name, MODE_PRIVATE).use { fos ->
            fos.write(content.toByteArray(StandardCharsets.UTF_8))
        }
    }

    // ---- 游戏加速：切到当前延迟最低的节点 + 全局代理；再点恢复原节点和规则 ----

    /** 读主界面上次测速存下来的延迟（`节点名=毫秒` 一行一条；没有就是没测过）。 */
    private fun readNodeDelays(): List<GameBoost.NodeDelay> {
        val out = ArrayList<GameBoost.NodeDelay>()
        val text = prefs.getString("node_delays", null) ?: return out
        for (line in text.split("\n")) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val i = t.lastIndexOf('=')
            if (i <= 0) continue
            val ms = t.substring(i + 1).trim().toIntOrNull() ?: continue
            out.add(GameBoost.NodeDelay(t.substring(0, i), ms))
        }
        return out
    }

    private fun refreshGameBoost() {
        val active = prefs.getBoolean(GameBoost.PREF_ACTIVE, false)
        val btn = findViewById<Button>(R.id.btn_game_boost)
        if (active) {
            val node = prefs.getString("selected_node", "") ?: ""
            tvGameBoost.text = "游戏加速：已开启（走 $node 节点，全局代理）"
            btn.text = "关闭游戏加速"
        } else {
            tvGameBoost.text = "游戏加速：未开启"
            btn.text = "开启游戏加速"
        }
    }

    private fun toggleGameBoost() {
        val active = prefs.getBoolean(GameBoost.PREF_ACTIVE, false)
        if (active) {
            // 关：恢复原来的节点和规则
            val origNode = prefs.getString(GameBoost.PREF_ORIG_NODE, null)
            val origMode = prefs.getString(GameBoost.PREF_ORIG_MODE, null)
            val e = prefs.edit()
            e.putBoolean(GameBoost.PREF_ACTIVE, false)
            e.remove(GameBoost.PREF_ORIG_NODE)
            e.remove(GameBoost.PREF_ORIG_MODE)
            if (origNode != null) e.putString("selected_node", origNode)
            if (origMode != null) e.putString("mode", origMode)
            e.apply()
            refreshGameBoost()
            refreshRoutingUi()
            toast("游戏加速已关，已恢复原来的节点和规则")
            ToggleSoundPlayer.play(this, false)
            applyRuleChange()
            return
        }
        // 开：切到当前延迟最低的节点，分流改成全局代理（低延迟优先）
        val fastest = GameBoost.pickFastest(readNodeDelays())
        if (fastest == null) {
            toast("还没有测速结果，先回主界面点一次测速")
            return
        }
        val curNode = prefs.getString("selected_node", null)
        val curMode = RoutingRules.normalizeMode(prefs.getString("mode", null))
        prefs.edit()
            .putBoolean(GameBoost.PREF_ACTIVE, true)
            .putString(GameBoost.PREF_ORIG_NODE, curNode)
            .putString(GameBoost.PREF_ORIG_MODE, curMode)
            .putString("selected_node", fastest)
            .putString("mode", ConfigGen.MODE_GLOBAL)
            .apply()
        refreshGameBoost()
        refreshRoutingUi()
        toast("已切到 " + fastest + "（游戏加速）")
        ToggleSoundPlayer.play(this, true)
        applyRuleChange()
    }

    // ---- 按应用分流 ----

    private fun refreshApps() {
        val excluded = prefs.getStringSet("excluded_apps", null)
        val n = excluded?.size ?: 0
        tvApps.text =
            if (n == 0) "还没选 App，全部流量都走代理"
            else "已选 " + n + " 个 App 不走代理（下次启动代理生效）"
    }

    private fun showAppPicker() {
        val pm = packageManager
        val main = Intent(Intent.ACTION_MAIN)
        main.addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0)
        if (apps.isEmpty()) {
            toast("没有找到可启动的 App")
            return
        }
        val labels = Array(apps.size) { i -> apps[i].loadLabel(pm).toString() }
        val pkgs = Array(apps.size) { i -> apps[i].activityInfo.packageName }
        val checked = BooleanArray(apps.size)
        val excluded = prefs.getStringSet("excluded_apps", null)
        for (i in apps.indices) {
            checked[i] = excluded != null && excluded.contains(pkgs[i])
        }
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("这些 App 不走代理")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("确定") { _, _ ->
                val set = HashSet<String>()
                for (i in pkgs.indices) {
                    if (checked[i]) set.add(pkgs[i])
                }
                prefs.edit().putStringSet("excluded_apps", set).apply()
                refreshApps()
                toast("已保存，下次启动代理生效")
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun refreshAppsNodes() {
        val m = PerAppNodes.parse(prefs.getString(PerAppNodes.PREF_KEY, null))
        tvAppsNodes.text =
            if (m.isEmpty()) "还没给 App 指定节点，都走当前选中的节点"
            else "已给 " + m.size + " 个 App 指定节点"
    }

    /** 给 App 指定节点：先选 App，再选节点（不选就跟随当前节点）。 */
    private fun showPerAppNodeDialog() {
        val pm = packageManager
        val main = Intent(Intent.ACTION_MAIN)
        main.addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0)
        if (apps.isEmpty()) {
            toast("没有找到可启动的 App")
            return
        }
        val map = PerAppNodes.parse(prefs.getString(PerAppNodes.PREF_KEY, null))
        val labels = Array(apps.size) { i ->
            val pkg = apps[i].activityInfo.packageName
            val assigned = map[pkg]
            apps[i].loadLabel(pm).toString() +
                if (assigned == null) "（跟随当前节点）" else " → $assigned"
        }
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("给哪个 App 指定节点")
            .setItems(labels) { _, which ->
                showNodePickForApp(
                    apps[which].activityInfo.packageName,
                    apps[which].loadLabel(pm).toString()
                )
            }
            .setNegativeButton("取消", null)
            )
    }

    /** 第二步：给这个 App 挑节点（第一项是跟随当前节点，等于取消指定）。 */
    private fun showNodePickForApp(pkg: String, appLabel: String) {
        val names = SubParser.names(SubStore.loadProxies(prefs, filesDir))
        val items = ArrayList<String>()
        items.add("跟随当前节点")
        items.addAll(names)
        SkinApplier.showGlassDialog(this, prefs, AlertDialog.Builder(this)
            .setTitle("“$appLabel”走哪个节点")
            .setItems(items.toTypedArray()) { _, which ->
                val map = LinkedHashMap(
                    PerAppNodes.parse(prefs.getString(PerAppNodes.PREF_KEY, null))
                )
                if (which == 0) {
                    map.remove(pkg)
                    toast("“$appLabel”已改回跟随当前节点")
                } else {
                    map[pkg] = items[which]
                    toast("“$appLabel”已指定走 " + items[which])
                }
                prefs.edit().putString(
                    PerAppNodes.PREF_KEY, PerAppNodes.serialize(map)
                ).apply()
                refreshAppsNodes()
                applyRuleChange()
            }
            .setNegativeButton("取消", null)
            )
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
