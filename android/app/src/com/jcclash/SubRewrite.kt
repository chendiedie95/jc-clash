package com.jcclash

/**
 * 订阅合并 / 过滤 / 重写（v2.3.4 新加①，Sub-Store 思路）。
 *
 * 多条订阅合成一条干净的：
 * - 合并复用 SubMerge.merge（按名字去重，先出现的保留）；
 * - 过滤：按协议 / 地区 / 名字关键词筛掉不要的节点；
 * - 重写：给节点名批量加前缀 / 去重命名（重名自动加序号），
 *   保证合成后的订阅里没有重名、没有用户不要的节点。
 *
 * 合成结果是一份干净的节点列表，照常用 ConfigGen 生成配置；
 * 原订阅文件不动，过滤/重写只在合成这一步生效。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SubRewrite private constructor() {

    /** 过滤条件（都不填 = 不过滤）。 */
    class Filter(
        /** 只留这些协议（小写，如 vless/hysteria2；空 = 不限）。 */
        @JvmField val protocols: Set<String>,
        /** 只留这些地区码（US/JP…；空 = 不限）。 */
        @JvmField val regions: Set<String>,
        /** 名字必须包含的关键词（空 = 不限）。 */
        @JvmField val nameContains: String,
        /** 名字包含这些词的去掉（空 = 不筛）。 */
        @JvmField val nameExcludes: Set<String>
    )

    companion object {
        /** 从节点 map 里取协议（小写）。 */
        @JvmStatic
        fun protocolOf(proxy: Map<String, Any?>?): String {
            return proxy?.get("type")?.toString()?.trim()?.lowercase() ?: ""
        }

        /** 从节点名里猜地区码（复用 RegionUtil 的地区名匹配）。 */
        @JvmStatic
        fun regionOf(name: String?): String? {
            if (name.isNullOrBlank()) return null
            val code = RegionUtil.codeFor(name)
            return if (code.isEmpty()) null else code
        }

        /** 按过滤条件筛节点（纯函数，可单测）。 */
        @JvmStatic
        fun filter(proxies: List<Map<String, Any?>>, f: Filter?): List<Map<String, Any?>> {
            if (f == null) return proxies
            val out = ArrayList<Map<String, Any?>>()
            for (p in proxies) {
                val proto = protocolOf(p)
                if (f.protocols.isNotEmpty() && !f.protocols.contains(proto)) continue
                val name = SubParser.names(listOf(p)).firstOrNull() ?: ""
                if (f.regions.isNotEmpty()) {
                    val region = regionOf(name)
                    if (region == null || !f.regions.contains(region)) continue
                }
                if (f.nameContains.isNotEmpty() &&
                    !name.contains(f.nameContains, ignoreCase = true)
                ) continue
                var excluded = false
                for (ex in f.nameExcludes) {
                    if (ex.isNotEmpty() && name.contains(ex, ignoreCase = true)) {
                        excluded = true
                        break
                    }
                }
                if (excluded) continue
                out.add(p)
            }
            return out
        }

        /**
         * 重写节点名：加前缀 + 重名加序号。
         * prefix 为空就不加前缀；重名时第 2 个起加“ 2 / 3 …”。
         */
        @JvmStatic
        fun rewriteNames(
            proxies: List<Map<String, Any?>>, prefix: String?
        ): List<Map<String, Any?>> {
            val out = ArrayList<Map<String, Any?>>()
            val seen = HashMap<String, Int>()
            for (p in proxies) {
                val raw = SubParser.names(listOf(p)).firstOrNull() ?: "节点"
                val base = (prefix?.trim() ?: "") + raw
                val count = (seen[base] ?: 0) + 1
                seen[base] = count
                val name = if (count == 1) base else "$base $count"
                val copy = LinkedHashMap<String, Any?>(p)
                copy["name"] = name
                out.add(copy)
            }
            return out
        }

        /** 合成摘要（中文）：合了几条订阅、筛掉几个、还剩几个。 */
        @JvmStatic
        fun summaryText(before: Int, afterFilter: Int, afterRewrite: Int): String {
            return "合成前 $before 个节点，过滤后 $afterFilter 个，重写后 $afterRewrite 个"
        }
    }
}
