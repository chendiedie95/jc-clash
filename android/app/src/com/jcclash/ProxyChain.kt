package com.jcclash

/**
 * 链式代理（v2.3.4 追加⑤）：机场入口 + 自建 VPS 落地。
 *
 * 做法：2–8 个节点拖动排序，排好就是一条链——流量先走第 1 个
 * （入口），再经中间节点，最后从最后一个（落地）出去。
 * mihomo 原生支持：代理的 dialer-proxy 字段指定它的出站走哪个
 * 代理；链上第 i 个节点的 dialer-proxy 就是第 i+1 个节点。
 *
 * 例：链 [机场A, 自建B] → 机场A 的 dialer-proxy = 自建B，
 * 流量：手机 → 机场A → 自建B → 目标网站；网站看到的是自建B
 * 的 IP（落地），机场只看到加密流量。
 *
 * 整条链路的延迟估算 = 各跳延迟之和（实测以真连为准）。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class ProxyChain private constructor() {
    companion object {
        /** 链最短 2 个节点。 */
        const val MIN_CHAIN = 2

        /** 链最长 8 个节点（再长延迟受不了）。 */
        const val MAX_CHAIN = 8

        /** prefs 键：链（逗号分隔，顺序就是链的顺序）。 */
        const val PREF_CHAIN = "proxy_chain"

        /** 校验一条链：返回中文错误列表，空表示可用。 */
        @JvmStatic
        fun validate(chain: List<String>?, allNodes: List<String>): List<String> {
            val errs = ArrayList<String>()
            if (chain == null || chain.isEmpty()) {
                errs.add("链是空的，至少选 2 个节点")
                return errs
            }
            if (chain.size < MIN_CHAIN) errs.add("链至少要 2 个节点")
            if (chain.size > MAX_CHAIN) errs.add("链最多 8 个节点")
            val seen = HashSet<String>()
            for (n in chain) {
                if (!seen.add(n)) errs.add("节点重复：" + n)
                if (!allNodes.contains(n)) errs.add("节点不存在：" + n)
            }
            return errs
        }

        /**
         * 链转 dialer-proxy 覆盖：节点名 → 它的出站走谁。
         * 链上最后一个（落地）不设，前面每个的出站都是下一个。
         */
        @JvmStatic
        fun overrides(chain: List<String>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (i in 0 until chain.size - 1) {
                out[chain[i]] = chain[i + 1]
            }
            return out
        }

        /** 整条链的延迟估算：各跳延迟之和（没测过的跳按 0 算）。 */
        @JvmStatic
        fun estimateDelayMs(chain: List<String>, delayByNode: Map<String, Int>): Int {
            var sum = 0
            var any = false
            for (n in chain) {
                val ms = delayByNode[n]
                if (ms != null && ms >= 0) {
                    sum += ms
                    any = true
                }
            }
            return if (any) sum else -1
        }

        /** 链的显示文本：A → B → C。 */
        @JvmStatic
        fun displayText(chain: List<String>): String {
            return chain.joinToString(" → ")
        }

        /** 链存取（prefs 文本，逗号分隔）。 */
        @JvmStatic
        fun parseStored(text: String?): List<String> {
            if (text.isNullOrBlank()) return emptyList()
            return text.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        }

        @JvmStatic
        fun toStored(chain: List<String>): String {
            return chain.joinToString(",") { it.replace(",", "") }
        }
    }
}
