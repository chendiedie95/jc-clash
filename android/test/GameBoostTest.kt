package com.jcclash

/**
 * JVM 单测：游戏加速模式。
 * 覆盖：挑延迟最低的节点、不通/没测过的跳过、“自动选择”不参与、
 * 没有测通的返回空。
 */
object GameBoostTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val nodes = listOf(
            GameBoost.NodeDelay("云悠节点", 180),
            GameBoost.NodeDelay("新加坡节点", 78),
            GameBoost.NodeDelay("圣何塞节点", 150),
            GameBoost.NodeDelay("不通节点", -1),
            GameBoost.NodeDelay("没测过", null),
            GameBoost.NodeDelay(ConfigGen.AUTO_GROUP_NAME, 10)
        )
        check(
            GameBoost.pickFastest(nodes) == "新加坡节点",
            "游戏加速：挑延迟最低的节点"
        )
        check(
            GameBoost.pickFastest(
                listOf(
                    GameBoost.NodeDelay("不通节点", -1),
                    GameBoost.NodeDelay("没测过", null)
                )
            ) == null,
            "游戏加速：没有测通的返回空（先测速）"
        )
        check(
            GameBoost.pickFastest(
                listOf(GameBoost.NodeDelay(ConfigGen.AUTO_GROUP_NAME, 5))
            ) == null,
            "游戏加速：不挑“自动选择”"
        )
        check(
            GameBoost.pickFastest(emptyList()) == null,
            "游戏加速：没有节点返回空"
        )
        check(GameBoost.PREF_ACTIVE == "game_boost_active", "游戏加速：状态 prefs key")
        check(GameBoost.PREF_ORIG_NODE == "game_boost_orig_node", "游戏加速：原节点 prefs key")
        check(GameBoost.PREF_ORIG_MODE == "game_boost_orig_mode", "游戏加速：原模式 prefs key")
        println("TOTAL PASSED: $passed")
    }
}
