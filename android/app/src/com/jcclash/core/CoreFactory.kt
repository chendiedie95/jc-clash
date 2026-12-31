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

    /**
     * 自研核初始化失败时记下的原因（首次构造 `JcCore()` 即 native
     * 加载 `libgojni.so` 失败时填；成功时为 null）。
     * 真机首测闪退（2026-12-31，荣耀 V20）：`mobile.Mobile.new_()`
     * 触发 gomobile 静态初始化（`System.loadLibrary("gojni")` +
     * Go 运行时 init），失败时抛 `Error`（`UnsatisfiedLinkError` /
     * `ExceptionInInitializerError`），`doStart` 只 catch `Exception`
     * 接不住，进程直接死、App 日志里什么都不剩。修法：这里接住
     * `Throwable` 回落 mihomo，并把原因留给界面显示。
     */
    @Volatile
    var fallbackReason: String? = null
        private set

    /**
     * 自研核构造失败过一次就不再重试 native 加载：同一台机器上
     * `libgojni.so` 加载失败不是偶发，重试只会再崩一次。
     * 用户切回 mihomo 再切回来也不会再试（除非进程重启）。
     */
    @Volatile
    var comboFailed: Boolean = false
        private set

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
     *
     * 自研核构造失败时（native 加载 / Go 初始化抛 `Error`）接住
     * `Throwable` 回落 mihomo，不让 `Error` 冒到 `doStart` 外面把
     * 进程杀掉；失败原因记在 `fallbackReason` 里给界面显示。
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
        if (comboFailed) return MihomoCore
        return try {
            fallbackReason = null
            combo()
        } catch (t: Throwable) {
            // native 加载失败不是偶发：记下原因、以后不再重试，直接回落。
            // 注意：这里不能调 android.util.Log（JVM 单测里它是 Stub，
            // 一调就抛 RuntimeException）；原因只记 fallbackReason，
            // 真机上 MiniVpnService / 诊断页再读它记日志。
            comboFailed = true
            fallbackReason = shortReason(t)
            MihomoCore
        }
    }

    /**
     * 失败原因一句话（给通知栏 / 状态页看，不贴整条堆栈）。
     * `UnsatisfiedLinkError` 说明 .so 没加载上，`ExceptionInInitializerError`
     * 说明 gomobile 静态初始化里 Go 运行时 init 失败。
     */
    @JvmStatic
    fun shortReason(t: Throwable): String {
        val msg = t.message?.takeIf { it.isNotBlank() } ?: ""
        val kind = when (t) {
            is UnsatisfiedLinkError -> "自研核 native 库加载失败"
            is ExceptionInInitializerError -> "自研核初始化失败"
            is NoClassDefFoundError -> "自研核组件缺失"
            else -> "自研核启动失败"
        }
        return if (msg.isEmpty()) kind else "$kind（$msg）"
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
        fallbackReason = null
        comboFailed = false
    }
}
