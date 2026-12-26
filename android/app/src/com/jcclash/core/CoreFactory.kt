package com.jcclash.core

import com.jcclash.ConfigGen
import com.jcclash.CoreChoice

/**
 * 核心工厂（2b 第 5 步，DESIGN.md §6.4，一处）。
 *
 * 启动时按 `core_choice` + 当前选中节点选核心：
 * - 选择是自研核、且选中节点是具体适用节点（9 个协议任一，见
 *   `isJcCoreEligible`）时，返回共享的 `JcCoreCombo`（mihomo 前端 +
 *   jc-core 出站）；
 * - 其余情况（默认核心 / 节点不适用 / “自动选择” / 没选中节点）
 *   返回 `MihomoCore`——启动时回落，设置值保持“自研核”不变，
 *   用户换回适用节点后下次启动自动切过去。
 *
 * `active` 是本次启动实际用的核心：`MiniVpnService.doStart` 里
 * 记下，`MainActivity.switchNodeViaCore` 与 `CoreRpc` 经它切节点；
 * 停代理时清回 `MihomoCore`。引擎实例全进程共享一个（组合单例），
 * 构造器可注入（单测换假实现，不加载 native 库）。
 */
object CoreFactory {

    /** 本次启动实际用的核心（默认 MihomoCore；服务在跑时是它）。 */
    @JvmField
    @Volatile
    var active: Core = MihomoCore

    /** 引擎构造器（生产默认真实 JcCore；单测可换成假实现）。 */
    @JvmField
    var engineSupplier: () -> JcCore = { JcCore() }

    private var cachedEngine: JcCore? = null
    private var cachedCombo: JcCoreCombo? = null

    /** 当前在用的核心（读 `active`，不重新算）。 */
    @JvmStatic
    fun activeCore(): Core = active

    /** 记下本次启动实际用的核心（`MiniVpnService.doStart` 调一次）。 */
    @JvmStatic
    fun setActive(core: Core) {
        active = core
    }

    /** 共享的组合适配器（引擎与组合各一个实例，全进程共用）。 */
    @JvmStatic
    @Synchronized
    fun combo(): JcCoreCombo {
        val engine = cachedEngine ?: engineSupplier().also { cachedEngine = it }
        return cachedCombo ?: JcCoreCombo(engine, MihomoCore).also { cachedCombo = it }
    }

    /**
     * 按选择与选中节点选核心（工厂方法一处）。nodes 是结构化节点表。
     */
    @JvmStatic
    fun create(
        choice: String?,
        selectedNode: String?,
        nodes: List<CoreNode>
    ): Core {
        if (!CoreChoice.isJcCoreChoice(choice)) return MihomoCore
        if (selectedNode.isNullOrEmpty() || selectedNode == ConfigGen.AUTO_GROUP_NAME) {
            return MihomoCore
        }
        val node = nodes.firstOrNull { it.name == selectedNode } ?: return MihomoCore
        if (!isJcCoreEligible(node)) return MihomoCore
        return combo()
    }

    /**
     * 只停引擎（服务停止路径用：TUN 仍由 `MiniVpnService.stopTunBounded`
     * 管，不走 `combo.stop()`，避免 `stopTun` 调两次）。
     * 组合没在跑时什么都不做；引擎 stop 幂等。
     */
    @JvmStatic
    fun stopActiveEngine() {
        if (active is JcCoreCombo) {
            runCatching { cachedEngine?.stop() }
        }
    }

    /** 单测复位：清掉共享实例与 active（生产代码不调）。 */
    @JvmStatic
    @Synchronized
    fun resetForTest() {
        cachedEngine = null
        cachedCombo = null
        active = MihomoCore
        engineSupplier = { JcCore() }
    }
}
