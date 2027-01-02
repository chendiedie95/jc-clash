package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 后台自动更新订阅的服务（闹钟触发）。
 *
 * 流程：下载订阅 → 解析（跳过的节点记进 parse.log）→ 保存 sub.yaml →
 * 如果代理正在运行，重新生成配置并重启核心让新节点生效 → 发一条
 * 通知告诉用户结果。更新完自己停掉。
 *
 * 前台服务 + 短时 WakeLock，保证手机休眠时也能把这几秒的活干完。
 * 由 SubUpdateService.java 迁移而来：类名、包名、行为不变。
 */
class SubUpdateService : Service() {

    companion object {
        private const val NOTIF_ID = 2
        private const val CHANNEL_ID = "jc_clash_update"
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(POWER_SERVICE) as PowerManager?
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JCClash:SubUpdate")
            wakeLock?.acquire(90 * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("正在更新订阅…"))
        Thread { doUpdate() }.start()
        return START_NOT_STICKY
    }

    private fun doUpdate() {
        var result: String
        try {
            val prefs: SharedPreferences =
                getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
            val url = prefs.getString("sub_url", "")
            if (url.isNullOrEmpty()) {
                result = "没有订阅链接，跳过自动更新"
                finish(result)
                return
            }
            val dl = run {
                // 浏览器导入过的订阅：自动刷新时带上存的验证 Cookie。
                val host = BrowserSubImport.hostOf(url)
                val cookie = if (host == null) null
                    else CfCookieStore(this).get(host)
                SubFetcher.downloadDetailed(url, cookie)
            }
            // v2.7.2：订阅 URL 也能吃纯节点 URI 列表 / sing-box /
            // Surge（先按 YAML 解析，抛错再回落；失败抛回原错、
            // 不写文件，旧缓存保留）。yaml 是可存盘的文本。
            val sub = LinkConvert.parseSubscriptionDownload(dl.body)
            val yaml = sub.yaml
            val parsed = sub.result
            // v2.3.4：订阅更新差异预览——先把旧节点名记下来（写文件前），
            // 更新完跟新的比，差异文本记进 prefs；失败时不动旧文件
            // （下面 catch 里不写文件），旧缓存保留、代理继续用旧节点跑。
            val oldNamesForDiff = try {
                SubParser.names(
                    SubStore.proxiesAt(filesDir, SubStore.currentIndex(prefs))
                )
            } catch (e: Exception) {
                emptyList<String>()
            }
            // 同步写回当前订阅文件（多订阅切换时不丢更新）
            SubStore.saveCurrentYaml(prefs, filesDir, yaml)
            try {
                val diffText = SubDiff.diff(
                    oldNamesForDiff, SubParser.names(parsed.proxies)
                ).previewText()
                prefs.edit().putString(SubDiff.PREF_LAST_DIFF, diffText).apply()
            } catch (ignored: Exception) {
            }
            SubStore.setUserinfo(prefs, SubStore.currentIndex(prefs), dl.userinfo)
            if (parsed.skipped.isNotEmpty()) appendParseLog(parsed.skipped)
            prefs.edit().putLong("last_update_time", System.currentTimeMillis()).apply()
            // 拉成功了：今天的失败提醒标记清掉（下次失败重新报）；
            // 顺便检查一次订阅到期 / 剩余流量提醒
            clearTodayFailureFlag(prefs)
            SubReminderNotifier.checkAll(this)

            // 新订阅里没有之前选的节点就回到第一个节点
            var selected = prefs.getString("selected_node", null)
            val names = SubParser.names(parsed.proxies)
            if (selected == null ||
                (selected != ConfigGen.AUTO_GROUP_NAME && !names.contains(selected))
            ) {
                selected = names[0]
                prefs.edit().putString("selected_node", selected).apply()
            }
            val mode = RoutingRules.normalizeMode(prefs.getString("mode", null))
            val adBlock = prefs.getBoolean(
                RoutingRules.PREF_AD_BLOCK, RoutingRules.DEFAULT_AD_BLOCK
            )

            var restartSkipped = false
            if (MiniVpnService.running) {
                // 代理在跑：重写配置并重启核心，新节点立即生效
                // v2.7.5 配置守卫：先校验候选配置，校验不过不写盘、不重启，
                // 旧配置继续用（订阅缓存已更新，下次手动更新/开启时再试）。
                val built = ConfigGen.buildConfig(
                    parsed.proxies, mode, ensureGeoData(mode), adBlock,
                    PerAppNodes.rulesFor(
                        PerAppNodes.parse(
                            prefs.getString(PerAppNodes.PREF_KEY, null)
                        ),
                        names.toSet()
                    )
                )
                // v2.8.0 配置管道：订阅刷新后步骤保留并同样生效（全局 → 当前订阅）。
                val steps = ConfigPipeline.fromJson(prefs.getString("config_pipeline", null))
                val subIdx = SubStore.currentIndex(prefs)
                val subList = SubStore.list(prefs)
                val subName = if (subIdx in subList.indices) subList[subIdx].name else null
                val candidate = try {
                    ConfigPipeline.applyForCurrentSub(built, steps, subName)
                } catch (e: Exception) {
                    result = "订阅已更新，但配置管道应用失败，未应用：" +
                        (e.message ?: e.toString()) + "（旧配置继续用）"
                    finish(result)
                    return
                }
                val guardErr = ConfigGuard.validateYaml(candidate)
                if (guardErr != null) {
                    result = "订阅已更新，但新配置校验失败，未应用：" + guardErr +
                        "（旧配置继续用）"
                    finish(result)
                    return
                }
                ConfigGuard.backupConfig(filesDir)
                try {
                    saveFile("config.yaml", candidate)
                } catch (e: Exception) {
                    ConfigGuard.restoreBackup(filesDir)
                    result = "订阅已更新，但写配置失败，已恢复旧配置：" +
                        (e.message ?: e.toString())
                    finish(result)
                    return
                }
                // 记下用户点关的代数：800ms 内用户点了关就不重开
                val gen = MiniVpnService.lifecycle.currentUserStopGeneration()
                stopService(Intent(this, MiniVpnService::class.java))
                try {
                    Thread.sleep(800)
                } catch (ignored: InterruptedException) {
                }
                if (MiniVpnService.lifecycle.isUserStopGenerationCurrent(gen)) {
                    val i = Intent(this, MiniVpnService::class.java)
                    i.putExtra("node", selected)
                    // minSdk 26：不用再分 O 上下，一律 startForegroundService
                    startForegroundService(i)
                } else {
                    restartSkipped = true
                }
            }
            result = "订阅已自动更新，共 " + parsed.proxies.size + " 个节点" +
                if (parsed.skipped.isEmpty()) "" else "（跳过 " + parsed.skipped.size + " 个）" +
                if (restartSkipped) "（代理已停，不再重开）" else ""
        } catch (e: Exception) {
            // 403 + 曾用浏览器 Cookie = 验证过期：清掉旧 Cookie，
            // 通知里直接写让用户去浏览器导入重新验证（不在后台
            // 悄悄重试，重试多少次都是 403）。
            val host = BrowserSubImport.hostOf(
                getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                    .getString("sub_url", null)
            )
            val hadCookie = host != null && CfCookieStore(this).has(host)
            if (hadCookie && BrowserSubImport.isExpiredAuthError(e.message)) {
                CfCookieStore(this).remove(host!!)
                result = "自动更新订阅失败：验证已过期，请打开 App 用浏览器导入重新验证"
                notifySubFailure(
                    getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE),
                    e, "验证已过期，请用浏览器导入重新验证"
                )
            } else {
                result = "自动更新订阅失败：" + (e.message ?: e.toString())
                // 订阅拉取失败提醒：一天同一个订阅最多报一次（带订阅名 + 原因）
                //（prefs 只在 try 里声明，这里重新取一份）
                notifySubFailure(
                    getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE), e
                )
            }
        }
        finish(result)
    }

    /**
     * 订阅拉取失败提醒：原因按错误信息分类（401 / 404 / 解析失败等），
     * 一天同一个订阅最多报一次；已经报过的当天不再刷屏。
     * overrideMessage 不空时用它当原因（验证过期那条专用）。
     */
    private fun notifySubFailure(
        prefs: SharedPreferences, e: Exception, overrideMessage: String? = null
    ) {
        val url = prefs.getString("sub_url", null)
        val idx = SubStore.currentIndex(prefs)
        val subs = SubStore.list(prefs)
        val name = if (idx in subs.indices) subs[idx].name else null
        SubFailureNotifier.reportFailure(
            this, name, url, overrideMessage ?: e.message
        )
    }

    /** 拉成功了：今天的失败提醒标记清掉，下次失败重新报。 */
    private fun clearTodayFailureFlag(prefs: SharedPreferences) {
        val url = prefs.getString("sub_url", null)
        val idx = SubStore.currentIndex(prefs)
        val subs = SubStore.list(prefs)
        val name = if (idx in subs.indices) subs[idx].name else null
        SubFailureNotifier.clearToday(this, name, url)
    }

    /** 把最终结果写进通知（保留在通知栏，可划掉），然后停掉自己。 */
    private fun finish(result: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(result))
        stopForeground(false)
        if (wakeLock != null && wakeLock!!.isHeld) wakeLock!!.release()
        stopSelf()
    }

    private fun saveFile(name: String, content: String) {
        openFileOutput(name, MODE_PRIVATE).use { fos ->
            fos.write(content.toByteArray(StandardCharsets.UTF_8))
        }
    }

    /**
     * 准备 Geo 分流数据库（assets → home 目录），失败就返回 false 走保底规则。
     * 省内存：只有分流规则模式才需要地理库，全局/直连模式直接返回 false、不拷文件。
     */
    private fun ensureGeoData(mode: String): Boolean {
        if (mode != ConfigGen.MODE_RULE) return false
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

    /** 跳过的节点记进 parse.log（只追加，不含订阅链接与密码）。 */
    private fun appendParseLog(skipped: List<String>) {
        try {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date())
            val sb = StringBuilder()
            sb.append("[").append(ts).append("] 自动更新跳过 ").append(skipped.size)
                .append(" 个节点：\n")
            for (s in skipped) sb.append("  - ").append(s).append("\n")
            openFileOutput("parse.log", MODE_APPEND).use { fos ->
                fos.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
            }
        } catch (ignored: Exception) {
            // 日志写失败不影响更新本身
        }
    }

    private fun createChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID, "订阅更新", NotificationManager.IMPORTANCE_LOW
        )
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val i = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val nb: Notification.Builder = Notification.Builder(this, CHANNEL_ID)
        return nb.setContentTitle("JCGo")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pi)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onDestroy() {
        if (wakeLock != null && wakeLock!!.isHeld) wakeLock!!.release()
        super.onDestroy()
    }
}
