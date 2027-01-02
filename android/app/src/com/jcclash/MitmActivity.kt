package com.jcclash

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * 抓包（MitM）页（v3.0）。
 *
 * - 总开关默认关闭；开启前弹确认框，说明只抓本机自己的流量、
 *   HTTPS 只看元数据、关闭即停。
 * - CA：生成 / 删除 / 确认已安装（装进系统信任列表后才能开）。
 * - 扫码装 CA：局域网设备扫码下载证书；只 serve 公开证书，绝不
 *   serve 私钥；离开页面时停分享。
 * - 模块：导入 Surge/QuanX/Stash 模块（MITM 域名 + 改写规则），
 *   v3.0 规则只用于 Flows 命中标记，不执行改写。
 * - 开关改动后 VPN 在跑就重建配置并重启代理生效，没在跑就下次
 *   开启时生效（配置不是热重载，见 MainActivity 注释）。
 */
class MitmActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var mitmPrefs: SharedPreferences
    private lateinit var controller: MitmController

    private lateinit var tvStatus: TextView
    private lateinit var tvError: TextView
    private lateinit var swMitm: Switch
    private lateinit var tvCaState: TextView
    private lateinit var tvCaFp: TextView
    private lateinit var ivQr: ImageView
    private lateinit var tvQrUrl: TextView
    private lateinit var btnQr: Button
    private lateinit var tvModules: TextView

    private var switchGuard = false

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mitm)

        prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
        mitmPrefs = getSharedPreferences(MitmController.PREFS_NAME, MODE_PRIVATE)
        controller = MitmRuntime.init(File(filesDir, "mitm"))

        val root = findViewById<View>(android.R.id.content)
        SkinApplier.applyMore(this, prefs, root)

        tvStatus = findViewById(R.id.tv_mitm_status)
        tvError = findViewById(R.id.tv_mitm_error)
        swMitm = findViewById(R.id.sw_mitm)
        tvCaState = findViewById(R.id.tv_mitm_ca_state)
        tvCaFp = findViewById(R.id.tv_mitm_ca_fp)
        ivQr = findViewById(R.id.iv_mitm_qr)
        tvQrUrl = findViewById(R.id.tv_mitm_qr_url)
        btnQr = findViewById(R.id.btn_mitm_qr)
        tvModules = findViewById(R.id.tv_mitm_modules)

        swMitm.setOnCheckedChangeListener { _, isChecked ->
            if (switchGuard) return@setOnCheckedChangeListener
            if (isChecked) {
                // 开启前明确确认（取消就恢复未选中）。
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.mitm_confirm_title))
                    .setMessage(getString(R.string.mitm_confirm_msg))
                    .setPositiveButton(getString(R.string.mitm_confirm_ok)) { _, _ ->
                        enableMitm()
                    }
                    .setNegativeButton(getString(R.string.action_cancel)) { _, _ ->
                        switchGuard = true
                        swMitm.isChecked = false
                        switchGuard = false
                    }
                    .setOnCancelListener {
                        switchGuard = true
                        swMitm.isChecked = false
                        switchGuard = false
                    }
                    .show()
            } else {
                disableMitm()
            }
        }

        findViewById<Button>(R.id.btn_mitm_ca_gen).setOnClickListener { generateCa() }
        findViewById<Button>(R.id.btn_mitm_ca_confirm).setOnClickListener { confirmInstalled() }
        findViewById<Button>(R.id.btn_mitm_ca_delete).setOnClickListener { deleteCa() }
        btnQr.setOnClickListener { toggleQr() }
        findViewById<Button>(R.id.btn_mitm_module_add).setOnClickListener { showAddModuleDialog() }
        findViewById<Button>(R.id.btn_mitm_module_manage).setOnClickListener { showManageModulesDialog() }
        findViewById<Button>(R.id.btn_mitm_flows).setOnClickListener {
            startActivity(Intent(this, FlowsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onPause() {
        super.onPause()
        // 离开页面就停局域网分享（证书只在需要时短暂开放）。
        controller.stopShare()
    }

    // ---------------- 状态刷新 ----------------

    private fun refresh() {
        val snap = controller.snapshot()
        val statusText = when {
            snap.state == MitmController.State.RUNNING -> getString(R.string.mitm_running)
            snap.state == MitmController.State.ERROR -> getString(R.string.mitm_error_state)
            snap.enabled && MiniVpnService.running -> getString(R.string.mitm_enabled_restart_needed)
            snap.enabled -> getString(R.string.mitm_enabled_waiting)
            snap.state == MitmController.State.NEEDS_CA -> getString(R.string.mitm_needs_ca)
            snap.state == MitmController.State.NEEDS_INSTALL -> getString(R.string.mitm_needs_install)
            else -> getString(R.string.mitm_off)
        }
        tvStatus.text = statusText + "  ·  " + getString(R.string.mitm_flows_count, snap.flowCount)
        if (snap.error.isNotEmpty()) {
            tvError.visibility = View.VISIBLE
            tvError.text = snap.error
        } else {
            tvError.visibility = View.GONE
        }
        switchGuard = true
        swMitm.isChecked = snap.enabled
        switchGuard = false

        if (snap.caExists) {
            tvCaState.text = getString(
                R.string.mitm_ca_ready,
                if (snap.installedConfirmed) getString(R.string.mitm_ca_installed) else getString(R.string.mitm_ca_not_installed)
            )
            tvCaFp.visibility = View.VISIBLE
            tvCaFp.text = "SHA-256：" + snap.caFingerprint
        } else {
            tvCaState.text = getString(R.string.mitm_ca_missing)
            tvCaFp.visibility = View.GONE
        }

        if (snap.modules.isEmpty()) {
            tvModules.text = getString(R.string.mitm_modules_empty)
        } else {
            val sb = StringBuilder()
            val mgr = controller.mitmManager()
            for (name in snap.modules) {
                val mod = mgr.get(name)
                val on = snap.enabledModules.contains(name)
                val hosts = mod?.hostnames?.size ?: 0
                sb.append(if (on) "● " else "○ ").append(name)
                    .append("（").append(hosts).append(" 个域名")
                if (mod != null && mod.errors.isNotEmpty()) sb.append("，解析失败 ${mod.errors.size} 处")
                sb.append("）\n")
            }
            tvModules.text = sb.toString().trimEnd()
        }

        if (!controller.isSharing()) {
            ivQr.visibility = View.GONE
            tvQrUrl.visibility = View.GONE
            btnQr.setText(R.string.mitm_qr_show)
        }
    }

    // ---------------- 开关 ----------------

    private fun enableMitm() {
        val err = controller.enable()
        if (err != null) {
            toast(err)
            switchGuard = true
            swMitm.isChecked = false
            switchGuard = false
            refresh()
            return
        }
        savePrefs()
        toast(getString(R.string.mitm_enabled_toast))
        applyMitmChange()
        refresh()
    }

    private fun disableMitm() {
        controller.disable()
        savePrefs()
        toast(getString(R.string.mitm_disabled_toast))
        applyMitmChange()
        refresh()
    }

    private fun savePrefs() {
        mitmPrefs.edit()
            .putBoolean(MitmController.PREF_ENABLED, controller.isEnabled())
            .putBoolean(MitmController.PREF_INSTALLED, controller.isInstalledConfirmed())
            .apply()
    }

    /**
     * 开关改动后让配置生效：VPN 在跑就重建配置并重启代理（配置不是
     * 热重载），没在跑就只保存、下次开启时生效。
     * （重建走 MoreActivity.applyRuleChange 同款的有限 buildConfig；
     * buildConfigFull 里的运行时兜底会把 MitM 接线补进去。）
     */
    private fun applyMitmChange() {
        if (!MiniVpnService.lifecycle.isAlive()) {
            toast(getString(R.string.mitm_apply_next_start))
            return
        }
        try {
            val proxies = SubStore.loadProxies(prefs, filesDir)
            val mode = RoutingRules.normalizeMode(prefs.getString("mode", null))
            val adBlock = prefs.getBoolean(RoutingRules.PREF_AD_BLOCK, RoutingRules.DEFAULT_AD_BLOCK)
            val built = ConfigGen.buildConfig(
                proxies, mode, ensureGeoDataHere(mode), adBlock,
                PerAppNodes.rulesFor(
                    PerAppNodes.parse(prefs.getString(PerAppNodes.PREF_KEY, null)),
                    SubParser.names(proxies).toSet()
                )
            )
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
                startForegroundService(i)
            }
        }, 800)
        toast(getString(R.string.mitm_apply_restarting))
    }

    private fun currentSubName(): String? {
        val subs = SubStore.list(prefs)
        val cur = SubStore.currentIndex(prefs)
        return subs.getOrNull(if (cur >= 0) cur else 0)?.name
    }

    private fun ensureGeoDataHere(mode: String? = null): Boolean {
        val m = mode ?: RoutingRules.normalizeMode(prefs.getString("mode", null))
        if (m != ConfigGen.MODE_RULE) return false
        return try {
            assets.open(GeoData.GEOSITE_FILE).use { a ->
                assets.open(GeoData.GEOIP_FILE).use { b ->
                    GeoData.ensureFiles(a, b, filesDir)
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun saveFile(name: String, content: String) {
        openFileOutput(name, MODE_PRIVATE).use { it.write(content.toByteArray(Charsets.UTF_8)) }
    }

    // ---------------- CA ----------------

    private fun generateCa() {
        Thread {
            val err = controller.generateCa()
            runOnUiThread {
                if (err != null) toast(err) else toast(getString(R.string.mitm_ca_generated))
                refresh()
            }
        }.start()
    }

    private fun confirmInstalled() {
        if (!controller.caExists()) {
            toast(getString(R.string.mitm_ca_missing))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.mitm_ca_confirm_title))
            .setMessage(getString(R.string.mitm_ca_confirm_msg))
            .setPositiveButton(getString(R.string.mitm_ca_confirm_yes)) { _, _ ->
                controller.confirmInstalled()
                savePrefs()
                toast(getString(R.string.mitm_ca_confirmed_toast))
                refresh()
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .show()
    }

    private fun deleteCa() {
        if (!controller.caExists()) {
            toast(getString(R.string.mitm_ca_missing))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.mitm_ca_delete))
            .setMessage(getString(R.string.mitm_ca_delete_msg))
            .setPositiveButton(getString(R.string.action_delete)) { _, _ ->
                controller.deleteCa()
                savePrefs()
                switchGuard = true
                swMitm.isChecked = false
                switchGuard = false
                toast(getString(R.string.mitm_ca_deleted_toast))
                refresh()
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .show()
    }

    // ---------------- 扫码装 CA ----------------

    private fun toggleQr() {
        if (controller.isSharing()) {
            controller.stopShare()
            ivQr.visibility = View.GONE
            tvQrUrl.visibility = View.GONE
            btnQr.setText(R.string.mitm_qr_show)
            return
        }
        val err = controller.startShare()
        if (err != null) {
            toast(err)
            return
        }
        val url = controller.caShareUrl()
        if (url.isEmpty()) {
            controller.stopShare()
            toast(getString(R.string.mitm_qr_no_lan))
            return
        }
        val matrix = QrScan.encode(url, 400)
        if (matrix == null) {
            controller.stopShare()
            toast(getString(R.string.mitm_qr_failed))
            return
        }
        val bmp = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(400 * 400) { i -> if (matrix[i]) Color.BLACK else Color.WHITE }
        bmp.setPixels(pixels, 0, 400, 0, 0, 400, 400)
        ivQr.setImageBitmap(bmp)
        ivQr.visibility = View.VISIBLE
        tvQrUrl.visibility = View.VISIBLE
        tvQrUrl.text = url
        btnQr.setText(R.string.mitm_qr_stop)
    }

    // ---------------- 模块 ----------------

    private fun showAddModuleDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_mitm_module, null)
        val etName = view.findViewById<EditText>(R.id.et_dialog_name)
        val etContent = view.findViewById<EditText>(R.id.et_dialog_content)
        etName.hint = getString(R.string.mitm_module_name_hint)
        etContent.hint = getString(R.string.mitm_module_content_hint)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.mitm_module_add))
            .setView(view)
            .setPositiveButton(getString(R.string.action_import)) { _, _ ->
                val name = etName.text.toString().trim()
                val content = etContent.text.toString()
                if (name.isEmpty() || content.isBlank()) {
                    toast(getString(R.string.mitm_module_empty))
                    return@setPositiveButton
                }
                val mod = controller.addModule(name, content)
                if (mod.errors.isNotEmpty()) {
                    toast(getString(R.string.mitm_module_parse_failed, mod.errors.size))
                } else {
                    toast(getString(R.string.mitm_module_added))
                }
                refresh()
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .show()
    }

    private fun showManageModulesDialog() {
        val names = controller.snapshot().modules
        if (names.isEmpty()) {
            toast(getString(R.string.mitm_modules_empty))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.mitm_module_manage))
            .setItems(names.toTypedArray()) { _, which ->
                val name = names[which]
                showModuleActionsDialog(name)
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .show()
    }

    private fun showModuleActionsDialog(name: String) {
        val mod = controller.mitmManager().get(name)
        val on = controller.snapshot().enabledModules.contains(name)
        val items = ArrayList<String>()
        items.add(if (on) getString(R.string.mitm_module_disable) else getString(R.string.mitm_module_enable))
        items.add(getString(R.string.action_delete))
        if (mod != null) {
            items.add(0, getString(R.string.mitm_module_info, mod.hostnames.size, mod.urlRewrites.size + mod.headerRewrites.size + mod.bodyRewrites.size + mod.mapLocals.size))
        }
        AlertDialog.Builder(this)
            .setTitle(name)
            .setItems(items.toTypedArray()) { _, which ->
                when {
                    mod != null && which == 0 -> {
                        // 信息行，不做操作。
                    }
                    mod != null && which == 1 -> {
                        val err = controller.setModuleEnabled(name, !on)
                        if (err != null) toast(err)
                        refresh()
                    }
                    mod != null && which == 2 -> {
                        controller.removeModule(name)
                        toast(getString(R.string.mitm_module_deleted))
                        refresh()
                    }
                    mod == null && which == 0 -> {
                        val err = controller.setModuleEnabled(name, !on)
                        if (err != null) toast(err)
                        refresh()
                    }
                    mod == null && which == 1 -> {
                        controller.removeModule(name)
                        toast(getString(R.string.mitm_module_deleted))
                        refresh()
                    }
                }
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .show()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
