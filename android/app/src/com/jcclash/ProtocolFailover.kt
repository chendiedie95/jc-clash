package com.jcclash

/**
 * 协议级故障转移（v2.3.4 新加②）：VLESS 不通自动试 Hy2。
 *
 * 不只是换节点：同一台服务器常常同时提供多种协议
 * （VLESS + Hy2 / TUIC），VLESS 链路被封了，换个协议
 * 可能就通了——所以先在同一台服务器上换协议，实在不行
 * 再换节点。
 *
 * 判定：当前节点连续失败（复用 StableFailover 的三轮确认），
 * 先找“同一服务器（server 相同）不同协议”的候选，
 * 按优先级 Hy2 > TUIC > Trojan > VMess > VLESS 挑；
 * 没有同服务器候选时退回普通换节点（AutoFailover.pickNext）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class ProtocolFailover private constructor() {
    companion object {
        /** 换协议时的优先级（从高到低）。 */
        private val PROTOCOL_PRIORITY = listOf(
            "hysteria2", "tuic", "trojan", "vmess", "vless", "ss", "anytls"
        )

        @JvmStatic
        fun protocolPriority(proto: String?): Int {
            val p = proto?.trim()?.lowercase() ?: ""
            val idx = PROTOCOL_PRIORITY.indexOf(p)
            return if (idx < 0) PROTOCOL_PRIORITY.size else idx
        }

        /** 从节点 map 里取服务器地址。 */
        @JvmStatic
        fun serverOf(proxy: Map<String, Any?>?): String {
            return proxy?.get("server")?.toString()?.trim() ?: ""
        }

        /**
         * 找同服务器不同协议的候选：返回按优先级排好的节点名列表。
         * current 是当前节点名，proxies 是全部节点 map。
         */
        @JvmStatic
        fun sameServerCandidates(
            current: String,
            proxies: List<Map<String, Any?>>
        ): List<String> {
            var curServer = ""
            var curProto = ""
            for (p in proxies) {
                val name = SubParser.names(listOf(p)).firstOrNull() ?: continue
                if (name == current) {
                    curServer = serverOf(p)
                    curProto = SubRewrite.protocolOf(p)
                    break
                }
            }
            if (curServer.isEmpty()) return emptyList()
            val out = ArrayList<Pair<String, Int>>()
            for (p in proxies) {
                val name = SubParser.names(listOf(p)).firstOrNull() ?: continue
                if (name == current) continue
                if (serverOf(p) != curServer) continue
                val proto = SubRewrite.protocolOf(p)
                if (proto.isEmpty() || proto == curProto) continue
                out.add(Pair(name, protocolPriority(proto)))
            }
            out.sortBy { it.second }
            return out.map { it.first }
        }

        /**
         * 协议级转移决策：先同服务器换协议，没有再换节点。
         * 返回 Pair(目标节点, 是不是换协议)。
         */
        @JvmStatic
        fun pickFallback(
            current: String,
            proxies: List<Map<String, Any?>>,
            delayCandidates: List<AutoFailover.Candidate>
        ): Pair<String?, Boolean> {
            val same = sameServerCandidates(current, proxies)
            if (same.isNotEmpty()) return Pair(same[0], true)
            return Pair(AutoFailover.pickNext(current, delayCandidates), false)
        }

        /** 转移通知文本。 */
        @JvmStatic
        fun switchText(from: String, to: String, protocolSwitch: Boolean): String {
            return if (protocolSwitch) {
                "节点「$from」不通，已在同一服务器上换协议切到「$to」"
            } else {
                "节点「$from」不通，同服务器没有其他协议，已换节点到「$to」"
            }
        }
    }
}
