package com.jcclash

/**
 * 游戏加速模式（纯逻辑；开关在“更多”→分流规则里，状态存 prefs）。
 *
 * 一点就切到当前延迟最低的节点，分流改成低延迟优先（全局模式：
 * 全部流量都走这个最快节点，不再按规则分流）；再点一次恢复
 * 原来的节点和规则。切过去时提示一声（界面播开关音 + Toast）。
 * 原来的节点和规则存在 prefs（game_boost_orig_node /
 * game_boost_orig_mode），恢复时照原样写回去。
 * 没有任何节点测过延迟时不启动（界面先提示用户点一次测速）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class GameBoost private constructor() {

    /** 候选节点：名字 + 最近一次测速（毫秒；null = 没测过；<0 = 不通）。 */
    class NodeDelay(val name: String, val delayMs: Int?)

    companion object {
        /** 游戏加速开着（prefs 布尔）。 */
        const val PREF_ACTIVE = "game_boost_active"

        /** 加速前用户选的节点（prefs 字符串）。 */
        const val PREF_ORIG_NODE = "game_boost_orig_node"

        /** 加速前用户的分流模式（prefs 字符串）。 */
        const val PREF_ORIG_MODE = "game_boost_orig_mode"

        /**
         * 挑延迟最低的节点（只看测通的；“自动选择”不参与，它不是
         * 具体节点）。没有测通的返回 null（界面提示先测速）。
         */
        @JvmStatic
        fun pickFastest(nodes: List<NodeDelay>): String? {
            var best: NodeDelay? = null
            for (n in nodes) {
                if (n.name == ConfigGen.AUTO_GROUP_NAME) continue
                if (n.delayMs == null || n.delayMs < 0) continue
                if (best == null || n.delayMs < best.delayMs!!) best = n
            }
            return best?.name
        }
    }
}
