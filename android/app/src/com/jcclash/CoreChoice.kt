package com.jcclash

import com.jcclash.core.CoreNode
import com.jcclash.core.isVlessReality

/**
 * 核心选择（2b 步骤③）：默认核心 mihomo / 自研核 jc-core 两档。
 *
 * 判定逻辑（三层里的 App 侧一层）：
 * - `IsVlessReality` 谓词：只有 VLESS + TLS + Reality（公钥与
 *   short-id 都在）+ flow 为空/xtls-r-vision/xtls-rprx-vision +
 *   传输方式为 TCP（空算 TCP）的节点，才能走自研核；
 * - UI 置灰：自研核模式下不适用节点在节点列表里置灰、点它只提示原因；
 * - 适配器守卫：JcCore 适配器启动时再查一遍，不适用回
 *   `ErrNodeNotEligible`（第 4 步接线）。
 *
 * 默认选择永远是 mihomo：老用户升级后不写 prefs、不改行为。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
object CoreChoice {

    /** SharedPreferences 里存核心选择的键。 */
    const val PREF_CORE_CHOICE = "core_choice"

    /** 默认核心：mihomo（全部协议）。 */
    const val CHOICE_MIHOMO = "mihomo"

    /** 自研核：jc-core（仅 VLESS + Reality）。 */
    const val CHOICE_JC_CORE = "jc-core"

    /**
     * 解析存下来的选择值：null / 空白 / 未知值一律当默认核心，
     * 只有字面 "jc-core" 才是自研核（老用户升级后行为不变）。
     */
    @JvmStatic
    fun parseChoice(raw: String?): String {
        return if (raw == CHOICE_JC_CORE) CHOICE_JC_CORE else CHOICE_MIHOMO
    }

    /** 当前选择是不是自研核。 */
    @JvmStatic
    fun isJcCoreChoice(raw: String?): Boolean {
        return parseChoice(raw) == CHOICE_JC_CORE
    }

    /** 该节点能不能走自研核（与 Go 侧 `IsVlessReality` 同义）。 */
    @JvmStatic
    fun isEligible(map: Map<String, Any?>): Boolean {
        val node = CoreNode.fromMap(map) ?: return false
        return isVlessReality(node)
    }

    /**
     * 不适用时的一句话原因（有序：先报最先不满足的一项）：
     * 不是 VLESS 节点（当前是 X）/ 没开 TLS / 没有 Reality 公钥 /
     * 没有 Reality short-id / 不支持该 flow（仅空、xtls-r-vision 或
     * xtls-rprx-vision）/ 不支持该传输方式（仅 TCP）。
     * 适用时返回 ""。
     */
    @JvmStatic
    fun explainIneligible(map: Map<String, Any?>): String {
        val node = CoreNode.fromMap(map) ?: return "节点配置不完整"
        if (node.type.lowercase() != "vless") {
            return "不是 VLESS 节点（当前是 " + node.type + "）"
        }
        if (!node.tls) return "没开 TLS"
        if (node.realityPublicKey.isBlank()) return "没有 Reality 公钥"
        if (node.realityShortId.isBlank()) return "没有 Reality short-id"
        val flow = node.flow.lowercase()
        if (flow != "" && flow != "xtls-r-vision" && flow != "xtls-rprx-vision") {
            return "不支持该 flow（仅空、xtls-r-vision 或 xtls-rprx-vision）"
        }
        val network = node.network.lowercase()
        if (network != "" && network != "tcp") {
            return "不支持该传输方式（仅 TCP）"
        }
        return ""
    }

    /** 从节点表里挑出能走自研核的节点（保持原顺序）。 */
    @JvmStatic
    fun eligibleNodes(proxies: List<Map<String, Any?>>): List<Map<String, Any?>> {
        return proxies.filter { isEligible(it) }
    }

    /** 能走自研核的节点数。 */
    @JvmStatic
    fun countEligible(proxies: List<Map<String, Any?>>): Int {
        return eligibleNodes(proxies).size
    }
}
