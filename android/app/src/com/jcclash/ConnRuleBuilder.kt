package com.jcclash

/**
 * 从连接记录直接建规则（v2.3.4 追加④）。
 *
 * 点连接记录里的一条连接，按域名 / IP 生成规则，带主域名识别：
 * - 域名：提主域名（注册域名，如 sub.example.com → example.com），
 *   生成 DOMAIN-SUFFIX,example.com,节点名（整站都走这个节点）；
 *   也可只对完整域名生成 DOMAIN,sub.example.com,节点名；
 * - IP：生成 IP-CIDR,1.2.3.4/32,节点名；
 * - 进程：核心 /connections 不给进程名（只有域名与目标 IP），
 *   所以连接记录里建不了进程规则——进程规则走“分应用指定节点”
 *   （PerAppNodes，按包名生成 PROCESS-NAME 规则），这里不硬编。
 *
 * 生成的规则存在 prefs（custom_rules，一行一条），下次生成配置时
 * 拼到 rules 最前面（优先级最高），代理重启即生效。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class ConnRuleBuilder private constructor() {

    /** 一条待生成的规则建议（界面上让用户挑一条）。 */
    class Suggestion(val label: String, val rule: String)

    companion object {
        /** prefs 键：用户自建规则（一行一条 mihomo 规则）。 */
        const val PREF_CUSTOM_RULES = "custom_rules"

        /** 常见二级后缀：这些后面再取一段才是主域名。 */
        private val TWO_LEVEL_SUFFIXES = setOf(
            "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "ac.cn",
            "co.uk", "org.uk", "ac.uk", "gov.uk",
            "com.hk", "com.tw", "com.au", "com.sg", "com.br",
            "com.mx", "com.tr", "com.ar", "com.co", "co.jp",
            "ne.jp", "or.jp", "ac.jp", "co.kr", "or.kr",
            "com.in", "co.in", "com.my", "com.ph", "com.vn",
            "com.za", "co.za", "com.ng", "com.eg", "com.sa"
        )

        /** 判断是不是 IPv4/IPv6 地址。 */
        @JvmStatic
        fun isIp(host: String?): Boolean {
            if (host.isNullOrBlank()) return false
            val h = host.trim().substringBefore(":")
            if (h.matches(Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$"))) return true
            return h.contains(":") && h.matches(Regex("^[0-9a-fA-F:]+$"))
        }

        /**
         * 取主域名（注册域名）：sub.example.com → example.com；
         * sub.example.com.cn → example.com.cn；IP 直接原样返回；
         * 只有一段（如 localhost）返回本身；端口先去掉。
         */
        @JvmStatic
        fun mainDomain(host: String?): String? {
            if (host.isNullOrBlank()) return null
            val h = host.trim().substringBefore(":").lowercase()
            if (h.isEmpty()) return null
            if (isIp(h)) return h
            val parts = h.split(".").filter { it.isNotEmpty() }
            if (parts.size <= 1) return h
            if (parts.size == 2) return h
            val lastTwo = parts[parts.size - 2] + "." + parts[parts.size - 1]
            return if (TWO_LEVEL_SUFFIXES.contains(lastTwo) && parts.size >= 3) {
                parts[parts.size - 3] + "." + lastTwo
            } else {
                lastTwo
            }
        }

        /**
         * 给一条连接生成规则建议（界面上让用户挑）：
         * - 域名：主域名整站规则 + 完整域名单条规则；
         * - IP：/32 单 IP 规则。
         * node 是出口节点名（直连/拒绝时用 DIRECT / REJECT）。
         */
        @JvmStatic
        fun suggestions(host: String?, dest: String?, node: String?): List<Suggestion> {
            val out = ArrayList<Suggestion>()
            val n = if (node.isNullOrBlank()) "PROXY" else node.trim()
            val h = host?.trim()?.substringBefore(":")?.lowercase() ?: ""
            if (h.isNotEmpty() && !isIp(h)) {
                val main = mainDomain(h)
                if (!main.isNullOrBlank()) {
                    out.add(
                        Suggestion(
                            "整站走「$n」（$main 及其子域名）",
                            "DOMAIN-SUFFIX,$main,$n"
                        )
                    )
                }
                if (h != main) {
                    out.add(
                        Suggestion(
                            "只这一个域名走「$n」（$h）",
                            "DOMAIN,$h,$n"
                        )
                    )
                }
            }
            val ip = dest?.trim()?.substringBefore(":") ?: ""
            if (isIp(ip)) {
                out.add(
                    Suggestion(
                        "这个 IP 走「$n」（$ip）",
                        "IP-CIDR,$ip/32,$n"
                    )
                )
            } else if (isIp(h)) {
                out.add(
                    Suggestion(
                        "这个 IP 走「$n」（$h）",
                        "IP-CIDR,$h/32,$n"
                    )
                )
            }
            return out
        }

        /** 校验一条用户规则：必须是“类型,匹配,目标”三段。 */
        @JvmStatic
        fun validateRule(rule: String?): String? {
            if (rule.isNullOrBlank()) return "规则为空"
            val parts = rule.trim().split(",")
            if (parts.size != 3) return "规则格式不对，应为“类型,匹配,目标”，如 DOMAIN-SUFFIX,example.com,节点名"
            val type = parts[0].trim().uppercase()
            if (type != "DOMAIN-SUFFIX" && type != "DOMAIN" && type != "DOMAIN-KEYWORD" &&
                type != "IP-CIDR" && type != "IP-CIDR6" && type != "GEOSITE" &&
                type != "GEOIP" && type != "PROCESS-NAME" && type != "MATCH"
            ) {
                return "不支持的规则类型：" + parts[0].trim()
            }
            if (parts[1].trim().isEmpty()) return "规则的匹配内容不能为空"
            if (parts[2].trim().isEmpty()) return "规则的目标不能为空"
            return null
        }

        /** 解析存着的自建规则（坏行跳过）。 */
        @JvmStatic
        fun parseStored(text: String?): List<String> {
            val out = ArrayList<String>()
            if (text.isNullOrBlank()) return out
            for (line in text.split("\n")) {
                val t = line.trim()
                if (t.isEmpty()) continue
                if (validateRule(t) == null) out.add(t)
            }
            return out
        }

        /** 自建规则存回 prefs 的格式。 */
        @JvmStatic
        fun toStored(rules: List<String>): String {
            return rules.joinToString("\n")
        }

        /** 加一条规则（去重；已存在返回原列表）。 */
        @JvmStatic
        fun addRule(rules: List<String>, rule: String): List<String> {
            val r = rule.trim()
            if (validateRule(r) != null) return rules
            if (rules.contains(r)) return rules
            val out = ArrayList(rules)
            out.add(r)
            return out
        }
    }
}
