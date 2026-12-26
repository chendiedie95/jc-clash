package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.IBinder
import android.os.PowerManager
import java.io.File

/**
 * 定时自动测速的后台服务（v2.3.5，闹钟触发）：
 *
 * 流程：按 AutoOps.shouldSpeedTest 判定该不该跑（代理没开 /
 * 不在 Wi-Fi 下 / 没到间隔就跳过，只排下一次、不报错）→
 * 逐个节点测速 → 挑最快的（AutoOps.pickFastest）→
 * 比当前节点快就切过去（代理在跑时重启核心生效）→
 * 测速结果记进稳定性记录与延迟档案 → 发一条通知告诉用户结果 →
 * 排下一次闹钟，自己停掉。
 *
 * 测速方法：TCP 测速（直连节点服务器握手，开关没开也能测的
 * 那种，这里代理开着才跑）优先；Hy2 / TUIC 这类走 UDP 的，
 * TCP 握手不适用，改走 HTTP 真活检测（过本机控制器，
 * 控制器不通就记“没测到”，不编数字）；开关没开、控制器不通、
 * 节点没服务器地址的，一律跳过、不记假成绩。
 * 前台服务 + 短时 WakeLock，保证手机休眠时也能把这几秒的活干完。
 */
class SpeedTestService : Service() {

    companion object {
        private const val NOTIF_ID = 5
        private const val CHANNEL_ID = "jc_clash_speedtest"
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(POWER_SERVICE) as PowerManager?
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JCClash:SpeedTest")
            wakeLock?.acquire(120 * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("正在定时测速…"))
        Thread { doRun() }.start()
        return START_NOT_STICKY
    }

    private fun doRun() {
        var result: String? = null
        try {
            val prefs: SharedPreferences =
                getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
            if (!prefs.getBoolean("speedtest_on", false)) {
                finish(null)
                return
            }
            val nowMs = System.currentTimeMillis()
            val intervalH = prefs.getInt("speedtest_interval_h", 1)
            val wifiOnly = prefs.getBoolean("speedtest_wifi_only", true)
            val lastRun = prefs.getLong("last_speedtest_ms", 0L)
            if (!SpeedTestAlarm.shouldRunNow(
                    MiniVpnService.running, wifiOnly, isWifiNow(),
                    lastRun, nowMs, intervalH
                )
            ) {
                // 没到时间 / 代理没开 / 不在 Wi-Fi 下：跳过这次，不报错
                finish(null)
                return
            }
            val proxies = try {
                SubStore.loadProxies(prefs, filesDir)
            } catch (e: Exception) {
                emptyList()
            }
            if (proxies.isEmpty()) {
                finish("定时测速跳过：没有可测的节点")
                return
            }
            val testUrl = DelayTester.resolveTestUrl(
                prefs.getString(DelayTester.PREF_DELAY_URL_PRESET, null),
                prefs.getString(DelayTester.PREF_DELAY_URL_CUSTOM, null)
            )
            val delays = HashMap<String, Int>()
            for (proxy in proxies) {
                val name = proxy["name"]?.toString() ?: continue
                val ms = measureOne(proxy, testUrl)
                if (ms != null && ms >= 0) {
                    delays[name] = ms
                    NodeStability.record(filesDir, name, true, nowMs)
                    DelayArchive.record(filesDir, name, ms, nowMs)
                } else if (ms != null) {
                    NodeStability.record(filesDir, name, false, nowMs)
                    DelayArchive.record(filesDir, name, -1, nowMs)
                }
            }
            prefs.edit().putLong("last_speedtest_ms", nowMs).apply()
            if (delays.isNotEmpty()) {
                prefs.edit().putString(
                    "node_delays",
                    delays.entries.joinToString("\n") { it.key + "=" + it.value }
                ).apply()
            }
            val best = AutoOps.pickFastest(delays)
            val current = prefs.getString("selected_node", null)
            result = if (delays.isEmpty()) {
                "定时测速完成：没有节点测通"
            } else if (best != null && best != current &&
                MiniVpnService.running
            ) {
                NodeSwitcher.switch(this, best)
                "定时测速完成：最快的是「" + best + "」，已自动切过去"
            } else if (best != null) {
                "定时测速完成：最快的是「" + best + "」"
            } else {
                "定时测速完成：没有节点测通"
            }
        } catch (e: Exception) {
            result = "定时测速失败：" + (e.message ?: e.toString())
        }
        finish(result)
    }

    /**
     * 测一个节点：TCP 适用就直连握手；Hy2 / TUIC 走 UDP、
     * TCP 不适用时改走 HTTP 真活检测（控制器不通就返回 null，
     * 不编数字）；测不到返回 -1（记不通），跳过返回 null。
     */
    private fun measureOne(proxy: Map<String, Any?>, testUrl: String): Int? {
        val type = (proxy["type"] as? String)?.lowercase() ?: return null
        return try {
            if (DelayTester.tcpApplies(type)) {
                val sp = DelayTester.serverPortFor(proxy) ?: return null
                val r = DelayTester.testTcpDelay(sp.first, sp.second)
                if (r.ok()) r.ms else -1
            } else {
                if (!MiniVpnService.running) return null
                val name = proxy["name"]?.toString() ?: return null
                val live = DelayTester.testLivenessDetailed(
                    name, testUrl, DelayTester.LIVENESS_TIMEOUT_MS
                )
                if (live.avgMs >= 0) live.avgMs else -1
            }
        } catch (ignored: Exception) {
            null
        }
    }

    /** 当前 Wi-Fi 是不是连着（定时测速的 Wi-Fi 判断用）。 */
    private fun isWifiNow(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
            val info = cm.activeNetworkInfo
            info != null && info.isConnected &&
                info.type == android.net.ConnectivityManager.TYPE_WIFI
        } catch (e: Exception) {
            false
        }
    }

    /** 结果写进通知（result 为 null 时只更新成“已完成”不打扰，直接停掉）。 */
    private fun finish(result: String?) {
        try {
            SpeedTestScheduler.schedule(this)
        } catch (ignored: Exception) {
        }
        if (result != null) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(result))
        }
        stopForeground(false)
        if (wakeLock != null && wakeLock!!.isHeld) wakeLock!!.release()
        stopSelf()
    }

    private fun createChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID, "定时测速", NotificationManager.IMPORTANCE_LOW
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
