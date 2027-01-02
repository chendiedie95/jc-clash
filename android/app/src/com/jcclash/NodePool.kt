package com.jcclash

import java.security.MessageDigest

/**
 * v2.9.0 节点池 + 拼装配置（轻量版，对标 Verge 的 Composed Profile）。
 *
 * 各订阅的节点汇进一个池；用户跨订阅挑节点拼一个自定义分组
 * （select / url-test），刷新订阅后靠节点 ID 认得出同一节点，
 * 收藏和测速记录不丢。先不做完整 composed.yaml 配方与 dialer
 * 链式中继，那是进阶。
 *
 * 节点 ID 的做法（lock 式）：
 * - ID 由节点身份指纹派生：type / server / port / uuid / password /
 *   username / cipher / sni / auth-key 等身份字段拼成规范串，
 *   SHA-256 取前 12 位十六进制，前缀 "n-"。同一节点（哪怕改了名）
 *   永远是同一个 ID；名字不进指纹，改名不断链。
 * - 池里每条记录同时记着该节点在各订阅里的名字（lock）：
 *   订阅刷新后先按名字找 lock，找不到再按指纹找——改了名的节点
 *   靠指纹认回来，名字按新订阅更新；收藏、测速、探针这些按名
 *   存的记录，靠 renameMap（旧名 → 新名）修回来。
 * - 指纹只存哈希，不存密码原文；日志里不打印指纹以外的身份字段。
 *
 * 拼装分组（ComposedGroup）：
 * - 成员存节点 ID，不存名字；生成配置时按池里当前的名字解析，
 *   不在当前节点列表里的成员直接丢掉（并计数），不让坏成员拦住
 *   核心启动；名字与内置组（PROXY / GLOBAL / 自动选择）冲突的组不建。
 * - 类型只支持 select 与 url-test（拼装分组的核心用途是手动选
 *   或自动选最快；fallback / load-balance 走自建策略组）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 持久化：池与分组各一份 JSON（prefs 里 node_pool_v1 /
 * composed_groups_v1），格式见 toJson / fromJson。
 */
class NodePool private constructor() {

    /** 池里一条节点记录。 */
    class Entry(
        /** 节点 ID（"n-" + 指纹前 12 位），全局稳定。 */
        @JvmField val id: String,
        /** 来源订阅的键（订阅 URL；扫码/本地节点为 "local"）。 */
        @JvmField var subKey: String,
        /** 该节点在来源订阅里的当前名字（lock：刷新后按这个名字认）。 */
        @JvmField var name: String,
        @JvmField val type: String,
        @JvmField val server: String,
        @JvmField val port: Int,
        /** 身份指纹（SHA-256 十六进制全串，不含名字）。 */
        @JvmField val fingerprint: String,
        @JvmField val firstSeenMs: Long,
        @JvmField var lastSeenMs: Long
    )

    /** 一次订阅刷新的结果。 */
    class RefreshReport(
        @JvmField val added: Int,
        @JvmField val kept: Int,
        /** 改了名的节点：旧名 → 新名（收藏/测速记录靠这个修回来）。 */
        @JvmField val renamed: Map<String, String>,
        /** 本订阅里消失的节点名（池里记录还在，只是不再属于这次刷新）。 */
        @JvmField val removed: List<String>
    )

    /** 拼装分组：跨订阅挑节点拼成的自定义组。 */
    class ComposedGroup(
        @JvmField val name: String,
        /** "select" 或 "url-test"。 */
        @JvmField val type: String,
        /** 成员节点 ID（按池里的顺序，不存名字）。 */
        @JvmField val memberIds: List<String>
    ) {
        /** 解析成配置里的 proxy-groups 条目：ID → 当前名字，丢掉已不在的。 */
        fun resolveMembers(pool: Pool, allNames: List<String>): Pair<List<String>, Int> {
            val names = ArrayList<String>()
            var dropped = 0
            for (id in memberIds) {
                val e = pool.byId(id)
                if (e == null || !allNames.contains(e.name)) {
                    dropped++
                    continue
                }
                if (!names.contains(e.name)) names.add(e.name)
            }
            return Pair(names, dropped)
        }

        /** 转 mihomo proxy-groups 里的 map（成员已解析成名字）。 */
        fun toGroupMap(memberNames: List<String>): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            m["name"] = name
            m["type"] = type
            if (type == "url-test") {
                m["url"] = ConfigGen.DELAY_TEST_URL
                m["interval"] = 300
                m["tolerance"] = 50
                m["lazy"] = true
            }
            m["proxies"] = ArrayList(memberNames)
            return m
        }
    }

    /** 节点池本体（内存里一份，调用方负责存盘）。 */
    class Pool {
        private val byIdMap = LinkedHashMap<String, Entry>()
        /** 订阅键 + 名字 → 节点 ID（lock，刷新后按名字认节点）。 */
        private val lock = LinkedHashMap<String, String>()

        fun size(): Int = byIdMap.size

        fun byId(id: String): Entry? = byIdMap[id]

        fun all(): List<Entry> = ArrayList(byIdMap.values)

        /** 某订阅的节点名 → ID（lock 快照，探针缓存改键、收藏修名用）。 */
        fun nameToIdMap(subKey: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((k, v) in lock) {
                if (k.startsWith(subKey + "\n")) out[k.substring(subKey.length + 1)] = v
            }
            return out
        }

        /** 全部订阅的名字 → ID（不分订阅；重名时先出现的为准）。 */
        fun allNameToIdMap(): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (e in byIdMap.values) {
                if (!out.containsKey(e.name)) out[e.name] = e.id
            }
            return out
        }

        /** 按名字找节点 ID（先按 lock，找不到按当前名字扫池）。 */
        fun idForName(subKey: String, name: String): String? {
            lock[subKey + "\n" + name]?.let { return it }
            for (e in byIdMap.values) if (e.name == name) return e.id
            return null
        }

        /**
         * 把一个节点解析进池（新建或更新），返回它的 ID。
         * 同名不同指纹 = 订阅里这个名字换了节点：旧记录改名留档，
         * 新节点按指纹另建 ID（收藏跟的是旧 ID，不会串到新节点上）。
         */
        fun resolve(subKey: String, proxy: Map<String, Any?>, nowMs: Long): String {
            val name = proxy["name"]?.toString() ?: return ""
            val fp = fingerprint(proxy)
            val id = idForFingerprint(fp)
            val lockKey = subKey + "\n" + name
            val lockedId = lock[lockKey]
            if (lockedId != null && lockedId != id) {
                // 名字还在、指纹变了：订阅把这个名字给了另一个节点。
                // 旧节点记录保留（lastSeen 不动），新节点另建 ID。
                lock[lockKey] = id
            } else {
                lock[lockKey] = id
            }
            val existing = byIdMap[id]
            if (existing != null) {
                existing.subKey = subKey
                existing.name = name
                existing.lastSeenMs = nowMs
                // 改名后清掉该订阅里指着这个 ID 的旧名字 lock，
                // 否则下次刷新还会把旧名当成“改名”再报一次。
                val stale = ArrayList<String>()
                for ((k, v) in lock) {
                    if (v == id && k.startsWith(subKey + "\n") && k != lockKey) stale.add(k)
                }
                for (k in stale) lock.remove(k)
                return id
            }
            val type = proxy["type"]?.toString()?.lowercase() ?: ""
            val server = proxy["server"]?.toString() ?: ""
            val port = proxy["port"]?.toString()?.toIntOrNull() ?: 0
            byIdMap[id] = Entry(id, subKey, name, type, server, port, fp, nowMs, nowMs)
            return id
        }

        /**
         * 一次订阅刷新：把这批节点解析进池，返回新增/保留/改名/消失。
         * 消失的节点记录不删（收藏与测速记录还指着它），只是 lastSeen
         * 停在上次；下次该订阅再出现同名同指纹的节点时自动认回来。
         */
        fun refresh(subKey: String, proxies: List<Map<String, Any?>>, nowMs: Long): RefreshReport {
            // 刷新前：该订阅 lock 里的名字 → ID（用来算改名）。
            val before = nameToIdMap(subKey)
            val seenIds = HashSet<String>()
            var added = 0
            var kept = 0
            for (p in proxies) {
                val name = p["name"]?.toString() ?: continue
                val existed = byIdMap.containsKey(idForFingerprint(fingerprint(p)))
                val id = resolve(subKey, p, nowMs)
                if (id.isEmpty()) continue
                seenIds.add(id)
                if (existed) kept++ else added++
                // 同名节点若指纹变了，resolve 已把 lock 指到新 ID；
                // 旧 ID 的记录还在池里（名字还是旧名），不删。
                @Suppress("UNUSED_VARIABLE")
                val ignored = name
            }
            // 改名：刷新前某名字对应的 ID 在本批里换了名字。
            val renamed = LinkedHashMap<String, String>()
            for ((oldName, oldId) in before) {
                val e = byIdMap[oldId] ?: continue
                if (e.subKey == subKey && e.name != oldName && seenIds.contains(oldId)) {
                    renamed[oldName] = e.name
                }
            }
            // 消失：本订阅之前有的名字，这次刷新里既没同名也没同指纹。
            val removed = ArrayList<String>()
            for ((oldName, oldId) in before) {
                if (renamed.containsKey(oldName)) continue
                val e = byIdMap[oldId] ?: continue
                if (e.subKey == subKey && !seenIds.contains(oldId)) removed.add(oldName)
            }
            return RefreshReport(added, kept, renamed, removed)
        }

        /**
         * 按名存的记录（收藏、测速历史）修回来：旧名 → 新名。
         * 只有“改了名且指纹没变”的节点才修；同名换节点的（指纹变了）
         * 不修，收藏留在旧节点名下，不会串到新节点上。
         */
        fun renameMapFor(oldNameToId: Map<String, String>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((oldName, id) in oldNameToId) {
                val e = byIdMap[id] ?: continue
                if (e.name != oldName) out[oldName] = e.name
            }
            return out
        }

        fun toJson(): String {
            val sb = StringBuilder("{\"entries\":[")
            var i = 0
            for (e in byIdMap.values) {
                if (i++ > 0) sb.append(",")
                sb.append("{\"id\":").append(ConfigGen.jsonQuote(e.id))
                    .append(",\"sub\":").append(ConfigGen.jsonQuote(e.subKey))
                    .append(",\"name\":").append(ConfigGen.jsonQuote(e.name))
                    .append(",\"type\":").append(ConfigGen.jsonQuote(e.type))
                    .append(",\"server\":").append(ConfigGen.jsonQuote(e.server))
                    .append(",\"port\":").append(e.port)
                    .append(",\"fp\":").append(ConfigGen.jsonQuote(e.fingerprint))
                    .append(",\"first\":").append(e.firstSeenMs)
                    .append(",\"last\":").append(e.lastSeenMs).append("}")
            }
            return sb.append("]}").toString()
        }

        companion object {
            @JvmStatic
            fun fromJson(json: String?): Pool {
                val pool = Pool()
                if (json.isNullOrBlank()) return pool
                try {
                    val root = MiniJson.asMap(MiniJson.parse(json)) ?: return pool
                    val list = MiniJson.asList(root["entries"]) ?: return pool
                    for (item in list) {
                        val m = MiniJson.asMap(item) ?: continue
                        val id = MiniJson.str(m, "id") ?: continue
                        val sub = MiniJson.str(m, "sub") ?: ""
                        val name = MiniJson.str(m, "name") ?: continue
                        val type = MiniJson.str(m, "type") ?: ""
                        val server = MiniJson.str(m, "server") ?: ""
                        val port = MiniJson.intVal(m, "port") ?: 0
                        val fp = MiniJson.str(m, "fp") ?: ""
                        val first = (MiniJson.intVal(m, "first") ?: 0).toLong()
                        val last = (MiniJson.intVal(m, "last") ?: first).toLong()
                        val e = Entry(id, sub, name, type, server, port, fp, first, last)
                        pool.byIdMap[id] = e
                        pool.lock[sub + "\n" + name] = id
                    }
                } catch (ignored: Exception) {
                }
                return pool
            }
        }
    }

    companion object {
        /** 拼装分组上限（与自建策略组一致）。 */
        const val MAX_GROUPS = 8

        /** 拼装分组成员上限。 */
        const val MAX_MEMBERS = 64

        /** 扫码/本地节点的订阅键。 */
        const val LOCAL_SUB_KEY = "local"

        /** 身份字段（按固定顺序拼规范串；名字不进指纹，改名不断链）。 */
        private val FINGERPRINT_FIELDS = arrayOf(
            "type", "server", "port", "uuid", "password", "username",
            "cipher", "sni", "servername", "auth-key", "flow", "network"
        )

        /** 节点身份指纹：身份字段规范串的 SHA-256 十六进制。 */
        @JvmStatic
        fun fingerprint(proxy: Map<String, Any?>): String {
            val sb = StringBuilder()
            for (f in FINGERPRINT_FIELDS) {
                val v = proxy[f]?.toString()?.trim() ?: ""
                sb.append(f).append("=").append(v).append("\n")
            }
            return try {
                val md = MessageDigest.getInstance("SHA-256")
                val bytes = md.digest(sb.toString().toByteArray(Charsets.UTF_8))
                val hex = StringBuilder()
                for (b in bytes) hex.append(String.format("%02x", b.toInt() and 0xFF))
                hex.toString()
            } catch (e: Exception) {
                // SHA-256 不可用时退回 hashCode（同一进程内稳定，不跨进程认节点）。
                "fallback-" + sb.toString().hashCode().toString()
            }
        }

        /** 指纹 → 节点 ID（"n-" + 前 12 位十六进制）。 */
        @JvmStatic
        fun idForFingerprint(fp: String): String {
            val clean = fp.removePrefix("fallback-")
            return "n-" + if (clean.length >= 12) clean.substring(0, 12) else clean
        }

        /** 直接给一个节点算 ID（不进池）。 */
        @JvmStatic
        fun idFor(proxy: Map<String, Any?>): String = idForFingerprint(fingerprint(proxy))

        /** 校验拼装分组：返回中文错误列表，空表示可用。 */
        @JvmStatic
        fun validateGroup(
            group: ComposedGroup?,
            pool: Pool?,
            allNames: List<String>
        ): List<String> {
            val errs = ArrayList<String>()
            if (group == null) {
                errs.add("拼装分组为空")
                return errs
            }
            if (group.name.isBlank()) errs.add("分组名字不能为空")
            if (group.name == ConfigGen.AUTO_GROUP_NAME ||
                group.name == ConfigGen.GROUP_NAME ||
                group.name == ConfigGen.GLOBAL_GROUP_NAME
            ) errs.add("名字与内置组冲突，请换个名字")
            if (group.type != "select" && group.type != "url-test") {
                errs.add("拼装分组类型只能是手动选或自动选最快")
            }
            if (group.memberIds.isEmpty()) errs.add("拼装分组至少要选一个节点")
            if (group.memberIds.size > MAX_MEMBERS) errs.add("拼装分组最多 64 个节点")
            if (pool != null) {
                val (names, dropped) = group.resolveMembers(pool, allNames)
                if (names.isEmpty()) errs.add("成员节点都不在当前订阅里")
                if (dropped > 0) errs.add("有 $dropped 个成员不在当前订阅里，会被跳过")
            }
            return errs
        }

        /** 拼装分组列表的 JSON 存取（prefs 里 composed_groups_v1）。 */
        @JvmStatic
        fun groupsToJson(groups: List<ComposedGroup>): String {
            val sb = StringBuilder("[")
            var i = 0
            for (g in groups) {
                if (i++ > 0) sb.append(",")
                sb.append("{\"name\":").append(ConfigGen.jsonQuote(g.name))
                    .append(",\"type\":").append(ConfigGen.jsonQuote(g.type))
                    .append(",\"members\":[")
                var j = 0
                for (id in g.memberIds) {
                    if (j++ > 0) sb.append(",")
                    sb.append(ConfigGen.jsonQuote(id))
                }
                sb.append("]}")
            }
            return sb.append("]").toString()
        }

        @JvmStatic
        fun groupsFromJson(json: String?): List<ComposedGroup> {
            val out = ArrayList<ComposedGroup>()
            if (json.isNullOrBlank()) return out
            try {
                val list = MiniJson.asList(MiniJson.parse(json)) ?: return out
                for (item in list) {
                    val m = MiniJson.asMap(item) ?: continue
                    val name = MiniJson.str(m, "name") ?: continue
                    val type = MiniJson.str(m, "type") ?: "select"
                    val members = ArrayList<String>()
                    val rawMembers = MiniJson.asList(m["members"])
                    if (rawMembers != null) {
                        for (x in rawMembers) if (x != null) members.add(x.toString())
                    }
                    out.add(ComposedGroup(name, type, members))
                }
            } catch (ignored: Exception) {
            }
            return out
        }
    }
}
