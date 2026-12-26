package com.jcclash

/**
 * JVM 单测：分应用走不同节点。
 * 覆盖：解析/序列化往返、没指定的走当前节点、规则生成（无效节点
 * 跳过、含逗号的节点名跳过、排前面按包名排序）。
 */
object PerAppNodesTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testParseSerialize()
        testNodeFor()
        testRulesFor()
        println("TOTAL PASSED: $passed")
    }

    private fun testParseSerialize() {
        val m = PerAppNodes.parse("com.example.x=云悠节点\ncom.example.y=圣何塞节点\n\n坏行\n=空包名\ncom.example.z=\n")
        check(m.size == 2, "分应用：只解析出两条有效映射")
        check(m["com.example.x"] == "云悠节点", "分应用：解析包名到节点")
        check(PerAppNodes.parse(null).isEmpty(), "分应用：空文本解析为空")
        check(PerAppNodes.parse("").isEmpty(), "分应用：空字符串解析为空")
        val s = PerAppNodes.serialize(mapOf("com.b" to "节点B", "com.a" to "节点A"))
        check(
            s == "com.a=节点A\ncom.b=节点B\n",
            "分应用：序列化按包名排序"
        )
        check(PerAppNodes.parse(s) == mapOf("com.a" to "节点A", "com.b" to "节点B"), "分应用：序列化后能解析回来")
    }

    private fun testNodeFor() {
        val m = mapOf("com.example.x" to "云悠节点")
        check(PerAppNodes.nodeFor("com.example.x", m) == "云悠节点", "分应用：指定过的返回指定节点")
        check(PerAppNodes.nodeFor("com.example.y", m) == null, "分应用：没指定的返回空（走当前节点）")
        check(PerAppNodes.nodeFor(null, m) == null, "分应用：包名为空返回空")
    }

    private fun testRulesFor() {
        val m = mapOf(
            "com.example.x" to "云悠节点",
            "com.example.y" to "不在订阅里的节点",
            "com.example.z" to "含,逗号的节点"
        )
        val rules = PerAppNodes.rulesFor(m, setOf("云悠节点", "含,逗号的节点"))
        check(rules.size == 1, "分应用：无效节点与含逗号的节点名跳过")
        check(
            rules[0] == "PROCESS-NAME,com.example.x,云悠节点",
            "分应用：规则格式 PROCESS-NAME,包名,节点名"
        )
        check(PerAppNodes.rulesFor(emptyMap(), setOf("云悠节点")).isEmpty(), "分应用：没有映射就没有规则")
    }
}
