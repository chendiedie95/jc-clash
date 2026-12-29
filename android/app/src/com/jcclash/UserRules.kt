package com.jcclash

/**
 * 小火箭式自建规则：结构化条目（v2.5.0 测试版）。
 *
 * 一条规则 = 类型 + 匹配值 + 策略 + 单独开关 + 顺序（列表顺序即优先级）。
 * 策略：PROXY（走代理组）/ DIRECT（直连）/ REJECT（拒绝），也可以是
 * 具体节点名（沿用连接记录建规则的做法）。
 *
 * 存储：prefs 键 custom_rules_v2，JSON 数组；老格式 custom_rules
 * （一行一条 mihomo 规则文本）继续兼容——加载时把老格式里 v2 还没有
 * 的行按原顺序迁移成条目（启用状态），其它入口（连接记录、游戏直连、
 * 节点地图）往 custom_rules 里加规则时，下次加载也会自动合进来。
 * 界面保存时两边一起写回（v2 全量 + custom_rules 文本），删掉的规则
 * 不会从老格式里复活。
 *
 * 生成配置时：启用的有效条目按顺序转成 mihomo 规则行，拼到 rules 最
 * 前面（extraRules 的位置，优先级最高）；USER-AGENT / URL-REGEX 按
 * mihomo 原生写法生成；GEOIP / GEOSITE 引用随 APK 打包的 geo 数据库；
 * 校验不过的条目不进配置（加载/导入时就拦下，坏行只记数、不报错）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class UserRules private constructor() {

    /** 一条结构化规则。 */
    class Entry(
        /** 规则类型，如 DOMAIN-SUFFIX。 */
        @JvmField val type: String,
        /** 匹配值，如 example.com。MATCH 类型时为空。 */
        @JvmField val value: String,
        /** 策略：PROXY / DIRECT / REJECT，或具体节点名。 */
        @JvmField val target: String,
        /** 单独开关：关了就不进配置。 */
        @JvmField val enabled: Boolean,
        /** 稳定 id（界面排序/删除用；0 表示未分配）。 */
        @JvmField val id: Long
    ) {
        /** 转 mihomo 规则行，如 DOMAIN-SUFFIX,example.com,DIRECT。 */
        fun toConfigLine(): String {
            return if (type == "MATCH") "MATCH,$target" else "$type,$value,$target"
        }

        fun withEnabled(e: Boolean): Entry = Entry(type, value, target, e, id)
        fun withTarget(t: String): Entry = Entry(type, value, t, enabled, id)
    }

    /** 导入结果：合并后的列表 + 新加条数 + 跳过的坏行数。 */
    class ImportResult(
        @JvmField val entries: List<Entry>,
        @JvmField val added: Int,
        @JvmField val skipped: Int
    )

    companion object {
        /** prefs 键：结构化自建规则（JSON）。 */
        const val PREF_V2 = "custom_rules_v2"

        /** 添加表单里可选的类型（MATCH 是兜底、没有匹配值，不放表单里）。 */
        @JvmField
        val FORM_TYPES: List<String> = listOf(
            "DOMAIN", "DOMAIN-SUFFIX", "DOMAIN-KEYWORD",
            "IP-CIDR", "IP-CIDR6", "GEOIP", "GEOSITE",
            "USER-AGENT", "URL-REGEX", "PROCESS-NAME"
        )

        /** 校验/解析时认的类型（含老格式里的 MATCH）。 */
        private val KNOWN_TYPES = FORM_TYPES + "MATCH"

        /** 类型中文名（界面下拉与列表显示用）。 */
        @JvmStatic
        fun typeLabel(type: String): String {
            return when (type) {
                "DOMAIN" -> "域名精确"
                "DOMAIN-SUFFIX" -> "域名后缀"
                "DOMAIN-KEYWORD" -> "域名关键词"
                "IP-CIDR" -> "IP 段 v4"
                "IP-CIDR6" -> "IP 段 v6"
                "GEOIP" -> "IP 属地"
                "GEOSITE" -> "域名分类"
                "USER-AGENT" -> "UA 关键词"
                "URL-REGEX" -> "URL 正则"
                "PROCESS-NAME" -> "进程名"
                "MATCH" -> "兜底"
                else -> type
            }
        }

        /** 策略中文名（PROXY / DIRECT / REJECT 之外是具体节点名，原样显示）。 */
        @JvmStatic
        fun targetLabel(target: String): String {
            return when (target) {
                "PROXY" -> "走代理"
                "DIRECT" -> "直连"
                "REJECT" -> "拒绝"
                else -> "走「$target」"
            }
        }

        /** 匹配值的输入提示（按类型给例子）。 */
        @JvmStatic
        fun valueHint(type: String): String {
            return when (type) {
                "DOMAIN" -> "如 www.example.com"
                "DOMAIN-SUFFIX" -> "如 example.com（及其子域名）"
                "DOMAIN-KEYWORD" -> "如 example（域名里含它就命中）"
                "IP-CIDR" -> "如 1.2.3.0/24"
                "IP-CIDR6" -> "如 2001:db8::/32"
                "GEOIP" -> "如 CN（国家代码）"
                "GEOSITE" -> "如 CN / CATEGORY-ADS-ALL"
                "USER-AGENT" -> "如 MicroMessenger（UA 里含它就命中）"
                "URL-REGEX" -> "如 ^https?://.*\\.example\\.com/"
                "PROCESS-NAME" -> "如 com.example.app"
                else -> "匹配值"
            }
        }

        private val DOMAIN_LABEL = Regex("^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?$")

        /** 校验一条结构化规则，合法返回 null，否则返回中文原因。 */
        @JvmStatic
        fun validate(e: Entry?): String? {
            if (e == null) return "规则为空"
            val type = e.type.trim().uppercase()
            if (!KNOWN_TYPES.contains(type)) return "不支持的规则类型：${e.type}"
            val value = e.value.trim()
            val target = e.target.trim()
            if (target.isEmpty()) return "规则的目标不能为空"
            if (target.contains(",") || target.contains("\n")) return "规则的目标不能含逗号"
            if (type == "MATCH") {
                if (value.isNotEmpty()) return "兜底规则（MATCH）没有匹配值"
                return null
            }
            if (value.isEmpty()) return "规则的匹配内容不能为空"
            if (value.contains(",") || value.contains("\n")) return "规则的匹配内容不能含逗号"
            when (type) {
                "DOMAIN" -> {
                    if (!isDomain(value, allowSingleLabel = true)) return "域名格式不对，如 www.example.com"
                }
                "DOMAIN-SUFFIX" -> {
                    if (value.startsWith("*.") || value.startsWith(".")) return "域名后缀不用写 *.，直接写 example.com"
                    if (!isDomain(value, allowSingleLabel = false)) return "域名后缀格式不对，如 example.com"
                }
                "DOMAIN-KEYWORD" -> {
                    if (value.contains(" ")) return "域名关键词不能含空格"
                }
                "IP-CIDR" -> {
                    val err = checkCidr(value, v6 = false)
                    if (err != null) return err
                }
                "IP-CIDR6" -> {
                    val err = checkCidr(value, v6 = true)
                    if (err != null) return err
                }
                "GEOIP", "GEOSITE" -> {
                    if (!value.matches(Regex("^[A-Za-z0-9][A-Za-z0-9_-]*$"))) {
                        return "分类/国家代码只能是字母、数字、下划线与横线，如 CN"
                    }
                }
                "USER-AGENT" -> {
                    // UA 关键词本身不能含逗号（逗号是规则分隔符），其余照原样。
                    if (value.length > 200) return "UA 关键词太长了"
                }
                "URL-REGEX" -> {
                    try {
                        Regex(value)
                    } catch (ex: Exception) {
                        return "正则写错了：" + (ex.message ?: "无法解析")
                    }
                }
                "PROCESS-NAME" -> {
                    if (value.contains(" ")) return "进程名不能含空格"
                }
            }
            return null
        }

        /** 校验一行 mihomo 规则文本（“类型,匹配,目标”或 MATCH 的两段式）。 */
        @JvmStatic
        fun validateLine(line: String?): String? {
            if (line.isNullOrBlank()) return "规则为空"
            val e = parseLine(line)
            return if (e == null) "规则格式不对，应为“类型,匹配,目标”，如 DOMAIN-SUFFIX,example.com,DIRECT" else null
        }

        /** 解析一行规则文本，非法返回 null（MATCH 是两段式）。 */
        @JvmStatic
        fun parseLine(line: String?): Entry? {
            if (line.isNullOrBlank()) return null
            var t = line.trim()
            var enabled = true
            if (t.startsWith("#")) {
                // 导出文本里 "# …" 表示已停用的条目，导入时还原成关着的。
                t = t.substring(1).trim()
                enabled = false
                if (t.isEmpty()) return null
            }
            val parts = t.split(",")
            if (parts.size == 2 && parts[0].trim().uppercase() == "MATCH") {
                val e = Entry("MATCH", "", parts[1].trim(), enabled, 0L)
                return if (validate(e) == null) e else null
            }
            if (parts.size != 3) return null
            val e = Entry(
                parts[0].trim().uppercase(), parts[1].trim(), parts[2].trim(),
                enabled, 0L
            )
            return if (validate(e) == null) e else null
        }

        /** 解析老格式 custom_rules 文本（坏行跳过），保持原顺序。 */
        @JvmStatic
        fun parseLegacy(text: String?): List<Entry> {
            val out = ArrayList<Entry>()
            if (text.isNullOrBlank()) return out
            for (line in text.split("\n")) {
                val e = parseLine(line) ?: continue
                out.add(e)
            }
            return assignIds(out)
        }

        /**
         * 加载：v2 JSON 为主；老格式里 v2 还没有的行按原顺序追加进来
         * （其它入口新加的规则也这样合进来）。v2 为空时直接用老格式。
         */
        @JvmStatic
        fun load(v2Text: String?, legacyText: String?): List<Entry> {
            val base = if (v2Text.isNullOrBlank()) {
                parseLegacy(legacyText)
            } else {
                parseStored(v2Text)
            }
            return mergeLegacy(base, legacyText)
        }

        /** 把老格式里 base 还没有的行追加进来（按配置行去重）。 */
        @JvmStatic
        fun mergeLegacy(base: List<Entry>, legacyText: String?): List<Entry> {
            if (legacyText.isNullOrBlank()) return assignIds(base)
            val seen = HashSet<String>()
            for (e in base) seen.add(e.toConfigLine())
            val out = ArrayList(base)
            for (e in parseLegacy(legacyText)) {
                if (seen.add(e.toConfigLine())) out.add(e)
            }
            return assignIds(out)
        }

        /** 启用的有效条目按顺序转成配置行（坏的、关了的都不进配置）。 */
        @JvmStatic
        fun toConfigLines(entries: List<Entry>?): List<String> {
            val out = ArrayList<String>()
            if (entries == null) return out
            for (e in entries) {
                if (!e.enabled) continue
                if (validate(e) != null) continue
                out.add(e.toConfigLine())
            }
            return out
        }

        /** 存回 prefs 的 JSON。 */
        @JvmStatic
        fun toStored(entries: List<Entry>?): String {
            if (entries.isNullOrEmpty()) return "[]"
            val sb = StringBuilder("[")
            for ((i, e) in entries.withIndex()) {
                if (i > 0) sb.append(",")
                sb.append("{\"t\":").append(ConfigGen.jsonQuote(e.type))
                    .append(",\"v\":").append(ConfigGen.jsonQuote(e.value))
                    .append(",\"p\":").append(ConfigGen.jsonQuote(e.target))
                    .append(",\"e\":").append(if (e.enabled) "true" else "false")
                    .append(",\"id\":").append(e.id).append("}")
            }
            return sb.append("]").toString()
        }

        /** 解析存着的 JSON（坏了返回空列表，不抛异常）。 */
        @JvmStatic
        fun parseStored(json: String?): List<Entry> {
            if (json.isNullOrBlank()) return emptyList()
            try {
                val arr = Json.arr(Json.parse(json)) ?: return emptyList()
                val out = ArrayList<Entry>()
                for (item in arr) {
                    val m = Json.obj(item) ?: continue
                    val type = Json.str(m, "t", "").trim().uppercase()
                    val value = Json.str(m, "v", "")
                    val target = Json.str(m, "p", "")
                    val enabled = (m["e"] as? Boolean) ?: true
                    val id = Json.num(m, "id", 0L)
                    val e = Entry(type, value, target, enabled, id)
                    if (validate(e) == null) out.add(e)
                }
                return assignIds(out)
            } catch (ignored: Exception) {
                return emptyList()
            }
        }

        /** 写回老格式 custom_rules 的文本（供其它入口读；停用的写成注释行）。 */
        @JvmStatic
        fun toLegacyText(entries: List<Entry>?): String {
            if (entries.isNullOrEmpty()) return ""
            val sb = StringBuilder()
            for (e in entries) {
                if (sb.isNotEmpty()) sb.append("\n")
                if (!e.enabled) sb.append("# ")
                sb.append(e.toConfigLine())
            }
            return sb.toString()
        }

        /**
         * 导出成文本：启用的写成规则行，停用的写成 "# 规则行"（导入时
         * 还原成关着的条目）。空列表返回空字符串。
         */
        @JvmStatic
        fun exportText(entries: List<Entry>?): String = toLegacyText(entries)

        /**
         * 导入文本：逐行解析，合法且没重复的追加，坏行跳过并计数。
         * 返回合并后的列表 + 新加条数 + 跳过的坏行数。
         */
        @JvmStatic
        fun importText(text: String?, existing: List<Entry>?): ImportResult {
            val base = ArrayList<Entry>(existing ?: emptyList())
            val seen = HashSet<String>()
            for (e in base) seen.add(e.toConfigLine())
            var added = 0
            var skipped = 0
            if (!text.isNullOrBlank()) {
                for (line in text.split("\n")) {
                    val t = line.trim()
                    if (t.isEmpty()) continue
                    val e = parseLine(t)
                    if (e == null) {
                        skipped++
                        continue
                    }
                    if (!seen.add(e.toConfigLine())) continue
                    base.add(e)
                    added++
                }
            }
            return ImportResult(assignIds(base), added, skipped)
        }

        /** 给没有 id 的条目补 id（已有 id 的不动；id 按列表顺序递增）。 */
        @JvmStatic
        fun assignIds(entries: List<Entry>): List<Entry> {
            var next = 1L
            for (e in entries) if (e.id >= next) next = e.id + 1
            val out = ArrayList<Entry>(entries.size)
            for (e in entries) {
                if (e.id != 0L) out.add(e)
                else {
                    out.add(Entry(e.type, e.value, e.target, e.enabled, next))
                    next++
                }
            }
            return out
        }

        private fun isDomain(v: String, allowSingleLabel: Boolean): Boolean {
            if (v.length > 253 || v.startsWith(".") || v.endsWith(".")) return false
            val parts = v.split(".")
            if (parts.size < 1) return false
            if (!allowSingleLabel && parts.size < 2) return false
            for (p in parts) if (!DOMAIN_LABEL.matches(p)) return false
            return true
        }

        /** 校验 CIDR：v4 要求 a.b.c.d/n（n 0–32），v6 要求含冒号、n 0–128。 */
        private fun checkCidr(v: String, v6: Boolean): String? {
            val slash = v.indexOf('/')
            if (slash < 0) return "IP 段要写成 地址/前缀长度，如 " + if (v6) "2001:db8::/32" else "1.2.3.0/24"
            val ip = v.substring(0, slash)
            val prefix = v.substring(slash + 1).toIntOrNull()
                ?: return "前缀长度不是数字"
            if (v6) {
                if (prefix < 0 || prefix > 128) return "IPv6 前缀长度应在 0–128"
                if (!ip.contains(":")) return "IPv6 地址里要有冒号"
                if (!ip.matches(Regex("^[0-9a-fA-F:]+$"))) return "IPv6 地址格式不对"
                if (ip.split("::").size > 2) return "IPv6 地址里 :: 最多出现一次"
                val groups = ip.replace("::", ":").split(":").filter { it.isNotEmpty() }
                if (groups.size > 8) return "IPv6 地址最多 8 组"
                for (g in groups) if (g.length > 4) return "IPv6 每组最多 4 位十六进制"
            } else {
                if (prefix < 0 || prefix > 32) return "IPv4 前缀长度应在 0–32"
                val octets = ip.split(".")
                if (octets.size != 4) return "IPv4 地址应为 a.b.c.d 的形式"
                for (o in octets) {
                    val n = o.toIntOrNull() ?: return "IPv4 地址里有非数字"
                    if (n < 0 || n > 255) return "IPv4 每段应在 0–255"
                }
            }
            return null
        }
    }
}
