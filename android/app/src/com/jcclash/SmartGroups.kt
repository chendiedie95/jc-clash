package com.jcclash

/**
 * 智能策略组进阶（v2.3.4 追加②）+ 按站点智能选节点（追加③）。
 *
 * 在已有策略组（ProxyGroups，url-test / fallback / load-balance /
 * select）之上加两层：
 * 1. 按网站选节点：每个域名单独指定走哪个节点（DOMAIN-SUFFIX 规则，
 *   拼进配置 rules 最前面，优先级高于分流规则）；
 * 2. 按真实传输速度切：不只看延迟——当前节点实际传得慢了就搬家
 *   （连续 3 次采样都低于阈值才搬，偶尔抖一下不搬）。
 *
 * 追加③ 按站点智能选节点：每个网站单独记它在各个节点上的延迟，
 * 下次访问直接挑该网站最快的节点，分摊到不同节点上防限速。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SmartGroups private constructor() {

    /** 一条“网站 → 节点”规则。 */
    class SiteRule(val domain: String, val node: String)

    companion object {
        /** 连续慢几轮才搬家（偶尔抖一下不搬）。 */
        const val SLOW_ROUNDS_TO_MIGRATE = 3

        /** prefs 键：网站规则（一行一个“域名|节点”）。 */
        const val PREF_SITE_RULES = "site_rules"

        /** 校验一条网站规则：返回中文错误，null 表示可用。 */
        @JvmStatic
        fun validateSiteRule(rule: SiteRule?): String? {
            if (rule == null) return "规则为空"
            val d = rule.domain.trim().lowercase()
            if (d.isEmpty()) return "域名不能为空"
            if (d.contains(" ") || d.contains("/")) return "域名里不能有空格或斜杠"
            val bare = d.removePrefix("*.").removePrefix(".")
            if (!bare.contains(".") || bare.startsWith(".") || bare.endsWith(".")) {
                return "域名格式不对，如 example.com"
            }
            if (rule.node.isBlank()) return "节点不能为空"
            return null
        }

        /** 网站规则转 mihomo 规则（DOMAIN-SUFFIX，拼进 rules 最前面）。 */
        @JvmStatic
        fun siteRuleToConfig(rule: SiteRule): String {
            val d = rule.domain.trim().lowercase()
                .removePrefix("*.").removePrefix(".")
            return "DOMAIN-SUFFIX,$d,${rule.node.trim()}"
        }

        /** 一组网站规则转配置规则列表（坏的跳过）。 */
        @JvmStatic
        fun siteRulesToConfig(rules: List<SiteRule>): List<String> {
            val out = ArrayList<String>()
            for (r in rules) {
                if (validateSiteRule(r) == null) out.add(siteRuleToConfig(r))
            }
            return out
        }

        /** 网站规则存取（prefs 文本，一行一个“域名|节点”）。 */
        @JvmStatic
        fun parseSiteRules(text: String?): List<SiteRule> {
            val out = ArrayList<SiteRule>()
            if (text.isNullOrBlank()) return out
            for (line in text.split("\n")) {
                val parts = line.split("|")
                if (parts.size != 2) continue
                val r = SiteRule(parts[0].trim(), parts[1].trim())
                if (validateSiteRule(r) == null) out.add(r)
            }
            return out
        }

        @JvmStatic
        fun siteRulesToStored(rules: List<SiteRule>): String {
            return rules.joinToString("\n") { it.domain.trim() + "|" + it.node.trim() }
        }

        /** 查某个域名有没有专属节点（精确后缀匹配，最长优先）。 */
        @JvmStatic
        fun nodeForDomain(rules: List<SiteRule>, host: String?): String? {
            if (host.isNullOrBlank()) return null
            val h = host.trim().lowercase().substringBefore(":")
            var best: SiteRule? = null
            for (r in rules) {
                val d = r.domain.trim().lowercase()
                    .removePrefix("*.").removePrefix(".")
                if (h == d || h.endsWith(".$d")) {
                    if (best == null || d.length > best.domain.length) best = r
                }
            }
            return best?.node
        }

        // ---- 按真实传输速度切（不只是延迟） ----

        /**
         * 当前节点连续慢几轮了：samples 是最近若干次采样（字节/秒，
         * 按时间顺序），低于阈值的连续次数达到 SLOW_ROUNDS_TO_MIGRATE
         * 就返回 true（该搬家了）；中间有一次达标就重新数。
         */
        @JvmStatic
        fun shouldMigrateBySpeed(samples: List<Long>, thresholdBps: Long): Boolean {
            if (thresholdBps <= 0) return false
            var slow = 0
            for (s in samples) {
                if (s < thresholdBps) {
                    slow++
                    if (slow >= SLOW_ROUNDS_TO_MIGRATE) return true
                } else {
                    slow = 0
                }
            }
            return false
        }

        /**
         * 搬家挑哪家：从各节点的最近实际速度里挑最快的（排除当前节点）；
         * 没速度数据的退回延迟最低的；都没有返回 null（不搬）。
         */
        @JvmStatic
        fun pickMigrationTarget(
            current: String,
            speedByNode: Map<String, Long>,
            delayByNode: Map<String, Int>
        ): String? {
            val cands = speedByNode.filter { it.key != current && it.value > 0 }
            if (cands.isNotEmpty()) {
                return cands.maxByOrNull { it.value }?.key
            }
            var best: String? = null
            var bestMs = Int.MAX_VALUE
            for ((name, ms) in delayByNode) {
                if (name == current) continue
                if (ms >= 0 && ms < bestMs) { best = name; bestMs = ms }
            }
            return best
        }

        // ---- 追加③：按站点智能选节点 ----

        /**
         * 给定一个网站在各节点上的延迟，挑它最快的节点（分摊到不同
         * 节点上，单个节点被限速也不至于全站都慢）。
         * delays 里 -1/空表示没测过，跳过；全没测过返回 null。
         */
        @JvmStatic
        fun pickFastestForSite(delays: Map<String, Int>?): String? {
            if (delays.isNullOrEmpty()) return null
            var best: String? = null
            var bestMs = Int.MAX_VALUE
            for ((name, ms) in delays) {
                if (ms >= 0 && ms < bestMs) { best = name; bestMs = ms }
            }
            return best
        }

        /**
         * 站点测速缓存是否还新鲜：site → node → (ms, 时间戳)。
         * 没记过、或超过 maxAgeMs 就返回 null（该重测了）。
         */
        @JvmStatic
        fun cachedSiteNode(
            cache: Map<String, Map<String, Pair<Int, Long>>>,
            site: String, nowMs: Long, maxAgeMs: Long
        ): String? {
            val perSite = cache[site] ?: return null
            var best: String? = null
            var bestMs = Int.MAX_VALUE
            for ((node, v) in perSite) {
                if (nowMs - v.second > maxAgeMs) continue
                if (v.first >= 0 && v.first < bestMs) { best = node; bestMs = v.first }
            }
            return best
        }
    }
}
