package com.jcclash

/**
 * 通知栏快捷换节点（纯逻辑；通知与广播接收在 NodeSwitchReceiver）。
 *
 * 常驻通知里点“换节点”，弹一张节点列表通知（最多 6 行），点一行
 * 就切过去、直接生效，不用进 App。列表按订阅里的顺序来，最多
 * 6 行（含“自动选择”），当前用的那行打 ✓。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class NodeSwitchList private constructor() {

    /** 一行：节点名 + 是不是当前用的。 */
    class Row(
        @JvmField val name: String,
        @JvmField val isCurrent: Boolean
    )

    companion object {
        /** 列表通知里最多放几行。 */
        const val MAX_ROWS = 6

        /**
         * 拼列表行：按订阅顺序截前 max 行；current 不在列表里时不
         * 额外追加（它一定是订阅里的节点或“自动选择”）。
         */
        @JvmStatic
        fun build(names: List<String>, current: String?, max: Int): List<Row> {
            val out = ArrayList<Row>()
            for (n in names) {
                if (out.size >= max) break
                out.add(Row(n, n == current))
            }
            return out
        }
    }
}
