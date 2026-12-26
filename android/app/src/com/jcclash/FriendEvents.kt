package com.jcclash

import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * “有人用节点”提醒：事件接口的纯逻辑（不依赖 Android API，可 JVM 单测）。
 *
 * 服务端是圣何塞上的事件接口（friend-events.json），走订阅同款 Basic
 * 鉴权，只有拿着订阅账号密码的人能拉到——也就是只有用户自己。
 * App 每 15 分钟拉一次，有没见过的事件 id 就发一条系统通知。
 *
 * 隐私边界：App 里不存连接日志、不显示日志（日志只在用户自己的
 * 私有仓库里）。App 里只记“见过的事件 id”用来去重，重启不重复提醒。
 *
 * 认证头不自己发明：直接复用 SubFetcher.basicAuthHeader（v2.2.1 修
 * 401 时加的 userinfo → Basic 逻辑）。
 */
class FriendEvents private constructor() {

    /** 一条连接事件的归属地（接口没给时整个 geo 为 null）。 */
    class Geo(
        @JvmField val country: String,
        @JvmField val region: String,
        @JvmField val city: String,
        @JvmField val isp: String
    )

    /** 一条连接事件。tsEpoch 是秒（接口同时给 ts 字符串与 ts_epoch）。 */
    class Event(
        @JvmField val id: String,
        @JvmField val tsEpoch: Long,
        @JvmField val server: String,
        @JvmField val type: String,
        @JvmField val ip: String,
        @JvmField val geo: Geo?
    )

    companion object {
        /** 事件接口只在圣何塞订阅的同站上。 */
        const val EVENTS_HOST = "sanjose.jian.loc.cc"

        const val EVENTS_PATH = "/friend-events.json"

        /** 去重集合上限（防无限长；接口本身只留最近 100 条）。 */
        const val MAX_SEEN_IDS = 200

        /**
         * 从订阅链接推事件接口地址：只认圣何塞订阅（host 必须是
         * sanjose.jian.loc.cc），scheme + host + 端口 + userinfo 原样保留，
         * 路径换成 /friend-events.json。不是圣何塞订阅返回 null。
         */
        @JvmStatic
        fun eventsUrl(subUrl: String?): String? {
            if (subUrl.isNullOrEmpty()) return null
            val u = try {
                URL(subUrl)
            } catch (e: Exception) {
                return null
            }
            if (!"https".equals(u.protocol, ignoreCase = true)) return null
            if (!EVENTS_HOST.equals(u.host, ignoreCase = true)) return null
            val sb = StringBuilder("https://")
            if (!u.userInfo.isNullOrEmpty()) sb.append(u.userInfo).append("@")
            sb.append(u.host)
            if (u.port != -1) sb.append(":").append(u.port)
            sb.append(EVENTS_PATH)
            return sb.toString()
        }

        /** 在一堆订阅链接里找圣何塞那条（返回原链接，没找到返回 null）。 */
        @JvmStatic
        fun findSanJoseSub(urls: List<String>?): String? {
            if (urls == null) return null
            for (u in urls) {
                try {
                    val url = URL(u)
                    if ("https".equals(url.protocol, ignoreCase = true) &&
                        EVENTS_HOST.equals(url.host, ignoreCase = true)
                    ) return u
                } catch (ignored: Exception) {
                }
            }
            return null
        }

        /**
         * 解析 {"events": [...]}。字段缺了用默认值顶上去（geo 缺了就是
         * null）；整段不是 JSON 对象、或 events 不是数组时抛异常。
         * 没 id 的条目直接跳过（没法去重）。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun parseEvents(json: String?): List<Event> {
            val root = Json.obj(Json.parse(json)) ?: throw Exception("事件 JSON 不是对象")
            val arr = Json.arr(root["events"]) ?: return ArrayList()
            val out = ArrayList<Event>()
            for (item in arr) {
                val m = Json.obj(item) ?: continue
                val id = Json.str(m, "id", "")
                if (id.isEmpty()) continue
                var epoch = Json.num(m, "ts_epoch", 0)
                if (epoch <= 0) epoch = parseIsoToEpoch(Json.str(m, "ts", ""))
                val geoMap = Json.obj(m["geo"])
                val geo = if (geoMap == null) null else Geo(
                    Json.str(geoMap, "country", ""),
                    Json.str(geoMap, "regionName", ""),
                    Json.str(geoMap, "city", ""),
                    Json.str(geoMap, "isp", "")
                )
                out.add(
                    Event(
                        id,
                        epoch,
                        Json.str(m, "server", ""),
                        Json.str(m, "type", ""),
                        Json.str(m, "ip", ""),
                        geo
                    )
                )
            }
            return out
        }

        /** ISO 时间转 epoch 秒；转不了返回 0（ts_epoch 优先，ISO 只是兜底）。 */
        @JvmStatic
        fun parseIsoToEpoch(iso: String): Long {
            if (iso.isEmpty()) return 0
            val patterns = arrayOf(
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ssXXX"
            )
            for (p in patterns) {
                try {
                    val f = SimpleDateFormat(p, Locale.US)
                    f.timeZone = TimeZone.getTimeZone("UTC")
                    val d = f.parse(iso) ?: continue
                    return d.time / 1000
                } catch (ignored: Exception) {
                }
            }
            return 0
        }

        /** 没见过的新事件（按 id 去重，保持接口返回的顺序）。 */
        @JvmStatic
        fun filterNew(events: List<Event>, seenIds: Set<String>?): List<Event> {
            val seen = seenIds ?: emptySet()
            val out = ArrayList<Event>()
            for (e in events) if (!seen.contains(e.id)) out.add(e)
            return out
        }

        /**
         * 去重集合瘦身：只留还在新批次里的 id；批次为空时原样保留（接口
         * 偶尔回空列表不能把去重状态清掉，否则旧事件会重复提醒）。
         * 超上限时只留新批次的 id。
         */
        @JvmStatic
        fun pruneSeenIds(seenIds: Set<String>?, batchIds: Set<String>): Set<String> {
            if (batchIds.isEmpty()) return seenIds ?: emptySet()
            val out = HashSet<String>()
            if (seenIds != null) {
                for (id in seenIds) if (batchIds.contains(id)) out.add(id)
            }
            out.addAll(batchIds)
            return if (out.size > MAX_SEEN_IDS) batchIds else out
        }

        /** 归属地拼成一句：国家 省 市 运营商，空的跳过；全空返回“归属地未知”。 */
        @JvmStatic
        fun geoText(geo: Geo?): String {
            if (geo == null) return "归属地未知"
            val parts = ArrayList<String>()
            if (geo.country.isNotEmpty()) parts.add(geo.country)
            if (geo.region.isNotEmpty()) parts.add(geo.region)
            if (geo.city.isNotEmpty()) parts.add(geo.city)
            if (geo.isp.isNotEmpty()) parts.add(geo.isp)
            return if (parts.isEmpty()) "归属地未知" else parts.joinToString(" ")
        }

        /** 事件类型说成人话。 */
        @JvmStatic
        fun typeText(type: String): String = when (type) {
            "friend_online" -> "朋友上线"
            "friend_offline" -> "朋友下线"
            "new_ip" -> "陌生 IP 连上"
            else -> "有人用节点"
        }

        /** 服务器说成人话（目前只有 sanjose，以后接别的站直接加）。 */
        @JvmStatic
        fun serverText(server: String): String = when (server) {
            "sanjose" -> "圣何塞"
            "yunyoo" -> "云悠"
            "singapore" -> "新加坡"
            "hax" -> "Hax"
            "neoheberg" -> "Neoheberg"
            else -> if (server.isEmpty()) "节点" else server
        }

        /** 通知正文：一行写清服务器、什么事、IP、归属地。 */
        @JvmStatic
        fun describe(e: Event): String {
            val sb = StringBuilder()
            sb.append(serverText(e.server)).append(" · ").append(typeText(e.type))
            if (e.ip.isNotEmpty()) sb.append(" · ").append(e.ip)
            sb.append(" · ").append(geoText(e.geo))
            return sb.toString()
        }

        /** epoch 秒转本地时间 "12-21 13:30"（纯函数，用本机时区）。 */
        @JvmStatic
        fun formatLocalTime(epochSec: Long): String {
            if (epochSec <= 0) return "—"
            val f = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
            f.timeZone = TimeZone.getDefault()
            return f.format(Date(epochSec * 1000))
        }

        /** 这轮要不要拉：开关开着、有圣何塞订阅、有网，三样齐了才拉。 */
        @JvmStatic
        fun shouldPoll(enabled: Boolean, hasSanJoseSub: Boolean, online: Boolean): Boolean {
            return enabled && hasSanJoseSub && online
        }
    }
}
