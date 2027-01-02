package com.jcclash

/**
 * v2.8.0 退出 IP/ASN 逐节点探针（对标 Verge 的节点池探针，轻量版）。
 *
 * 节点列表里每个节点显示出口 IP 的国家/运营商（不只是延迟）。
 *
 * 机制（诚实说明）：
 * - 真探针只走当前选中节点的出口：经本机混合端口（127.0.0.1:7890）
 *   查 ip-api（ExitInfo 的多源回落，第一源就是 ip-api），拿到的是
 *   该节点真实的出口归属；结果按节点名缓存起来，节点列表里直接显示。
 * - 非当前节点没有独立的出口通道（另起一个核心实例风险太大），
 *   探针结果在“切到该节点时”自动补上：切节点后自动探一次并缓存。
 *   没切过的节点显示“未测”，不编数字、不拿别的节点的出口冒充。
 * - 手动触发：点某个节点的“测出口”，当前节点立即重测；非当前节点
 *   加入待测队列，下次切过去时自动测（队列存在 prefs 里）。
 *
 * 节流（探针烧订阅流量，别全量跑）：
 * - 自动探只针对收藏节点与当前订阅的节点，且每节点 1 小时内最多探一次；
 * - 一批最多 10 个节点；手动触发不受批量上限，只受 1 小时缓存限制
 *   （手动点一次就探一次，但 1 小时内重复点直接返回缓存）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 联网动作由调用方注入（fetch：经混合端口查一次出口归属）。
 */
class NodeExitProbe private constructor() {

    /** 一次探针结果（只存掩码后的 IP，不存完整出口 IP）。 */
    class ProbeResult(
        @JvmField val node: String,
        @JvmField val maskedIp: String,
        @JvmField val country: String,
        @JvmField val org: String,
        @JvmField val ok: Boolean,
        /** 探针时间（毫秒）。 */
        @JvmField val probedAtMs: Long
    ) {
        /** 列表里显示的文案：国家 · 运营商；没测过/测不到如实写。 */
        fun displayText(): String {
            if (!ok) return if (maskedIp.isEmpty() && country.isEmpty()) "未测" else "测不到"
            val c = country.ifEmpty { "未知地区" }
            return if (org.isEmpty()) c else "$c · $org"
        }
    }

    /** 按节点缓存的探针结果（prefs 存一份 JSON）。 */
    class Cache {
        private val map = LinkedHashMap<String, ProbeResult>()

        @Synchronized
        fun put(r: ProbeResult) {
            map[r.node] = r
        }

        @Synchronized
        fun get(node: String): ProbeResult? = map[node]

        @Synchronized
        fun all(): Map<String, ProbeResult> = LinkedHashMap(map)

        @Synchronized
        fun size(): Int = map.size

        @Synchronized
        fun toJson(): String {
            val sb = StringBuilder("[")
            var i = 0
            for ((_, r) in map) {
                if (i++ > 0) sb.append(",")
                sb.append("{\"node\":").append(ConfigGen.jsonQuote(r.node))
                    .append(",\"ip\":").append(ConfigGen.jsonQuote(r.maskedIp))
                    .append(",\"country\":").append(ConfigGen.jsonQuote(r.country))
                    .append(",\"org\":").append(ConfigGen.jsonQuote(r.org))
                    .append(",\"ok\":").append(r.ok)
                    .append(",\"at\":").append(r.probedAtMs).append("}")
            }
            return sb.append("]").toString()
        }

        companion object {
            @JvmStatic
            fun fromJson(json: String?): Cache {
                val c = Cache()
                if (json.isNullOrBlank()) return c
                try {
                    val root = MiniJson.asList(MiniJson.parse(json)) ?: return c
                    for (item in root) {
                        val m = MiniJson.asMap(item) ?: continue
                        val node = MiniJson.str(m, "node") ?: continue
                        val ip = MiniJson.str(m, "ip") ?: ""
                        val country = MiniJson.str(m, "country") ?: ""
                        val org = MiniJson.str(m, "org") ?: ""
                        val ok = MiniJson.boolVal(m, "ok") ?: false
                        val at = (MiniJson.intVal(m, "at") ?: 0).toLong()
                        c.put(ProbeResult(node, ip, country, org, ok, at))
                    }
                } catch (ignored: Exception) {
                }
                return c
            }
        }
    }

    companion object {
        /** 同一节点两次探针至少隔 1 小时。 */
        const val CACHE_TTL_MS = 3600 * 1000L

        /** 自动探一批最多 10 个节点。 */
        const val MAX_BATCH = 10

        /**
         * 该不该探这个节点：
         * - 手动触发：缓存过期才探（1 小时内重复点直接返回缓存）；
         * - 自动：只探收藏节点或当前订阅里的节点，且缓存过期。
         */
        @JvmStatic
        fun shouldProbe(
            isFavorite: Boolean,
            inCurrentGroup: Boolean,
            manual: Boolean,
            nowMs: Long,
            lastProbeMs: Long
        ): Boolean {
            if (nowMs - lastProbeMs < CACHE_TTL_MS) return false
            if (manual) return true
            return isFavorite || inCurrentGroup
        }

        /**
         * 从候选节点里挑一批要探的（节流）：手动触发的优先，其次收藏，
         * 再是当前订阅里的；一批最多 MAX_BATCH 个。
         */
        @JvmStatic
        fun pickBatch(
            candidates: List<String>,
            favorites: Set<String>,
            currentGroup: Set<String>,
            manual: Set<String>,
            cache: Cache?,
            nowMs: Long
        ): List<String> {
            val out = ArrayList<String>()
            val lastProbe = HashMap<String, Long>()
            if (cache != null) {
                for ((n, r) in cache.all()) lastProbe[n] = r.probedAtMs
            }
            // 手动触发的先排（不受收藏/分组限制，只受缓存限制）。
            val ordered = ArrayList<String>()
            for (n in candidates) if (manual.contains(n)) ordered.add(n)
            for (n in candidates) {
                if (manual.contains(n)) continue
                if (favorites.contains(n)) ordered.add(n)
            }
            for (n in candidates) {
                if (manual.contains(n) || favorites.contains(n)) continue
                if (currentGroup.contains(n)) ordered.add(n)
            }
            for (n in ordered) {
                if (out.size >= MAX_BATCH) break
                val last = lastProbe[n] ?: 0L
                if (nowMs - last < CACHE_TTL_MS) continue
                out.add(n)
            }
            return out
        }

        /**
         * 探当前节点：fetch 是调用方注入的出口查询（经混合端口查 ip-api，
         * 见 ExitInfo.fetchMulti）；失败返回 ok=false 的结果，不抛异常。
         */
        @JvmStatic
        fun probeCurrent(
            node: String,
            nowMs: Long,
            fetch: () -> ExitInfo.Result
        ): ProbeResult {
            return try {
                val r = fetch()
                if (r.ok) {
                    ProbeResult(node, r.maskedIp, r.country, r.org, true, nowMs)
                } else {
                    ProbeResult(node, "", "", "", false, nowMs)
                }
            } catch (e: Exception) {
                ProbeResult(node, "", "", "", false, nowMs)
            }
        }
    }
}
