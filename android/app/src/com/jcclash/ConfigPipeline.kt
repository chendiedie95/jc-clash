package com.jcclash

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/**
 * v2.8.0 轻量配置管道（对标 Verge 的两级 Pipeline，轻量版）。
 *
 * 把原来的“一整块订阅重写 + 自定义规则”改成有序步骤：
 * - 全局覆写与单订阅覆写各一套（level = global / sub:<订阅名>），
 *   各带独立开关；订阅刷新后保留（步骤存在 prefs 里，不跟订阅文件走）；
 * - 三种操作：prepend-rules（规则插到最前）、append-rules（规则追加
 *   到最后）、raw-yaml（顶层键合并进配置；里面的 rules 追加）；
 * - 应用顺序：全局步骤（按列表顺序）→ 单订阅步骤（按列表顺序）；
 *   关掉的步骤直接跳过，不影响其他步骤。
 *
 * JS 步骤暂缓（不做，见 Verge 研究报告第五节）。
 *
 * 与 v2.7.5 的配置守卫配合：管道在生成候选配置后、校验前应用
 * （MainActivity.buildValidatedConfig），校验不过就整份不应用、
 * 走守卫的回滚路径；管道本身不绕过任何校验。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class ConfigPipeline private constructor() {

    /** 一个管道步骤。 */
    class Step(
        /** prepend-rules / append-rules / raw-yaml。 */
        @JvmField val kind: String,
        /** 规则行（prepend/append 时用，多行用 \n 分隔）或 YAML 文本（raw-yaml）。 */
        @JvmField val content: String,
        /** 独立开关：关了就不执行这一步。 */
        @JvmField var enabled: Boolean,
        /** global，或 sub:<订阅名>。 */
        @JvmField val level: String
    ) {
        fun isGlobal(): Boolean = level == LEVEL_GLOBAL

        fun subName(): String? =
            if (level.startsWith("sub:")) level.substring(4).ifEmpty { null } else null
    }

    companion object {
        const val KIND_PREPEND = "prepend-rules"
        const val KIND_APPEND = "append-rules"
        const val KIND_RAW = "raw-yaml"
        const val LEVEL_GLOBAL = "global"

        /** 单订阅级别：sub:<订阅名>。 */
        @JvmStatic
        fun subLevel(name: String): String = "sub:" + name.trim()

        /** 步骤合法性检查：返回 null 表示通过，否则是中文错误说明。 */
        @JvmStatic
        fun validateStep(step: Step?): String? {
            if (step == null) return "步骤为空"
            if (step.kind != KIND_PREPEND && step.kind != KIND_APPEND && step.kind != KIND_RAW) {
                return "未知步骤类型：" + step.kind
            }
            if (step.content.isBlank()) return "步骤内容为空"
            if (step.kind == KIND_RAW) {
                try {
                    val loaded = Yaml().load<Any>(step.content)
                    if (loaded !is Map<*, *>) return "raw-yaml 必须是顶层映射（key: value 形式）"
                } catch (e: Exception) {
                    return "raw-yaml 解析失败：" + (e.message ?: "")
                }
                return null
            }
            // 规则行：一行一条，不许空行夹带、不许带换行符以外的控制字符。
            // 有效规则是“类型,匹配值,策略”三段（MATCH/FINAL 只有“类型,策略”两段）；
            // 两段的 DOMAIN-SUFFIX 这类缺了策略、mihomo 校验不过，这里直接拒掉。
            val lines = splitRuleLines(step.content)
            if (lines.isEmpty()) return "规则行为空"
            for (line in lines) {
                if (line.contains(",,")) return "规则行格式不对（含 ,,）：" + line
                val parts = line.split(",")
                val type = parts[0].trim().uppercase()
                if (type == "MATCH" || type == "FINAL") {
                    if (parts.size != 2) return "MATCH/FINAL 规则行应为“类型,策略”两段：" + line
                } else if (parts.size < 3) {
                    return "规则行至少要“类型,匹配值,策略”三段：" + line
                }
            }
            return null
        }

        /** 规则文本按行切（去空行、去首尾空格）。 */
        @JvmStatic
        fun splitRuleLines(text: String): List<String> {
            return text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        }

        /**
         * 对 rules 列表应用 prepend/append 步骤（按顺序；关掉的跳过）。
         * raw-yaml 步骤在这里不处理（它动的是整份配置，见 applyToYaml）。
         */
        @JvmStatic
        fun applyRuleSteps(rules: List<String>, steps: List<Step>?): List<String> {
            if (steps.isNullOrEmpty()) return rules
            val out = ArrayList(rules)
            // prepend 要按步骤顺序插到最前：先收集全部 prepend 行，
            // 再一次性插到头部（步骤 1 的行在步骤 2 的行前面）。
            val prepends = ArrayList<String>()
            val appends = ArrayList<String>()
            for (s in steps) {
                if (!s.enabled) continue
                when (s.kind) {
                    KIND_PREPEND -> prepends.addAll(splitRuleLines(s.content))
                    KIND_APPEND -> appends.addAll(splitRuleLines(s.content))
                }
            }
            out.addAll(0, prepends)
            out.addAll(appends)
            return out
        }

        /**
         * 把 raw-yaml 的顶层键合并进配置 map：
         * - rules 键：里面的规则行追加到现有 rules 末尾；
         * - 双方都是映射：一层深合并（子键覆盖）；
         * - 其他：一律覆盖。
         * 敏感顶层键（proxies / proxy-groups / secret / external-controller）
         * 不许 raw-yaml 动，动了直接忽略（防一步写坏整份配置）。
         */
        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun mergeRawYaml(cfg: MutableMap<String, Any?>, rawYaml: String): Boolean {
            val loaded = try {
                Yaml().load<Any>(rawYaml) as? Map<String, Any?> ?: return false
            } catch (e: Exception) {
                return false
            }
            for ((k, v) in loaded) {
                if (k in PROTECTED_TOP_KEYS) continue
                if (k == "rules" && v is List<*>) {
                    val cur = (cfg["rules"] as? List<*>)?.mapNotNull { it?.toString() }
                        ?: emptyList()
                    val add = v.mapNotNull { it?.toString() }.filter { it.isNotBlank() }
                    cfg["rules"] = ArrayList(cur + add)
                    continue
                }
                val old = cfg[k]
                if (old is Map<*, *> && v is Map<*, *>) {
                    val merged = LinkedHashMap<String, Any?>()
                    for ((ok, ov) in old) merged[ok.toString()] = ov
                    for ((nk, nv) in v) merged[nk.toString()] = nv
                    cfg[k] = merged
                    continue
                }
                cfg[k] = v
            }
            return true
        }

        /** raw-yaml 不许碰的顶层键。 */
        @JvmField
        val PROTECTED_TOP_KEYS: Set<String> = setOf(
            "proxies", "proxy-groups", "secret", "external-controller",
            "mixed-port", "socks-port", "port", "tun"
        )

        /**
         * 对整份配置 YAML 应用管道：先全局步骤、再单订阅步骤。
         * 返回应用后的 YAML；解析失败抛异常（调用方走守卫回滚）。
         */
        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun applyToYaml(
            yamlText: String,
            globalSteps: List<Step>?,
            subSteps: List<Step>?
        ): String {
            val loaded = Yaml().load<Any>(yamlText) as? LinkedHashMap<String, Any?>
                ?: throw Exception("配置解析失败")
            val cfg: MutableMap<String, Any?> = loaded
            // 规则步骤：全局先、单订阅后（顺序即优先级：全局 prepend
            // 在单订阅 prepend 前面，追加时反过来——单订阅的追加在最后）。
            val curRules = (cfg["rules"] as? List<*>)
                ?.mapNotNull { it?.toString() } ?: emptyList()
            var rules = applyRuleSteps(curRules, globalSteps)
            rules = applyRuleSteps(rules, subSteps)
            cfg["rules"] = ArrayList(rules)
            // raw-yaml 步骤：同样全局先、单订阅后。
            for (s in (globalSteps ?: emptyList()) + (subSteps ?: emptyList())) {
                if (!s.enabled || s.kind != KIND_RAW) continue
                if (!mergeRawYaml(cfg, s.content)) {
                    throw Exception("raw-yaml 步骤解析失败")
                }
            }
            val opts = DumperOptions()
            opts.defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            opts.setAllowUnicode(true)
            return Yaml(opts).dump(cfg)
        }

        /**
         * 把管道应用到候选配置 YAML（全局步骤 → 当前订阅步骤）。
         * 供 MainActivity.buildValidatedConfig 之外的配置生成点共用
         * （MoreActivity、SubUpdateService），保证订阅刷新、规则改动
         * 后管道步骤同样生效；subName 为空就不加单订阅步骤。
         */
        @JvmStatic
        fun applyForCurrentSub(
            yamlText: String,
            steps: List<Step>?,
            subName: String?
        ): String {
            return applyToYaml(
                yamlText,
                stepsFor(steps, LEVEL_GLOBAL),
                if (subName.isNullOrEmpty()) emptyList()
                else stepsFor(steps, subLevel(subName))
            )
        }

        /** 步骤列表序列化（prefs 存一份）。 */
        @JvmStatic
        fun toJson(steps: List<Step>?): String {
            if (steps.isNullOrEmpty()) return "[]"
            val sb = StringBuilder("[")
            for ((i, s) in steps.withIndex()) {
                if (i > 0) sb.append(",")
                sb.append("{\"kind\":").append(ConfigGen.jsonQuote(s.kind))
                    .append(",\"content\":").append(ConfigGen.jsonQuote(s.content))
                    .append(",\"enabled\":").append(s.enabled)
                    .append(",\"level\":").append(ConfigGen.jsonQuote(s.level))
                    .append("}")
            }
            return sb.append("]").toString()
        }

        /** 从 JSON 恢复步骤列表；解析失败返回空列表（不崩）。 */
        @JvmStatic
        fun fromJson(json: String?): ArrayList<Step> {
            val out = ArrayList<Step>()
            if (json.isNullOrBlank()) return out
            try {
                val root = MiniJson.asList(MiniJson.parse(json)) ?: return out
                for (item in root) {
                    val m = MiniJson.asMap(item) ?: continue
                    val kind = MiniJson.str(m, "kind") ?: continue
                    val content = MiniJson.str(m, "content") ?: continue
                    val enabled = MiniJson.boolVal(m, "enabled") ?: true
                    val level = MiniJson.str(m, "level") ?: LEVEL_GLOBAL
                    out.add(Step(kind, content, enabled, level))
                }
            } catch (ignored: Exception) {
            }
            return out
        }

        /** 按级别取步骤（全局 / 某个订阅）。 */
        @JvmStatic
        fun stepsFor(steps: List<Step>?, level: String): List<Step> {
            if (steps.isNullOrEmpty()) return emptyList()
            return steps.filter { it.level == level }
        }
    }
}
