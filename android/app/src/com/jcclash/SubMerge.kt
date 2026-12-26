package com.jcclash

/**
 * 多订阅合并：把多条订阅的节点拼成一份，按名字去重（先出现的保留）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 由 SubMerge.java 迁移而来：类名、包名、公开接口不变。
 * Merged 的字段加了 @JvmField：Java 调用方直接读 m.proxies / m.dupCount。
 */
class SubMerge private constructor() {

    class Merged(
        /** 合并去重后的节点列表。 */
        @JvmField val proxies: List<Map<String, Any?>>,
        /** 去掉的重名节点数。 */
        @JvmField val dupCount: Int
    )

    companion object {
        /** 合并多份节点列表，按 name 去重（重名的只留第一次出现的）。 */
        @JvmStatic
        fun merge(subs: List<List<Map<String, Any?>>>?): Merged {
            val out = ArrayList<Map<String, Any?>>()
            val seen = LinkedHashMap<String, Boolean>()
            var dup = 0
            if (subs == null) return Merged(out, 0)
            for (sub in subs) {
                if (sub == null) continue
                for (p in sub) {
                    if (p == null) continue
                    val name = p["name"] ?: continue
                    val n = name.toString()
                    if (seen.containsKey(n)) {
                        dup++
                        continue
                    }
                    seen[n] = true
                    out.add(p)
                }
            }
            return Merged(out, dup)
        }
    }
}
