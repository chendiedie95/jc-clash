package com.jcclash

/**
 * JVM 单测：通知栏快捷换节点。
 * 覆盖：列表行数上限、当前节点打 ✓、顺序与订阅一致、不足 6 行全列。
 */
object NodeSwitchTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val names = listOf(
            ConfigGen.AUTO_GROUP_NAME, "节点A", "节点B", "节点C",
            "节点D", "节点E", "节点F", "节点G"
        )
        val rows = NodeSwitchList.build(names, "节点B", NodeSwitchList.MAX_ROWS)
        check(rows.size == 6, "快捷换节点：最多 6 行")
        check(rows[0].name == ConfigGen.AUTO_GROUP_NAME, "快捷换节点：第一行是自动选择")
        check(!rows[0].isCurrent, "快捷换节点：自动选择不是当前节点时不打 ✓")
        check(rows[2].name == "节点B" && rows[2].isCurrent, "快捷换节点：当前节点打 ✓")
        check(rows[5].name == "节点E", "快捷换节点：超出 6 行的截掉")
        val few = NodeSwitchList.build(listOf("节点A", "节点B"), "节点A", NodeSwitchList.MAX_ROWS)
        check(few.size == 2 && few[0].isCurrent, "快捷换节点：不足 6 行全列")
        check(
            NodeSwitchList.build(emptyList(), null, NodeSwitchList.MAX_ROWS).isEmpty(),
            "快捷换节点：没有节点返回空"
        )
        println("TOTAL PASSED: $passed")
    }
}
