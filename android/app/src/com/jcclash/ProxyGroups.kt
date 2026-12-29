package com.jcclash

/**
 * 策略组（v2.3.4）：mihomo 核心原生 proxy groups。
 * url-test 自动选最快、fallback 故障切换、load-balance 负载均衡、
 * select 手动选。UI 里建/选策略组时用这里的定义生成配置，
 * 再由 ConfigGen.buildConfigWithGroups 拼进 config.yaml。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class ProxyGroups private constructor() {

    enum class Type(val yaml: String, val label: String) {
        URL_TEST("url-test", "自动选最快"),
        FALLBACK("fallback", "故障切换"),
        LOAD_BALANCE("load-balance", "负载均衡"),
        SELECT("select", "手动选")
    }

    class GroupDef(
        val name: String,
        val type: Type,
        val members: List<String>,
        /** url-test / fallback 的测速地址。 */
        val url: String = ConfigGen.DELAY_TEST_URL,
        /** url-test 测速间隔（秒），默认 300。 */
        val interval: Int = 300,
        /** url-test 容差（毫秒），默认 50。 */
        val tolerance: Int = 50,
        /** url-test lazy（默认 true）：组里没活跃流量时不测速，省电。 */
        val lazy: Boolean = true,
        /** load-balance 策略：consistent-hashing / round-robin，默认 consistent-hashing。 */
        val strategy: String = "consistent-hashing"
    )

    companion object {
        const val MAX_GROUPS = 8

        @JvmStatic
        fun typeFrom(raw: String?): Type? = when (raw?.trim()?.lowercase()) {
            "url-test", "urltest", "自动选最快" -> Type.URL_TEST
            "fallback", "故障切换" -> Type.FALLBACK
            "load-balance", "loadbalance", "负载均衡" -> Type.LOAD_BALANCE
            "select", "手动选" -> Type.SELECT
            else -> null
        }

        /** 校验一组定义：返回中文错误列表，空表示可用。 */
        @JvmStatic
        fun validate(def: GroupDef?, allNodes: List<String>): List<String> {
            val errs = ArrayList<String>()
            if (def == null) { errs.add("策略组为空"); return errs }
            if (def.name.isBlank()) errs.add("策略组名字不能为空")
            if (def.name == ConfigGen.AUTO_GROUP_NAME || def.name == ConfigGen.GROUP_NAME ||
                def.name == ConfigGen.GLOBAL_GROUP_NAME
            ) errs.add("名字与内置组冲突，请换个名字")
            if (def.members.isEmpty()) errs.add("策略组至少要选一个节点")
            if (def.members.size > 64) errs.add("策略组最多 64 个节点")
            for (m in def.members) if (!allNodes.contains(m)) errs.add("节点不存在：" + m)
            if (def.type == Type.URL_TEST || def.type == Type.FALLBACK) {
                if (!def.url.startsWith("http://") && !def.url.startsWith("https://")) {
                    errs.add("测速地址必须是 http(s) 链接")
                }
                if (def.interval < 60) errs.add("测速间隔至少 60 秒")
            }
            if (def.type == Type.LOAD_BALANCE &&
                def.strategy != "consistent-hashing" && def.strategy != "round-robin"
            ) errs.add("负载均衡策略只能是 consistent-hashing 或 round-robin")
            return errs
        }

        /** 一个策略组转 mihomo proxy-groups 里的 map。 */
        @JvmStatic
        fun toYamlMap(def: GroupDef): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            m["name"] = def.name
            m["type"] = def.type.yaml
            when (def.type) {
                Type.URL_TEST -> {
                    m["url"] = def.url
                    m["interval"] = def.interval
                    m["tolerance"] = def.tolerance
                    m["lazy"] = def.lazy
                }
                Type.FALLBACK -> {
                    m["url"] = def.url
                    m["interval"] = def.interval
                }
                Type.LOAD_BALANCE -> m["strategy"] = def.strategy
                Type.SELECT -> { /* 手动选不需要额外字段 */ }
            }
            m["proxies"] = ArrayList(def.members)
            return m
        }

        /** 默认三组（与 ConfigGen 现有行为一致）：自动选择 + PROXY + GLOBAL。 */
        @JvmStatic
        fun defaultGroupMaps(names: List<String>): List<Map<String, Any?>> {
            val auto = LinkedHashMap<String, Any?>()
            auto["name"] = ConfigGen.AUTO_GROUP_NAME
            auto["type"] = "url-test"
            auto["url"] = ConfigGen.DELAY_TEST_URL
            auto["interval"] = 300
            auto["tolerance"] = 50
            auto["lazy"] = true
            auto["proxies"] = ArrayList(names)
            val selectable = ArrayList<Any?>()
            selectable.add(ConfigGen.AUTO_GROUP_NAME)
            selectable.addAll(names)
            val group = LinkedHashMap<String, Any?>()
            group["name"] = ConfigGen.GROUP_NAME
            group["type"] = "select"
            group["proxies"] = selectable
            val global = LinkedHashMap<String, Any?>()
            global["name"] = ConfigGen.GLOBAL_GROUP_NAME
            global["type"] = "select"
            global["proxies"] = ArrayList(selectable)
            return listOf(auto, group, global)
        }

        /** 用户自建组 + 默认三组，拼成完整的 proxy-groups 列表。 */
        @JvmStatic
        fun allGroupMaps(names: List<String>, custom: List<GroupDef>): List<Map<String, Any?>> {
            val out = ArrayList<Map<String, Any?>>()
            out.addAll(defaultGroupMaps(names))
            for (d in custom) out.add(toYamlMap(d))
            return out
        }

        /**
         * 从 prefs 文本解析自建组：一行一个“名字|类型|节点1,节点2”，
         * 类型是 url-test / fallback / load-balance / select；
         * 校验不过的行直接跳过（不让一行坏数据拖垮整个配置）。
         */
        @JvmStatic
        fun parseStored(text: String?, allNodes: List<String>): List<GroupDef> {
            val out = ArrayList<GroupDef>()
            if (text.isNullOrBlank()) return out
            for (line in text.split("\n")) {
                val parts = line.split("|")
                if (parts.size != 3) continue
                val name = parts[0].trim()
                val type = typeFrom(parts[1]) ?: continue
                val members = parts[2].split(",")
                    .map { it.trim() }.filter { it.isNotEmpty() }
                val def = GroupDef(name, type, members)
                if (validate(def, allNodes).isEmpty()) out.add(def)
            }
            return out
        }

        /** 自建组存回 prefs 的格式（与 parseStored 对应）。 */
        @JvmStatic
        fun toStored(defs: List<GroupDef>): String {
            return defs.joinToString("\n") { d ->
                d.name + "|" + d.type.yaml + "|" + d.members.joinToString(",")
            }
        }
    }
}
