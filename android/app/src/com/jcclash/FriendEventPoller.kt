package com.jcclash

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * “有人用节点”提醒：拉圣何塞的事件接口，筛出没见过的新事件。
 *
 * 只做提醒，不存日志（连接日志只在用户自己的私有仓库里，App 里不留）。
 * 去重只记事件 id（prefs 里的 friend_seen_ids），重启不重复提醒。
 * 首次成功拉取只记基线、不补发历史提醒，不然头一次会一下子刷几十条。
 *
 * 拉取失败（没网、401、超时、解析坏了）都静悄悄，下次闹钟再试，不弹错。
 * 每次拉取记进本软件联网记录（NetGuard），地址是用户自己的服务器。
 */
class FriendEventPoller private constructor() {

    companion object {
        const val ACTION_FRIEND_EVENTS = "com.jcclash.ACTION_FRIEND_EVENTS"

        /** 提醒总开关（默认开）。 */
        const val PREF_ENABLED = "friend_alert_enabled"

        /** 见过的事件 id（只记 id，不记事件内容）。 */
        const val PREF_SEEN_IDS = "friend_seen_ids"

        /** 是否已做过首次同步（做过之后新事件才提醒）。 */
        const val PREF_FIRST_SYNC_DONE = "friend_first_sync_done"

        @JvmStatic
        fun isEnabled(prefs: SharedPreferences): Boolean {
            return prefs.getBoolean(PREF_ENABLED, HiddenFriendAlert.DEFAULT_ENABLED)
        }

        @JvmStatic
        fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
            prefs.edit().putBoolean(PREF_ENABLED, enabled).apply()
        }

        /** 圣何塞订阅链接（没有就返回 null，调用方不轮询）。 */
        @JvmStatic
        fun sanJoseSubUrl(prefs: SharedPreferences): String? {
            val urls = ArrayList<String>()
            for (s in SubStore.list(prefs)) urls.add(s.url)
            // 老版本只有 sub_url 时也算上
            val cur = prefs.getString("sub_url", "") ?: ""
            if (cur.isNotEmpty() && !urls.contains(cur)) urls.add(cur)
            return FriendEvents.findSanJoseSub(urls)
        }

        /** 有没有网（没网不拉，下次再试）。 */
        @JvmStatic
        fun isOnline(ctx: Context): Boolean {
            return try {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager?
                val info = cm?.activeNetworkInfo
                info != null && info.isConnected
            } catch (e: Exception) {
                false
            }
        }

        /**
         * 拉一次并返回新事件（调用方负责发通知）。
         * 开关关着、没有圣何塞订阅、没网、拉取失败时都返回空列表，不抛异常。
         */
        @JvmStatic
        fun pollOnce(ctx: Context): List<FriendEvents.Event> {
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            if (!isEnabled(prefs)) return ArrayList()
            val subUrl = sanJoseSubUrl(prefs) ?: return ArrayList()
            val urlStr = FriendEvents.eventsUrl(subUrl) ?: return ArrayList()
            if (!isOnline(ctx)) return ArrayList()
            val body = try {
                fetch(urlStr)
            } catch (e: Exception) {
                NetGuard.record(ctx.filesDir, "节点提醒", FriendEvents.EVENTS_HOST, "失败 " + e.message)
                return ArrayList()
            }
            val events = try {
                FriendEvents.parseEvents(body)
            } catch (e: Exception) {
                NetGuard.record(ctx.filesDir, "节点提醒", FriendEvents.EVENTS_HOST, "解析失败")
                return ArrayList()
            }
            val seen = prefs.getStringSet(PREF_SEEN_IDS, null)?.toHashSet() ?: HashSet()
            val firstSync = !prefs.contains(PREF_FIRST_SYNC_DONE)
            val fresh = FriendEvents.filterNew(events, seen)
            val batchIds = HashSet<String>()
            for (e in events) batchIds.add(e.id)
            val kept = FriendEvents.pruneSeenIds(seen, batchIds)
            val ed = prefs.edit()
            ed.putStringSet(PREF_SEEN_IDS, kept)
            ed.putBoolean(PREF_FIRST_SYNC_DONE, true)
            ed.apply()
            NetGuard.record(
                ctx.filesDir, "节点提醒", FriendEvents.EVENTS_HOST,
                if (firstSync) "首次同步 " + events.size + " 条" else "成功，新事件 " + fresh.size + " 条"
            )
            // 首次只记基线，不补发历史提醒
            if (firstSync) return ArrayList()
            return fresh
        }

        /** 拉事件接口：认证头复用 SubFetcher 的 userinfo → Basic 逻辑。 */
        @Throws(Exception::class)
        private fun fetch(urlStr: String): String {
            val url = URL(urlStr)
            var conn: HttpURLConnection? = null
            try {
                conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", SubFetcher.USER_AGENT)
                val auth = SubFetcher.basicAuthHeader(url)
                if (auth != null) conn.setRequestProperty("Authorization", auth)
                val code = conn.responseCode
                if (code != 200) throw Exception("事件接口返回 $code")
                val sb = StringBuilder()
                BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) sb.append(line).append('\n')
                }
                return sb.toString()
            } finally {
                conn?.disconnect()
            }
        }
    }
}
