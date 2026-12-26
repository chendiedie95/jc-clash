package com.jcclash

/**
 * 规则路径可视化（v2.3.4 追加⑦）：“这条连接为什么走了代理”画成一条线。
 *
 * 给一条连接（域名、命中规则、出口节点）生成一条中文路径：
 *   域名 → 命中规则 → 规则意思 → 出口 → 结果
 * 例如：
 *   example.com → MATCH → 兜底规则 → 节点「圣何塞」→ 走代理
 *   baidu.com → GEOSITE,CN → 国内域名直连 → DIRECT → 直连
 *   ads.example.com → GEOSITE,CATEGORY-ADS-ALL → 广告拦截 → REJECT → 已拦截
 *
 * 纯文本步骤（界面上按步骤画成一条线）；规则含义来自
 * RoutingRules / ConfigGen 的规则表，不硬编新含义。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class RuleTrace private constructor() {

    /** 路径上的一步。 */
    class Step(
        /** 步骤标题，如“命中规则”。 */
        @JvmField val title: String,
        /** 步骤内容，如“GEOSITE,CN”。 */
        @JvmField val detail: String
    )

    companion object {
        /** 规则的中文意思（常见规则；没列出来的按原文显示）。 */
        @JvmStatic
        fun ruleMeaning(rule: String?): String {
            if (rule.isNullOrBlank()) return "没命中规则"
            val r = rule.trim().uppercase()
            return when {
                r.startsWith("GEOSITE,CN") -> "国内域名，直连"
                r.startsWith("GEOIP,CN") -> "国内 IP，直连"
                r.startsWith("GEOSITE,CATEGORY-ADS") -> "广告域名，拦截"
                r.startsWith("GEOSITE,") -> "国外域名，走代理"
                r.startsWith("GEOIP,") -> "国外 IP，走代理"
                r.startsWith("DOMAIN-SUFFIX,") -> "自建域名规则"
                r.startsWith("DOMAIN,") -> "自建域名规则"
                r.startsWith("DOMAIN-KEYWORD,") -> "自建关键词规则"
                r.startsWith("IP-CIDR") -> "自建 IP 规则"
                r.startsWith("PROCESS-NAME,") -> "分应用规则"
                r == "MATCH" -> "兜底规则（前面都没命中）"
                r == "DIRECT" -> "直连"
                r == "REJECT" -> "拦截"
                else -> "规则：" + rule.trim()
            }
        }

        /** 出口的中文意思。 */
        @JvmStatic
        fun nodeMeaning(node: String?): String {
            if (node.isNullOrBlank()) return "未知"
            return when (node.trim().uppercase()) {
                "DIRECT" -> "直连（不走代理）"
                "REJECT" -> "已拦截（不联网）"
                else -> "走代理（节点「" + node.trim() + "」）"
            }
        }

        /** 生成路径步骤（host、rule、node 来自 ConnectionsClient.Conn）。 */
        @JvmStatic
        fun trace(host: String?, rule: String?, node: String?): List<Step> {
            val steps = ArrayList<Step>()
            steps.add(Step("发起连接", host?.trim()?.ifEmpty { "未知地址" } ?: "未知地址"))
            steps.add(Step("命中规则", (rule?.trim()?.ifEmpty { "—" } ?: "—") + "（" + ruleMeaning(rule) + "）"))
            steps.add(Step("出口", nodeMeaning(node)))
            val result = when (node?.trim()?.uppercase()) {
                "DIRECT" -> "直连：不经过代理服务器"
                "REJECT" -> "已拦截：这条连接没发出去"
                else -> "走代理：目标网站看到的是节点出口 IP"
            }
            steps.add(Step("结果", result))
            return steps
        }

        /** 路径显示文本（步骤之间用 → 连起来）。 */
        @JvmStatic
        fun displayText(host: String?, rule: String?, node: String?): String {
            val steps = trace(host, rule, node)
            return steps.joinToString(" → ") { it.title + "：" + it.detail }
        }
    }
}
