package com.jcclash

/**
 * 订阅更新差异预览 + 失败保留旧缓存（v2.3.4 追加⑪）。
 *
 * 更新前看改了啥：新订阅拉下来先跟旧的比（按节点名比），
 * 生成“新增 X 个、删除 Y 个、不变 Z 个”的预览，用户点了
 * 确认才真正换上去；自动更新时把差异文本记进 prefs，
 * 用户在“更多”里随时能看上次更新改了啥。
 *
 * 失败保留旧缓存：拉取/解析失败时不动旧的 sub.yaml 与
 * config.yaml（SubUpdateService 本来就只在成功时才写文件，
 * 这里把这条规矩写成可单测的判定：fetchOk=false → keepOld=true），
 * 代理继续用旧节点跑，不会因为一次更新失败就没网。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SubDiff private constructor() {

    /** 一次差异。 */
    class Diff(
        /** 新增的节点名。 */
        @JvmField val added: List<String>,
        /** 删除的节点名。 */
        @JvmField val removed: List<String>,
        /** 不变的节点名。 */
        @JvmField val kept: List<String>
    ) {
        /** 有没有任何变化。 */
        fun hasChange(): Boolean = added.isNotEmpty() || removed.isNotEmpty()

        /** 预览文本（中文）。 */
        fun previewText(): String {
            val sb = StringBuilder()
            sb.append("原来 ").append(kept.size + removed.size).append(" 个节点")
                .append("，更新后 ").append(kept.size + added.size).append(" 个")
            if (!hasChange()) {
                sb.append("，一个没变")
                return sb.toString()
            }
            if (added.isNotEmpty()) {
                sb.append("\n新增 ").append(added.size).append(" 个：")
                    .append(added.take(5).joinToString("、"))
                if (added.size > 5) sb.append(" 等")
            }
            if (removed.isNotEmpty()) {
                sb.append("\n删除 ").append(removed.size).append(" 个：")
                    .append(removed.take(5).joinToString("、"))
                if (removed.size > 5) sb.append(" 等")
            }
            return sb.toString()
        }
    }

    companion object {
        /** prefs 键：上次更新的差异文本。 */
        const val PREF_LAST_DIFF = "last_sub_diff"

        /** 比两次节点名列表（纯函数，可单测）。 */
        @JvmStatic
        fun diff(oldNames: List<String>?, newNames: List<String>?): Diff {
            val old = oldNames ?: emptyList()
            val new = newNames ?: emptyList()
            val oldSet = old.toSet()
            val newSet = new.toSet()
            return Diff(
                new.filter { !oldSet.contains(it) },
                old.filter { !newSet.contains(it) },
                new.filter { oldSet.contains(it) }
            )
        }

        /**
         * 拉取失败时保不保留旧缓存：永远保留（fetchOk=false → true；
         * 解析失败也一样，旧配置不动，代理继续跑）。
         */
        @JvmStatic
        fun shouldKeepOld(fetchOk: Boolean): Boolean = !fetchOk
    }
}
