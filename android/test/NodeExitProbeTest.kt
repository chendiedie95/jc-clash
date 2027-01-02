package com.jcclash

/**
 * JVM 单测：v2.8.0 逐节点出口探针（节流与缓存）。
 * 覆盖：探不探的判断（收藏/当前分组/手动/缓存期）、批量挑选
 * （手动优先、收藏其次、上限 10 个）、当前节点实测封装、缓存 JSON 往返。
 */
object NodeExitProbeTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testShouldProbe()
        testPickBatch()
        testProbeCurrent()
        testCacheJson()
        println("TOTAL PASSED: $passed")
    }

    private fun testShouldProbe() {
        val now = 10_000_000L
        val ttl = NodeExitProbe.CACHE_TTL_MS
        check(
            NodeExitProbe.shouldProbe(false, false, true, now, 0L),
            "探针：手动触发（没探过）要探"
        )
        check(
            !NodeExitProbe.shouldProbe(false, false, true, now, now - 1000),
            "探针：手动触发但 1 小时内探过不重复探"
        )
        check(
            NodeExitProbe.shouldProbe(true, false, false, now, 0L),
            "探针：收藏节点自动探"
        )
        check(
            NodeExitProbe.shouldProbe(false, true, false, now, 0L),
            "探针：当前订阅里的节点自动探"
        )
        check(
            !NodeExitProbe.shouldProbe(false, false, false, now, 0L),
            "探针：既不收藏也不在当前订阅，不自动探"
        )
        check(
            !NodeExitProbe.shouldProbe(true, true, false, now, now - ttl + 1000),
            "探针：缓存期内不重复探"
        )
        check(
            NodeExitProbe.shouldProbe(true, true, false, now, now - ttl - 1000),
            "探针：缓存过期了再探"
        )
    }

    private fun testPickBatch() {
        val now = 20_000_000L
        val cache = NodeExitProbe.Cache()
        cache.put(NodeExitProbe.ProbeResult("n-old00000001", "旧节点", "1.2.3.*", "美国", "AS1", true, now - 1000))
        val cands = (1..15).map { "节点$it" } + listOf("旧节点")
        val favs = setOf("节点1", "节点2")
        val group = (3..15).map { "节点$it" }.toSet() + "旧节点"
        val manual = setOf("节点9")
        val batch = NodeExitProbe.pickBatch(cands, favs, group, manual, cache, now)
        check(batch.size == NodeExitProbe.MAX_BATCH, "批量：上限 10 个")
        check(batch[0] == "节点9", "批量：手动触发的排最前")
        check(batch.contains("节点1") && batch.contains("节点2"), "批量：收藏的在批里")
        check(!batch.contains("旧节点"), "批量：缓存期内不重复探")
        // 全是手动触发也只取 10 个。
        val manyManual = (1..15).map { "节点$it" }.toSet()
        val batch2 = NodeExitProbe.pickBatch(cands, emptySet(), emptySet(), manyManual, null, now)
        check(batch2.size == 10, "批量：手动触发多了也只取 10 个")
        // 既不收藏也不在分组里的不进批。
        val batch3 = NodeExitProbe.pickBatch(
            listOf("路人节点"), emptySet(), emptySet(), emptySet(), null, now
        )
        check(batch3.isEmpty(), "批量：路人节点不自动探")
    }

    private fun testProbeCurrent() {
        val now = 30_000_000L
        val ok = NodeExitProbe.probeCurrent("n-aaa00000001", "节点A", now) {
            ExitInfo.Result("1.2.3.*", "美国", "AS55990 Hostinger", true)
        }
        check(ok.ok && ok.country == "美国", "实测：当前节点探到国家")
        check(ok.org == "AS55990 Hostinger", "实测：当前节点探到运营商")
        check(ok.maskedIp == "1.2.3.*", "实测：只存掩码 IP")
        check(ok.id == "n-aaa00000001", "实测：结果带节点 ID（v2.9.0 缓存的键）")
        check(ok.displayText() == "美国 · AS55990 Hostinger", "实测：显示文案是国家 · 运营商")
        val fail = NodeExitProbe.probeCurrent("n-bbb00000002", "节点B", now) {
            ExitInfo.Result("", "", "", false)
        }
        check(!fail.ok && fail.displayText() == "未测", "实测：探不到显示未测")
        val throws = NodeExitProbe.probeCurrent("n-ccc00000003", "节点C", now) {
            throw RuntimeException("网络炸了")
        }
        check(!throws.ok, "实测：查询抛异常也不崩，返回不通")
    }

    private fun testCacheJson() {
        val c = NodeExitProbe.Cache()
        c.put(NodeExitProbe.ProbeResult("n-aaa00000001", "节点A", "1.2.3.*", "美国", "AS1", true, 1000L))
        c.put(NodeExitProbe.ProbeResult("n-bbb00000002", "节点B", "", "", "", false, 2000L))
        val json = c.toJson()
        val back = NodeExitProbe.Cache.fromJson(json)
        check(back.size() == 2, "缓存：JSON 往返条数对得上")
        check(back.get("n-aaa00000001")?.country == "美国", "缓存：JSON 往返按 ID 取字段对得上")
        check(back.get("n-bbb00000002")?.ok == false, "缓存：JSON 往返不通标记对得上")
        check(back.getByName("节点A")?.country == "美国", "缓存：按显示名也能找到")
        // 旧缓存（键是名字）改键成 ID
        val old = NodeExitProbe.Cache.fromJson(
            "[{\"node\":\"节点A\",\"ip\":\"1.2.3.*\",\"country\":\"美国\",\"org\":\"AS1\",\"ok\":true,\"at\":1000}]"
        )
        old.rekey(mapOf("节点A" to "n-aaa00000001"))
        check(old.get("n-aaa00000001")?.country == "美国", "缓存：旧缓存按名字改键成 ID")
        check(old.get("节点A") == null, "缓存：改键后旧名字键没了")
        check(NodeExitProbe.Cache.fromJson("坏 json").size() == 0, "缓存：坏 JSON 返回空缓存不崩")
        check(NodeExitProbe.Cache.fromJson(null).size() == 0, "缓存：空 JSON 返回空缓存")
    }
}
