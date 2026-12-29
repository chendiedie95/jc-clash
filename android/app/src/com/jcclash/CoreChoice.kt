package com.jcclash

import com.jcclash.core.CoreNode
import com.jcclash.core.explainJcCoreIneligible
import com.jcclash.core.isJcCoreEligible

/**
 * 核心选择（2b 步骤③）：默认核心 mihomo / 自研核 jc-core 两档。
 *
 * 判定逻辑（三层里的 App 侧一层）：
 * - `isJcCoreEligible` 谓词：与 Go 侧 `config.ValidateNode` 同义，
 *   9 个协议（VLESS+Reality、Trojan、SS、VMess、TUIC、AnyTLS、Hy2、
 *   TrustTunnel）符合各自准入的节点才能走自研核；
 * - UI 置灰：自研核模式下不适用节点在节点列表里置灰、点它只提示原因；
 * - 适配器守卫：JcCore 适配器启动时再查一遍，不适用回
 *   `ErrNodeNotEligible`（第 4 步接线）。
 *
 * 默认选择是自研核 jc-core（2026-12-29 用户定）：没存过选择的新用户
 * 和老用户升级后默认都走自研核；自研核不稳（启动失败）时
 * MiniVpnService.doStart 里自动回落到 mihomo，代理不断。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
object CoreChoice {

    /** SharedPreferences 里存核心选择的键。 */
    const val PREF_CORE_CHOICE = "core_choice"

    /** 默认核心：mihomo（全部协议；自研核不稳时的回落目标）。 */
    const val CHOICE_MIHOMO = "mihomo"

    /** 自研核：jc-core（9 个协议，见 isJcCoreEligible；默认）。 */
    const val CHOICE_JC_CORE = "jc-core"

    /**
     * 解析存下来的选择值：null / 空白 / 未知值一律当自研核（默认）。
     * 只有字面 "mihomo" 才是默认核心。老用户升级后没存过选择，
     * 默认从 mihomo 改成自研核；已明确选过 mihomo 的不受影响。
     */
    @JvmStatic
    fun parseChoice(raw: String?): String {
        return if (raw == CHOICE_MIHOMO) CHOICE_MIHOMO else CHOICE_JC_CORE
    }

    /** 当前选择是不是自研核。 */
    @JvmStatic
    fun isJcCoreChoice(raw: String?): Boolean {
        return parseChoice(raw) == CHOICE_JC_CORE
    }

    /** 该节点能不能走自研核（与 Go 侧 `config.ValidateNode` 同义）。 */
    @JvmStatic
    fun isEligible(map: Map<String, Any?>): Boolean {
        val node = CoreNode.fromMap(map) ?: return false
        return isJcCoreEligible(node)
    }

    /**
     * 不适用时的一句话原因（与 Go 侧 `config.ExplainIneligible` 同义，
     * 有序：先报最先不满足的一项）；适用时返回 ""。
     */
    @JvmStatic
    fun explainIneligible(map: Map<String, Any?>): String {
        val node = CoreNode.fromMap(map) ?: return "节点配置不完整"
        return explainJcCoreIneligible(node)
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
