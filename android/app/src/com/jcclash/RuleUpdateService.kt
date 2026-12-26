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
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * 规则订阅自动更新的后台服务（v2.3.5，闹钟触发，也可由“更多”手动触发）：
 *
 * 流程：按当前规则源（RuleSources）跑 RuleUpdate.update()——
 * 每天检查一次，先拿上游 release 的 tag，再拉各文件的 .sha256sum
 * 跟本地哈希比对，不一样才下载；下载完再验哈希，通过才替换旧文件，
 * 任何一步失败都保留旧缓存。失败时按 AutoOps.retryDelayMs 指数退避
 * 最多重试 3 轮（短时前台服务 3 分钟内必须结束，退避总共不到 10 秒，
 * 下载两个文件一般够；超时被系统杀掉也没关系，旧文件还在，下次再试）。
 *
 * 更新成功且代理正在以规则模式跑时，重启一次核心让新数据库生效
 * （只重启核心，不改配置；非规则模式不用重启，文件下次启动时才用）。
 * 没更新（已是最新 / 没到检查时间）就不打扰；更新了或失败了才发通知。
 * 前台服务 + 短时 WakeLock，保证手机休眠时也能把这几分钟的活干完。
 */
class RuleUpdateService : Service() {

    companion object {
        private const val NOTIF_ID = 6
        private const val CHANNEL_ID = "jc_clash_rules"

        /** 手动触发时传 true：跳过“没到检查时间”的限制，立即检查一次。 */
        const val EXTRA_FORCE = "force"
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(POWER_SERVICE) as PowerManager?
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JCClash:RuleUpdate")
            wakeLock?.acquire(150 * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val force = intent?.getBooleanExtra(EXTRA_FORCE, false) ?: false
        startForeground(NOTIF_ID, buildNotification("正在检查规则更新…"))
        Thread { doRun(force) }.start()
        return START_NOT_STICKY
    }

    private fun doRun(force: Boolean) {
        var result: RuleUpdate.Outcome? = null
        try {
            val prefs: SharedPreferences =
                getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
            val source = RuleSources.sourceById(
                prefs.getString(RuleSources.PREF_SOURCE, "meta")
            )
            val fetcher = HttpFetcher()
            var attempt = 0
            while (true) {
                attempt++
                val lastCheck = if (force && attempt == 1) 0L
                    else prefs.getLong(RuleUpdate.PREF_LAST_CHECK, 0L)
                val localTag = prefs.getString(RuleUpdate.PREF_LOCAL_TAG, null)
                result = RuleUpdate.update(
                    source, filesDir, localTag, lastCheck,
                    System.currentTimeMillis(), fetcher
                )
                if (result.status != RuleUpdate.Status.FAILED || attempt >= 3) break
                // 失败重试：指数退避（1 秒、2 秒），旧缓存一直保留着
                try {
                    Thread.sleep(AutoOps.retryDelayMs(attempt))
                } catch (ignored: InterruptedException) {
                    break
                }
            }
            val outcome = result
            if (outcome != null && outcome.status != RuleUpdate.Status.SKIPPED_NOT_DUE) {
                prefs.edit().putLong(
                    RuleUpdate.PREF_LAST_CHECK, System.currentTimeMillis()
                ).apply()
                if (outcome.remoteTag != null) {
                    prefs.edit().putString(RuleUpdate.PREF_LOCAL_TAG, outcome.remoteTag).apply()
                }
            }
            if (outcome != null && outcome.status == RuleUpdate.Status.UPDATED) {
                // 规则模式 + 代理在跑：重启核心让新数据库生效
                val mode = RoutingRules.normalizeMode(prefs.getString("mode", null))
                if (mode == ConfigGen.MODE_RULE && MiniVpnService.running) {
                    val node = prefs.getString("selected_node", null)
                    if (!node.isNullOrBlank()) NodeSwitcher.switch(this, node)
                }
            }
        } catch (e: Exception) {
            result = RuleUpdate.Outcome(
                RuleUpdate.Status.FAILED,
                "规则更新失败：" + (e.message ?: e.toString()), emptyList(), null
            )
        }
        finish(result)
    }

    /** 结果写进通知：已是最新 / 没到时间就不打扰；更新了或失败了才通知。 */
    private fun finish(outcome: RuleUpdate.Outcome?) {
        val text = outcome?.message
        val notify = outcome != null &&
            (outcome.status == RuleUpdate.Status.UPDATED ||
                outcome.status == RuleUpdate.Status.FAILED)
        if (notify && text != null) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(text))
        }
        stopForeground(false)
        if (wakeLock != null && wakeLock!!.isHeld) wakeLock!!.release()
        stopSelf()
    }

    /** RuleUpdate 的 HttpURLConnection 实现（只走 https，超时 15/60 秒）。 */
    private class HttpFetcher : RuleUpdate.Fetcher {
        override fun getText(url: String): String? {
            var conn: HttpURLConnection? = null
            try {
                if (!url.startsWith("https://")) return null
                conn = (URL(url).openConnection() as HttpURLConnection)
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "JCGo/2.3.5")
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                if (conn.responseCode != 200) return null
                val sb = StringBuilder()
                BufferedReader(
                    InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)
                ).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        sb.append(line).append('\n')
                    }
                }
                return sb.toString()
            } catch (e: Exception) {
                return null
            } finally {
                conn?.disconnect()
            }
        }

        override fun getBytes(url: String): ByteArray? {
            var conn: HttpURLConnection? = null
            try {
                if (!url.startsWith("https://")) return null
                conn = (URL(url).openConnection() as HttpURLConnection)
                conn.connectTimeout = 15000
                conn.readTimeout = 60000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "JCGo/2.3.5")
                if (conn.responseCode != 200) return null
                conn.inputStream.use { ins -> return ins.readBytes() }
            } catch (e: Exception) {
                return null
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun createChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID, "规则更新", NotificationManager.IMPORTANCE_LOW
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
