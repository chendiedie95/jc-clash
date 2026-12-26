package com.jcclash.core

/**
 * 核心抽象层 Kotlin 侧声明（DESIGN.md §3.3 的 Kotlin 映射，2b 步骤①）。
 *
 * 这是 gomobile 生成的绑定之上的薄包装：接口形状与 Go 侧 `coreapi.Core`
 * 一一对应（方法名、语义、错误码），mihomo 适配器（`MihomoCore`）与
 * 自研核适配器（第 5 步的 `JcCore`）都实现它；App 侧调用点只认这个
 * 接口，不直接碰 `Clash.*`。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 注意：`context.Context` 不进 gomobile 绑定——Kotlin 侧超时用毫秒数
 * 参数传（测速默认 8 秒、启动 15 秒，与两端现状一致）。
 */

/** 核心错误：code 与 Go 侧哨兵错误一一对应，调用方按 code 分支，不要猜 message。 */
class CoreException(
    @JvmField val code: String,
    message: String
) : Exception(message) {
    companion object {
        /** 该适配器没有这个能力（调用方不要当成功吞掉，要让用户看得到）。 */
        const val NOT_SUPPORTED = "not_supported"

        /** 核心没在跑。 */
        const val NOT_RUNNING = "not_running"

        /** 核心已在跑，重复启动。 */
        const val ALREADY_RUNNING = "already_running"

        /** 节点不适用该核心（例如自研核遇到了非 VLESS+Reality 节点）。 */
        const val NODE_NOT_ELIGIBLE = "node_not_eligible"

        /** 配置结构有问题（缺字段、端口越界等）。 */
        const val INVALID_CONFIG = "invalid_config"

        /** 启动前验真失败（核心未加载、文件被篡改等）。 */
        const val VERIFY_FAILED = "verify_failed"
    }
}

/** 核心状态：与安卓 `ProxyLifecycle` 的四态对齐。 */
enum class CoreState {
    IDLE, STARTING, RUNNING, STOPPING;

    /** 状态字符串（idle / starting / running / stopping），诊断与 RPC 用。 */
    fun label(): String = name.lowercase()
}

/** 分流模式：rule / global / direct，三档与两端现状一致。 */
enum class CoreMode {
    RULE, GLOBAL, DIRECT;

    fun label(): String = name.lowercase()

    companion object {
        @JvmStatic
        fun fromString(raw: String?): CoreMode = when (raw?.lowercase()?.trim()) {
            "global" -> GLOBAL
            "direct" -> DIRECT
            else -> RULE
        }
    }
}

/** 测速方法：核心只实现 CONNECT；TCP / ICMP 由 App 侧实现。 */
enum class CoreDelayMethod {
    AUTO, CONNECT, TCP, ICMP;

    fun label(): String = name.lowercase()
}

/**
 * 一个出站节点（结构化参数，不经过 YAML 字符串）。
 * 字段名与两端现有的节点 map 键对齐（`SubParser` / `NodeUriParser` 的键）。
 * 敏感字段（uuid / public-key / short-id / password）在日志里一律不打印，
 * 序列化落盘前必须脱敏；本文件所有示例只用占位符。
 */
class CoreNode(
    @JvmField val type: String,
    @JvmField val name: String,
    @JvmField val server: String,
    @JvmField val port: Int,
    @JvmField val uuid: String = "",
    @JvmField val password: String = "",
    @JvmField val tls: Boolean = false,
    @JvmField val serverName: String = "",
    @JvmField val fingerprint: String = "",
    @JvmField val alpn: List<String> = emptyList(),
    @JvmField val flow: String = "",
    @JvmField val network: String = "",
    /** Reality 服务端公钥（仅 VLESS + Reality 节点）。 */
    @JvmField val realityPublicKey: String = "",
    /** Reality short-id（仅 VLESS + Reality 节点）。 */
    @JvmField val realityShortId: String = "",
    /** 其他协议字段（cipher / alterId / sni / udp …）原样透传，适配器按需取。 */
    @JvmField val raw: Map<String, Any?> = emptyMap()
) {
    companion object {
        /**
         * 从 App 侧节点 map 转结构化节点（DESIGN.md §5.4 的转换规则）：
         * 按键直取；`reality-opts` 是嵌套 map（public-key / short-id）；
         * 缺字段不补默认值、不猜测，缺了就是缺了，校验时报出来。
         */
        @JvmStatic
        fun fromMap(map: Map<String, Any?>?): CoreNode? {
            if (map == null) return null
            val name = map["name"]?.toString() ?: ""
            if (name.isEmpty()) return null
            val realityOpts = map["reality-opts"] as? Map<*, *>
            val alpnRaw = map["alpn"]
            val alpn = when (alpnRaw) {
                is List<*> -> alpnRaw.mapNotNull { it?.toString() }
                is String -> if (alpnRaw.isEmpty()) emptyList() else listOf(alpnRaw)
                else -> emptyList()
            }
            return CoreNode(
                type = map["type"]?.toString()?.lowercase()?.trim() ?: "",
                name = name,
                server = map["server"]?.toString()?.trim() ?: "",
                port = map["port"]?.toString()?.toIntOrNull() ?: 0,
                uuid = map["uuid"]?.toString() ?: "",
                password = map["password"]?.toString() ?: "",
                tls = when (val t = map["tls"]) {
                    is Boolean -> t
                    is String -> t.equals("true", ignoreCase = true)
                    else -> false
                },
                serverName = map["servername"]?.toString() ?: "",
                fingerprint = map["fingerprint"]?.toString() ?: "",
                alpn = alpn,
                flow = map["flow"]?.toString()?.trim() ?: "",
                network = map["network"]?.toString()?.trim() ?: "",
                realityPublicKey = realityOpts?.get("public-key")?.toString() ?: "",
                realityShortId = realityOpts?.get("short-id")?.toString() ?: "",
                raw = map
            )
        }
    }
}

/**
 * 自研核的准入判定（与 Go 侧 `coreapi.IsVlessReality` 同一份语义，
 * 见 DESIGN.md §6.2 / §3.3）：
 * type == "vless" 且 tls 开且 reality 公钥与 short-id 都在；
 * flow 为空或 xtls-r-vision / xtls-rprx-vision；network 为空或 tcp。
 */
fun isVlessReality(n: CoreNode): Boolean {
    if (n.type != "vless" || !n.tls) return false
    if (n.realityPublicKey.isEmpty() || n.realityShortId.isEmpty()) return false
    if (n.flow.isNotEmpty() && n.flow != "xtls-r-vision" && n.flow != "xtls-rprx-vision") return false
    if (n.network.isNotEmpty() && n.network != "tcp") return false
    return true
}

/** 一次 ApplyConfig / Start 的全部输入。 */
class CoreConfig(
    @JvmField val nodes: List<CoreNode> = emptyList(),
    /** 当前选中节点名；可为“自动选择”。 */
    @JvmField val selectedNode: String = "",
    @JvmField val mode: CoreMode = CoreMode.RULE,
    /**
     * mihomo 适配器用的整份 YAML 文本（App 侧 `ConfigGen` 的产物，
     * 原样传进来，适配器只负责写文件与校验）。
     * 自研核适配器忽略本字段（它只读 Nodes + SelectedNode）。
     */
    @JvmField val rawYaml: String = "",
    /** 核心工作目录（安卓 filesDir）。 */
    @JvmField val homeDir: String = "",
    /** 安卓侧 `Build.VERSION.SDK_INT`（quickSetup 的 initJson 用）；JVM 单测填 0。 */
    @JvmField val sdkInt: Int = 0
)

/** 一次 CONNECT 测速的结果。 */
class CoreDelayResult(
    /** 成功为毫秒数；失败为 -1。 */
    @JvmField val ms: Int,
    /** 本次实际用的方法（核心侧永远是 connect）。 */
    @JvmField val method: CoreDelayMethod = CoreDelayMethod.CONNECT,
    /**
     * 失败原因，与两端现状的文案对齐（`DelayTester.reasonText` 的输出）：
     * ""（成功）/ "控制器连不上" / "节点拉测速地址超时" / "超时" / "控制器异常"；
     * “直连测速地址也不通”那句放 `extra` 里，不拼进 reason。
     */
    @JvmField val reason: String = "",
    /** 附加说明（如“；直连测速地址也不通”），显示时跟在原因后面。 */
    @JvmField val extra: String = "",
    /** 超时重测后才通（v2.3.4 安卓语义）。 */
    @JvmField val retried: Boolean = false
) {
    fun ok(): Boolean = ms >= 0
}

/**
 * 流量快照。
 *
 * 口径（G-6，上游 bridge.go 已核实）：
 * - UpTotal / DownTotal 是自本次启动以来的累计字节（`getTotalTraffic()`，
 *   `statistic.DefaultManager.Total()`，永不清零）；
 * - UpSpeed / DownSpeed 是最近 1 秒窗口内的字节数（`getTraffic()`，
 *   `statistic.DefaultManager.Now()`，本身就是每秒速率采样），不是
 *   两次累计值的差分——不要再对它做差分。
 */
class CoreTrafficSnapshot(
    @JvmField val upTotal: Long,
    @JvmField val downTotal: Long,
    @JvmField val upSpeed: Long,
    @JvmField val downSpeed: Long,
    @JvmField val atMs: Long
)

/** 一条活动连接（连接记录用）。 */
class CoreConnection(
    @JvmField val id: String,
    /** 目标域名，空时填“<destinationIP>:<destinationPort>”。 */
    @JvmField val host: String,
    @JvmField val rule: String,
    /** 经过的策略组/节点链。 */
    @JvmField val chains: List<String>,
    /** 出口节点（chains 最后一个），直连/拒绝时是 DIRECT/REJECT。 */
    @JvmField val node: String,
    @JvmField val upload: Long,
    @JvmField val download: Long,
    @JvmField val upSpeed: Long,
    @JvmField val downSpeed: Long,
    /** 连接开始时间戳（毫秒）。 */
    @JvmField val startedAtMs: Long
)

/** 一条核心日志（已脱敏，不含订阅链接、密码、token、UUID、公钥）。 */
class CoreLogEvent(
    @JvmField val atMs: Long,
    @JvmField val level: String,
    @JvmField val message: String
)

/** 核心自述：调用方用它决定哪些功能可展示，而不是用版本号去猜。 */
class CoreCapabilities(
    /** true = 纯出站引擎（jc-core）；false = 全功能引擎（mihomo）。 */
    @JvmField val outboundOnly: Boolean,
    /** 该核心能直出的协议（jc-core 只有 ["vless"]，且仅 Reality 子集）。 */
    @JvmField val protocols: List<String>,
    /** 是否支持不断流切换。 */
    @JvmField val seamlessSwitch: Boolean,
    /** 是否支持经核心测速（CONNECT）。 */
    @JvmField val delayViaCore: Boolean,
    /** 是否支持流量累计。 */
    @JvmField val traffic: Boolean,
    /** 是否支持连接快照。 */
    @JvmField val connections: Boolean,
    /** 是否支持读核心日志。 */
    @JvmField val logs: Boolean,
    /** 是否支持热改模式（PATCH /configs 语义；安卓 mihomo: false）。 */
    @JvmField val hotSetMode: Boolean
)

/**
 * 核心抽象层。mihomo 适配器与自研核适配器都实现它。
 *
 * 约束（DESIGN.md §3.2）：
 * - 启动是异步的，状态机留在 App 侧（`ProxyLifecycle`）；接口只做幂等 guard。
 * - 配置加载 ≠ 热加载：`applyConfig` = 校验 → 写入 → 若在跑则由调用方重启生效。
 * - 切换节点失败必须返回错误/失败让调用方回落重启，不许在适配器里悄悄重启。
 * - 流量给累计值 + 速率（见 `CoreTrafficSnapshot`）；速率算不出填 0，不许编。
 * - 日志拿不到返回 `ErrNotSupported`（抛 `CoreException(NOT_SUPPORTED)`），不许编假日志。
 */
interface Core {
    /** 实现名（"mihomo" / "jc-core"），诊断与日志里用；界面不展示。 */
    fun name(): String

    /** 核心版本（例如 "v1.19.35" / "jc-core v0.1.0"）；只给诊断页与日志用，不上主界面。 */
    fun version(): String

    /** 能力自述。 */
    fun capabilities(): CoreCapabilities

    /**
     * 启动核心。cfg 是 ApplyConfig 同一份输入（启动即带配置）。
     * 语义：校验 → 写配置 → 起引擎 → 等就绪才返回。
     * 已在跑抛 `ALREADY_RUNNING`；配置错抛可读的错误。
     */
    fun start(cfg: CoreConfig)

    /** 停止核心。优雅停，超时强杀；已停返回（幂等）。 */
    fun stop()

    /** 当前状态（idle / starting / running / stopping）。 */
    fun state(): CoreState

    /**
     * 加载/应用配置。语义：校验 → 写入 → 若在跑则由调用方重启生效。
     * 未在跑时只校验与写入，下次 Start 生效。返回错误时旧配置保持可用。
     */
    fun applyConfig(cfg: CoreConfig)

    /** 只校验配置，不写、不重启。供设置页“保存前检查”与 RPC `config.validate` 用。 */
    fun validate(cfg: CoreConfig)

    /**
     * 不断流切换节点。name 可为“自动选择”。
     * 成功返回 true；核心没在跑、节点不存在或不适用返回 false
     *（调用方回落到重启，见 §3.2 约束 3）。
     */
    fun selectNode(name: String): Boolean

    /**
     * 切换分流模式（rule / global / direct）。
     * 安卓 mihomo 适配器：只记下模式，下次 ApplyConfig 生效（`HotSetMode:false`，
     * 调用方不要以为热生效了）。
     */
    fun setMode(mode: CoreMode)

    /**
     * 经核心测速（CONNECT 语义）：走选中节点拉一次 testURL。
     * 失败时 `ms = -1`，`reason` 写清哪一步失败。
     * 核心没在跑时返回 `reason = "控制器连不上"` 的失败结果（不要翻译成“不通”）。
     */
    fun testDelay(nodeName: String, testUrl: String, timeoutMs: Int): CoreDelayResult

    /**
     * 取某节点的出站地址（server + port + 协议类型），供 App 侧 TCP / ICMP
     * 测速直连用。节点不存在返回 null。
     */
    fun nodeEndpoint(nodeName: String): Triple<String, Int, String>?

    /**
     * 流量快照（累计值 + 速率，见 `CoreTrafficSnapshot`）。
     * 核心没在跑抛 `CoreException(NOT_RUNNING)`。
     */
    fun traffic(): CoreTrafficSnapshot

    /** 当前活动连接快照。核心没在跑抛 `CoreException(NOT_RUNNING)`。 */
    fun connections(): List<CoreConnection>

    /**
     * 最近的日志行（最多 n 条，n <= 0 时实现方定上限）。
     * 拿不到抛 `CoreException(NOT_SUPPORTED)`；不要为了凑数编日志。
     */
    fun logs(n: Int, level: String): List<CoreLogEvent>

    /**
     * 启动前验真（核心文件/库的完整性）。
     * 验真失败抛 `CoreException`，调用方拒绝 Start。
     */
    fun verify()
}
