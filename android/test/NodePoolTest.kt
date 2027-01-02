package com.jcclash

/**
 * JVM 单测：v2.9.0 节点池 + 拼装配置（轻量版）。
 * 覆盖：指纹/ID 稳定性（改名不断链、同名换节点不串 ID）、
 * 池刷新（新增/保留/改名/消失）、改名修回（收藏/测速记录）、
 * 拼装分组解析（ID→名字、丢成员计数、转配置）、
 * 分组校验、池与分组 JSON 往返。
 */
object NodePoolTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun node(
        name: String, type: String = "vless", server: String = "1.2.3.4",
        port: Int = 443, uuid: String = "u-111"
    ): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["name"] = name
        m["type"] = type
        m["server"] = server
        m["port"] = port
        m["uuid"] = uuid
        return m
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testFingerprintStable()
        testRefreshRename()
        testRefreshSameNameNewNode()
        testComposedGroup()
        testConfigGenComposed()
        testValidateGroup()
        testJsonRoundTrip()
        println("TOTAL PASSED: $passed")
    }

    private fun testFingerprintStable() {
        val a = node("香港-01")
        val b = node("香港-01-改名")
        check(
            NodePool.fingerprint(a) == NodePool.fingerprint(b),
            "节点池：改名不改指纹"
        )
        check(
            NodePool.idFor(a) == NodePool.idFor(b),
            "节点池：改名不断链，ID 相同"
        )
        check(
            NodePool.idFor(a).startsWith("n-") && NodePool.idFor(a).length == 14,
            "节点池：ID 格式 n- + 12 位十六进制"
        )
        val c = node("香港-01", uuid = "u-222")
        check(
            NodePool.fingerprint(a) != NodePool.fingerprint(c),
            "节点池：uuid 不同就是不同节点"
        )
        check(
            NodePool.idFor(a) != NodePool.idFor(c),
            "节点池：uuid 不同 ID 不同"
        )
        val d = node("香港-01", server = "5.6.7.8")
        check(
            NodePool.idFor(a) != NodePool.idFor(d),
            "节点池：服务器不同 ID 不同"
        )
    }

    private fun testRefreshRename() {
        val pool = NodePool.Pool()
        val now = 10_000_000L
        // 注意：node() 默认 server/uuid 相同会算成同一节点，这里两个
        // 节点必须给不同的 server/uuid（名字不进指纹）。
        val r1 = pool.refresh("subA", listOf(node("香港-01"), node("日本-01", server = "2.3.4.5", uuid = "u-222")), now)
        check(r1.added == 2 && r1.kept == 0, "节点池：首次刷新 2 个新增")
        check(pool.size() == 2, "节点池：池里 2 条")
        // 改名：香港-01 改成 香港-01-新
        val r2 = pool.refresh(
            "subA",
            listOf(node("香港-01-新"), node("日本-01", server = "2.3.4.5", uuid = "u-222")),
            now + 1000
        )
        check(r2.added == 0 && r2.kept == 2, "节点池：改名后刷新 0 新增 2 保留")
        check(r2.renamed["香港-01"] == "香港-01-新", "节点池：刷新认出改名（旧名→新名）")
        check(r2.removed.isEmpty(), "节点池：改名不算消失")
        check(pool.size() == 2, "节点池：改名后池里还是 2 条")
        // 收藏修回：旧名收藏按 renameMap 修成新名
        val fixed = pool.renameMapFor(mapOf("香港-01" to NodePool.idFor(node("香港-01"))))
        check(fixed["香港-01"] == "香港-01-新", "节点池：收藏按改名修回新名")
        // 第二次同样刷新不再重复报改名（lock 已清掉旧名）
        val r3 = pool.refresh(
            "subA",
            listOf(node("香港-01-新"), node("日本-01", server = "2.3.4.5", uuid = "u-222")),
            now + 2000
        )
        check(r3.renamed.isEmpty(), "节点池：重复刷新不再报改名")
    }

    private fun testRefreshSameNameNewNode() {
        val pool = NodePool.Pool()
        val now = 20_000_000L
        pool.refresh("subA", listOf(node("香港-01", uuid = "u-111")), now)
        val oldId = NodePool.idFor(node("香港-01", uuid = "u-111"))
        // 同名换节点：订阅把“香港-01”给了另一个 uuid 的节点
        val r = pool.refresh("subA", listOf(node("香港-01", uuid = "u-999")), now + 1000)
        val newId = NodePool.idFor(node("香港-01", uuid = "u-999"))
        check(oldId != newId, "节点池：同名换节点 ID 不同")
        check(r.added == 1, "节点池：同名换节点算 1 个新增")
        check(r.renamed.isEmpty(), "节点池：同名换节点不算改名")
        check(pool.size() == 2, "节点池：旧节点记录保留，池里 2 条")
        // 收藏不串：旧 ID 仍指着旧记录，修名映射里没有它
        val fixed = pool.renameMapFor(mapOf("香港-01" to oldId))
        check(fixed.isEmpty(), "节点池：同名换节点时旧收藏不串到新节点")
        // 消失：订阅删掉节点
        val r2 = pool.refresh("subA", emptyList(), now + 2000)
        check(r2.removed.contains("香港-01"), "节点池：订阅删节点后报消失")
        check(pool.size() == 2, "节点池：消失的节点记录保留在池里")
    }

    private fun testComposedGroup() {
        val pool = NodePool.Pool()
        val now = 30_000_000L
        pool.refresh("subA", listOf(node("香港-01"), node("日本-01", server = "2.3.4.5", uuid = "u-222")), now)
        pool.refresh("subB", listOf(node("美国-01", server = "9.9.9.9", uuid = "u-333")), now)
        val idHk = NodePool.idFor(node("香港-01"))
        val idUs = NodePool.idFor(node("美国-01", server = "9.9.9.9", uuid = "u-333"))
        val g = NodePool.ComposedGroup("我的组合", "url-test", listOf(idHk, idUs, "n-deadbeef0000"))
        val allNames = listOf("香港-01", "日本-01", "美国-01")
        val (names, dropped) = g.resolveMembers(pool, allNames)
        check(names == listOf("香港-01", "美国-01"), "拼装分组：跨订阅按 ID 解析成名字")
        check(dropped == 1, "拼装分组：不在的成员丢掉并计数")
        val m = g.toGroupMap(names)
        check(m["name"] == "我的组合" && m["type"] == "url-test", "拼装分组：转配置名字类型对")
        check(m["url"] == ConfigGen.DELAY_TEST_URL, "拼装分组：url-test 带测速地址")
        @Suppress("UNCHECKED_CAST")
        check((m["proxies"] as List<String>).size == 2, "拼装分组：转配置成员 2 个")
        // select 类型不带 url
        val g2 = NodePool.ComposedGroup("手动组", "select", listOf(idHk))
        check(!g2.toGroupMap(listOf("香港-01")).containsKey("url"), "拼装分组：select 不带测速地址")
    }

    private fun testConfigGenComposed() {
        val pool = NodePool.Pool()
        val now = 35_000_000L
        val proxies = listOf(node("香港-01"), node("日本-01", server = "2.3.4.5", uuid = "u-222"))
        pool.refresh("subA", proxies, now)
        val idHk = NodePool.idFor(node("香港-01"))
        val g = NodePool.ComposedGroup("我的组合", "select", listOf(idHk))
        val (names, _) = g.resolveMembers(pool, listOf("香港-01", "日本-01"))
        val yaml = ConfigGen.buildConfigFull(
            proxies, ConfigGen.MODE_RULE, false, true, emptyList(),
            emptyList(), null, emptyList(), emptyList(), emptyMap(), null,
            emptyList(), emptyList(), 50, true, 0, listOf(g.toGroupMap(names))
        )
        check(yaml.contains("我的组合"), "配置生成：拼装分组进了 config.yaml")
        check(yaml.contains("香港-01"), "配置生成：拼装分组成员进了 config.yaml")
        // 成员全不在的组不进配置（ConfigGen 最后一道防线）
        val yaml2 = ConfigGen.buildConfigFull(
            proxies, ConfigGen.MODE_RULE, false, true, emptyList(),
            emptyList(), null, emptyList(), emptyList(), emptyMap(), null,
            emptyList(), emptyList(), 50, true, 0,
            listOf(mapOf("name" to "坏组", "type" to "select", "proxies" to listOf("不存在的节点")))
        )
        check(!yaml2.contains("坏组"), "配置生成：成员不在的拼装分组不进配置")
        // 名字撞内置组的不进配置
        val yaml3 = ConfigGen.buildConfigFull(
            proxies, ConfigGen.MODE_RULE, false, true, emptyList(),
            emptyList(), null, emptyList(), emptyList(), emptyMap(), null,
            emptyList(), emptyList(), 50, true, 0,
            listOf(mapOf("name" to "PROXY", "type" to "select", "proxies" to listOf("香港-01")))
        )
        check(
            yaml3.split("name: PROXY").size == 2,
            "配置生成：撞内置组名的拼装分组不重复进配置"
        )
        // DelayArchive 改名：旧名记录修成新名
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "nodepool-delay-test")
        dir.mkdirs()
        java.io.File(dir, DelayArchive.FILE).delete()
        DelayArchive.record(dir, "香港-01", 120, now)
        val changed = DelayArchive.rename(dir, mapOf("香港-01" to "香港-01-新"))
        check(changed == 1, "测速存档：改名修回 1 条记录")
        check(DelayArchive.history(dir, "香港-01-新", now + 1000).size == 1, "测速存档：新名下能查到旧记录")
        check(DelayArchive.history(dir, "香港-01", now + 1000).isEmpty(), "测速存档：旧名下不再有记录")
        java.io.File(dir, DelayArchive.FILE).delete()
        dir.delete()
    }

    private fun testValidateGroup() {
        val pool = NodePool.Pool()
        val now = 40_000_000L
        pool.refresh("subA", listOf(node("香港-01")), now)
        val idHk = NodePool.idFor(node("香港-01"))
        val ok = NodePool.ComposedGroup("我的组合", "select", listOf(idHk))
        check(
            NodePool.validateGroup(ok, pool, listOf("香港-01")).isEmpty(),
            "拼装分组：合法分组校验通过"
        )
        val badName = NodePool.ComposedGroup("PROXY", "select", listOf(idHk))
        check(
            NodePool.validateGroup(badName, pool, listOf("香港-01")).isNotEmpty(),
            "拼装分组：名字撞内置组不通过"
        )
        val badType = NodePool.ComposedGroup("x", "fallback", listOf(idHk))
        check(
            NodePool.validateGroup(badType, pool, listOf("香港-01")).isNotEmpty(),
            "拼装分组：拼装分组只支持 select/url-test"
        )
        val empty = NodePool.ComposedGroup("x", "select", emptyList())
        check(
            NodePool.validateGroup(empty, pool, listOf("香港-01")).isNotEmpty(),
            "拼装分组：空成员不通过"
        )
        val gone = NodePool.ComposedGroup("x", "select", listOf("n-deadbeef0000"))
        val errs = NodePool.validateGroup(gone, pool, listOf("香港-01"))
        check(errs.any { it.contains("不在当前订阅") }, "拼装分组：成员全不在时报错说明原因")
        check(
            NodePool.validateGroup(null, pool, listOf("香港-01")).isNotEmpty(),
            "拼装分组：空分组不通过"
        )
    }

    private fun testJsonRoundTrip() {
        val pool = NodePool.Pool()
        val now = 50_000_000L
        pool.refresh("subA", listOf(node("香港-01"), node("日本-01", server = "2.3.4.5", uuid = "u-222")), now)
        val json = pool.toJson()
        val pool2 = NodePool.Pool.fromJson(json)
        check(pool2.size() == 2, "节点池：JSON 往返 2 条")
        check(
            pool2.idForName("subA", "香港-01") == NodePool.idFor(node("香港-01")),
            "节点池：JSON 往返后 lock 还能按名字认节点"
        )
        check(
            NodePool.Pool.fromJson("不是 json").size() == 0,
            "节点池：坏 JSON 不崩，返回空池"
        )
        check(
            NodePool.Pool.fromJson(null).size() == 0,
            "节点池：空 JSON 返回空池"
        )
        val groups = listOf(
            NodePool.ComposedGroup("我的组合", "url-test", listOf(NodePool.idFor(node("香港-01")))),
            NodePool.ComposedGroup("手动组", "select", listOf(NodePool.idFor(node("日本-01", server = "2.3.4.5", uuid = "u-222"))))
        )
        val gj = NodePool.groupsToJson(groups)
        val back = NodePool.groupsFromJson(gj)
        check(back.size == 2, "拼装分组：JSON 往返 2 组")
        check(
            back[0].name == "我的组合" && back[0].type == "url-test" &&
                back[0].memberIds == groups[0].memberIds,
            "拼装分组：JSON 往返名字类型成员都对"
        )
        check(NodePool.groupsFromJson("xxx").isEmpty(), "拼装分组：坏 JSON 返回空列表")
    }
}
