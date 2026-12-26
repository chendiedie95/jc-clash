package com.jcclash.core

import com.jcclash.ConfigCompat
import com.jcclash.ConfigGen
import com.jcclash.ConnectionsClient
import com.jcclash.CoreUpdate
import com.jcclash.CoreVerify
import com.jcclash.DelayTester
import com.jcclash.Json
import com.jcclash.LogPanel
import com.jcclash.SeamlessSwitch
import com.jcclash.SubParser
import io.github.oviron.libmihomo.Clash
import io.github.oviron.libmihomo.InvokeInterface
import io.github.oviron.libmihomo.TunInterface
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * mihomo 适配器（2b 步骤②，DESIGN.md §4.1）。
 *
 * 只做“把 `Core` 接口翻译成现有调用”，不改 mihomo 的任何行为：
 * `Clash.*` 调用从 `MiniVpnService` / `MainActivity` / `BentoActivity`
 * 搬过来，拼装参数、超时、错误文案一律原样。
 *
 * 依赖注入（供 JVM 单测）：
 * - `port`：默认调真实 `Clash.*`；单测换成假实现，不加载 native 库。
 * - `stateProvider`：默认 IDLE；`MiniVpnService` 绑 `ProxyLifecycle` 的状态。
 * - `environment`：`MiniVpnService.onCreate` 绑 filesDir 外的路径
 *  （nativeLibraryDir + 内置哈希读取器）。
 *
 * G-6（上游 bridge.go 已核实，见 `~/workspace/jc-core/.tmp-2b-notes/android-123.md`）：
 * - `getTraffic()` = `statistic.DefaultManager.Now()`：最近 1 秒窗口内的
 *   字节数（速率采样），不是累计；`trafficJson()` 原样返回，供速率采样
 *   与“实时上行/下行”显示用。
 * - `getTotalTraffic()` = `statistic.DefaultManager.Total()`：自启动以来
 *   的累计字节，永不清零；`totalTrafficJson()` 原样返回，供日统计用。
 * - 两者不要混用、不要互相推导。
 *
 * G-6 其余 6 个方法（AAR 方法表比 DESIGN.md 多出来的）：
 * - `assertReady()`：进 `load()` 的启动前置检查（只查 `loaded` 标志，
 *   不要求 quickSetup，可安全放在 load 后）。
 * - `invokeAction` / `setEventListener` / `suspended` / `forceGC` /
 *   `updateDNS`：透传方法已暴露（`invokeAction` / `setEventListener` /
 *   `setSuspended` / `forceGC` / `updateDNS`），App 内无调用方，不接线。
 * - `main.handleResetTraffic`（只经 `invokeAction({"method":"resetTraffic"})`
 *   触发）：`resetTraffic()` 只暴露、不接线、不调用——它存在但 App 从未用过。
 *
 * G-7（日志，已接线，2026-12-26 按上游 v0.3.23 源码核实）：
 * - 动作：`invokeAction({"id","method":"startLog"})` / `"stopLog"`（方法串见上游
 *   `constant.go`：`startLogMethod = "startLog"`，`stopLogMethod = "stopLog"`）。
 * - 事件：`Clash.setEventListener` 收到的 JSON 是
 *   `{"type":"log","data":{"LogLevel":"info","Payload":"..."}}`
 *   （`Message{Type: LogMessage, Data: log.Event}`，见上游 `constant.go` +
 *   `log_stream.go`；`LogLevel` 靠 `MarshalText()` 序列化成 "debug"/"info"/
 *   "warning"/"error"/"silent"，`Event` 本身无 json tag、字段名即 LogLevel/Payload）。
 * - 级别过滤在服务端：低于 mihomo 全局 log 级别的事件直接丢弃（`log_stream.go`），
 *   App 生成的配置里 `log-level` 是 "warning"，所以默认只收到 warning/error；
 *   想看 info/debug 须把配置的 log-level 调低（另议，不在本轮改）。
 * - `logs()` 的实现：首次调用时接监听 + 发 startLog，事件进 200 条环形缓冲
 *   （收到的时间当 atMs，Payload 过 `LogPanel.redactLine` 脱敏）；`stop()` 时
 *   发 stopLog + 清监听。事件解析失败只丢该条，不炸调用方。
 *
 * G-8（时序）：安卓没有常驻循环。`connections()` 是 HTTP 快照版
 * （`GET /connections`，与 `MainActivity.fetchNodeTrafficSnapshot` 原来
 * 的取数一致，5 秒一次）；`ConnectionsClient.connect()` 的 WS 长连接
 * 仍是页面级的，不搬进适配器。
 */
object MihomoCore : Core {

    /**
     * 底层 Clash 调用的端口。生产用 `RealClashPort`（直调 `Clash.*`）；
     * JVM 单测换成假实现。
     */
    interface ClashPort {
        fun load(dir: String)
        fun bridgeAbi(): Int
        fun assertReady()
        fun isLoaded(): Boolean
        fun quickSetup(initJson: String, setupJson: String, onResult: (String?) -> Unit)
        fun startTun(
            fd: Int, tunBridge: TunInterface, device: String, stack: String,
            address: String, dns: String, mtu: Int
        ): String?

        fun stopTun()
        fun getTraffic(): String
        fun getTotalTraffic(): String
        fun invokeAction(actionJson: String, onResult: (String?) -> Unit)
        fun setEventListener(onEvent: ((String?) -> Unit)?)
        fun suspended(suspended: Boolean)
        fun forceGC()
        fun updateDNS(servers: String)
    }

    /** 生产实现：直调 `Clash.*`（与搬运前 `MiniVpnService` 的调法一致）。 */
    class RealClashPort : ClashPort {
        override fun load(dir: String) = Clash.load(dir)
        override fun bridgeAbi(): Int = Clash.bridgeABI()
        override fun assertReady() = Clash.assertReady()
        override fun isLoaded(): Boolean = Clash.isLoaded()
        override fun quickSetup(initJson: String, setupJson: String, onResult: (String?) -> Unit) {
            Clash.quickSetup(initJson, setupJson, object : InvokeInterface {
                override fun onResult(r: String?) {
                    onResult(r)
                }
            })
        }

        override fun startTun(
            fd: Int, tunBridge: TunInterface, device: String, stack: String,
            address: String, dns: String, mtu: Int
        ): String? = Clash.startTUN(fd, tunBridge, device, stack, address, dns, mtu)

        override fun stopTun() = Clash.stopTun()
        override fun getTraffic(): String = Clash.getTraffic()
        override fun getTotalTraffic(): String = Clash.getTotalTraffic()
        override fun invokeAction(actionJson: String, onResult: (String?) -> Unit) {
            Clash.invokeAction(actionJson, object : InvokeInterface {
                override fun onResult(r: String?) {
                    onResult(r)
                }
            })
        }

        override fun setEventListener(onEvent: ((String?) -> Unit)?) {
            if (onEvent == null) {
                Clash.setEventListener(null as InvokeInterface?)
            } else {
                Clash.setEventListener(object : InvokeInterface {
                    override fun onResult(r: String?) {
                        onEvent(r)
                    }
                })
            }
        }

        override fun suspended(suspended: Boolean) = Clash.suspended(suspended)
        override fun forceGC() = Clash.forceGC()
        override fun updateDNS(servers: String) = Clash.updateDNS(servers)
    }

    /** 安卓侧运行环境（`MiniVpnService.onCreate` 绑定）。 */
    class Environment(
        @JvmField val nativeLibraryDir: File,
        @JvmField val readBuiltinExpected: () -> String?
    )

    @JvmField
    var port: ClashPort = RealClashPort()

    /** 核心外部控制端口（安卓固定 9090；运行时端口走这个变量，见 G-11）。 */
    @JvmField
    var controllerPort: Int = ConfigGen.CONTROLLER_PORT

    /** 核心初始化超时（quickSetup 等待上限，与搬运前一致）。 */
    const val QUICK_SETUP_TIMEOUT_MS = 15000L

    private var environment: Environment? = null
    private var stateProvider: () -> CoreState = { CoreState.IDLE }
    private var cachedNodes: List<CoreNode> = emptyList()

    /** `SetMode` 记下的模式（下次 ApplyConfig 生效）；`HotSetMode:false`。 */
    @JvmField
    var lastMode: CoreMode = CoreMode.RULE

    /**
     * `SetMode` 的通知钩子：调用方（如 `MainActivity`）绑上后，模式变化
     * 时收到回调去写 `SharedPreferences`。适配器自己不碰 prefs。
     */
    @JvmField
    var onModeChanged: ((CoreMode) -> Unit)? = null

    /** 绑定安卓侧运行环境（`MiniVpnService.onCreate` 调一次）。 */
    @JvmStatic
    fun bindEnvironment(nativeLibraryDir: File, readBuiltinExpected: () -> String?) {
        environment = Environment(nativeLibraryDir, readBuiltinExpected)
    }

    /** 绑定状态来源（`MiniVpnService.onCreate` 绑 `ProxyLifecycle` 的状态）。 */
    @JvmStatic
    fun bindStateProvider(provider: () -> CoreState) {
        stateProvider = provider
    }

    // ---- Core 接口 ----

    override fun name(): String = "mihomo"

    override fun version(): String = CoreUpdate.CURRENT_CORE

    override fun capabilities(): CoreCapabilities = CoreCapabilities(
        outboundOnly = false,
        protocols = SubParser.SUPPORTED_TYPES.sorted(),
        seamlessSwitch = true,
        delayViaCore = true,
        traffic = true,
        connections = true,
        logs = true,
        hotSetMode = false
    )

    override fun start(cfg: CoreConfig) {
        val env = environment
            ?: throw CoreException(
                CoreException.VERIFY_FAILED, "MihomoCore 未绑定运行环境"
            )
        val configFile = File(cfg.homeDir, "config.yaml")
        if (!configFile.exists()) throw Exception("配置文件不存在，请先导入订阅")
        val node = cfg.selectedNode
        if (node.isEmpty()) throw Exception("请先选一个节点")
        cachedNodes = cfg.nodes
        lastMode = cfg.mode
        val loadDir = resolveLoadDir(File(cfg.homeDir), env.nativeLibraryDir, env.readBuiltinExpected)
        load(loadDir)
        quickSetup(buildInitJson(cfg.homeDir, cfg.sdkInt), ConfigGen.selectedMapJson(node))
    }

    override fun stop() {
        stopLogStream()
        stopTun()
    }

    // ---- G-7 核心日志流（环形缓冲 + 懒启动）----
    private val logLock = Any()
    private val logBuffer = ArrayDeque<CoreLogEvent>()
    private var logStreamStarted = false

    /** 日志环形缓冲上限（条）。 */
    private const val LOG_BUFFER_MAX = 200

    private fun levelRank(level: String): Int = when (level.lowercase()) {
        "debug" -> 0
        "info" -> 1
        "warning" -> 2
        "error" -> 3
        else -> 1
    }

    /**
     * 接通日志流（幂等）：先接监听再发 startLog，避免启动瞬间丢事件。
     * 注意 `Clash.setEventListener` 是全局单监听，App 内只有 logs() 用它。
     */
    private fun ensureLogStream() {
        synchronized(logLock) {
            if (logStreamStarted) return
            port.setEventListener { json -> onLogEvent(json) }
            logStreamStarted = true
        }
        val action = "{\"id\":\"log-${System.currentTimeMillis()}\",\"method\":\"startLog\"}"
        try {
            port.invokeAction(action) { }
        } catch (_: Exception) {
            // startLog 失败不抛：logs() 返回已缓冲的事件（可能为空），不炸调用方
        }
    }

    /** 停日志流（best effort）：发 stopLog + 清监听，缓冲保留供 logs() 继续读。 */
    private fun stopLogStream() {
        val wasStarted: Boolean
        synchronized(logLock) {
            wasStarted = logStreamStarted
            logStreamStarted = false
        }
        if (!wasStarted) return
        try {
            port.setEventListener(null)
        } catch (_: Exception) {
        }
        try {
            val action = "{\"id\":\"log-${System.currentTimeMillis()}\",\"method\":\"stopLog\"}"
            port.invokeAction(action) { }
        } catch (_: Exception) {
        }
    }

    /** 一条上游日志事件进缓冲（解析失败只丢该条）。 */
    private fun onLogEvent(json: String?) {
        if (json == null) return
        try {
            val parsed = Json.parse(json)
            val obj = Json.obj(parsed) ?: return
            if (Json.str(obj, "type", "") != "log") return
            val data = Json.obj(obj["data"]) ?: return
            val level = Json.str(data, "LogLevel", "info").lowercase()
            val payload = Json.str(data, "Payload", "")
            if (payload.isEmpty()) return
            val event = CoreLogEvent(
                atMs = System.currentTimeMillis(),
                level = level,
                message = LogPanel.redactLine(payload)
            )
            synchronized(logLock) {
                logBuffer.addLast(event)
                while (logBuffer.size > LOG_BUFFER_MAX) logBuffer.removeFirst()
            }
        } catch (_: Exception) {
            // 丢掉该条
        }
    }

    override fun state(): CoreState {
        return try {
            stateProvider()
        } catch (e: Exception) {
            CoreState.IDLE
        }
    }

    override fun applyConfig(cfg: CoreConfig) {
        validate(cfg)
        cachedNodes = cfg.nodes
        lastMode = cfg.mode
        // 只负责“写文件 + 校验”；重启的 800ms 节奏与 userStopGeneration 判定
        // 留在调用方（MainActivity.restartProxy），与搬运前一致。
        File(cfg.homeDir, "config.yaml").writeText(cfg.rawYaml, Charsets.UTF_8)
    }

    override fun validate(cfg: CoreConfig) {
        val r = ConfigCompat.check(cfg.rawYaml)
        if (r.parseError != null) {
            throw CoreException(CoreException.INVALID_CONFIG, r.parseError)
        }
    }

    override fun selectNode(name: String): Boolean {
        if (name.isBlank()) return false
        // 只认 PROXY 组（不断流切换只改这个组的选择），与搬运前一致。
        return SeamlessSwitch.trySwitch(name, controllerPort, 3000)
    }

    override fun setMode(mode: CoreMode) {
        // 安卓改模式要重启：只记下模式，下次 ApplyConfig 时 ConfigGen 按新
        // 模式生成 YAML。HotSetMode:false，调用方不要以为热生效了。
        lastMode = mode
        onModeChanged?.invoke(mode)
    }

    override fun testDelay(nodeName: String, testUrl: String, timeoutMs: Int): CoreDelayResult {
        val r = testDelayDetailed(nodeName, testUrl, timeoutMs)
        return CoreDelayResult(
            ms = r.ms,
            method = CoreDelayMethod.CONNECT,
            reason = if (r.ok()) "" else DelayTester.reasonText(r.reason),
            extra = r.extra,
            retried = r.retried
        )
    }

    override fun nodeEndpoint(nodeName: String): Triple<String, Int, String>? {
        val n = cachedNodes.firstOrNull { it.name == nodeName } ?: return null
        if (n.server.isEmpty() || n.port < 1 || n.port > 65535) return null
        return Triple(n.server, n.port, n.type)
    }

    override fun traffic(): CoreTrafficSnapshot {
        if (!port.isLoaded()) {
            throw CoreException(CoreException.NOT_RUNNING, "核心没在跑")
        }
        // 累计取 Total，速率取 Now 的 1 秒窗口值（G-6，两者不要混用）。
        val total = parseTrafficJson(totalTrafficJson())
        val now = parseTrafficJson(trafficJson())
        return CoreTrafficSnapshot(
            upTotal = total.first,
            downTotal = total.second,
            upSpeed = now.first,
            downSpeed = now.second,
            atMs = System.currentTimeMillis()
        )
    }

    override fun connections(): List<CoreConnection> {
        if (!port.isLoaded()) {
            throw CoreException(CoreException.NOT_RUNNING, "核心没在跑")
        }
        val body = connectionsSnapshotJson()
        val parsed = ConnectionsClient.parseSnapshot(body)
        // parseSnapshot 只保留了出口节点（chains 最后一个）；全链从同一份
        // JSON 里再取一次（CoreConnection.chains 用）。
        val chainsById = HashMap<String, List<String>>()
        try {
            val root = Json.obj(Json.parse(body))
            val arr = if (root == null) null else Json.arr(root["connections"])
            if (arr != null) {
                for (o in arr) {
                    val c = Json.obj(o) ?: continue
                    val id = Json.str(c, "id", "")
                    val chains = Json.arr(c["chains"])
                    chainsById[id] = chains?.mapNotNull { it as? String } ?: emptyList()
                }
            }
        } catch (ignored: Exception) {
        }
        return parsed.map { c ->
            CoreConnection(
                id = c.id,
                host = c.host,
                rule = c.rule,
                chains = chainsById[c.id] ?: listOf(c.node),
                node = c.node,
                upload = c.upload,
                download = c.download,
                upSpeed = 0,
                downSpeed = 0,
                startedAtMs = c.startMs
            )
        }
    }

    override fun logs(n: Int, level: String): List<CoreLogEvent> {
        // G-7 已接线：见本文件顶部注释（事件格式按上游 v0.3.23 源码核实）。
        // 未加载时报 VERIFY_FAILED；流未通/暂无事件时返回空列表，不抛错。
        if (!port.isLoaded()) {
            throw CoreException(CoreException.VERIFY_FAILED, "核心未加载，日志不可用")
        }
        ensureLogStream()
        val minRank = levelRank(level)
        val snapshot: List<CoreLogEvent>
        synchronized(logLock) {
            snapshot = logBuffer.filter { levelRank(it.level) >= minRank }
        }
        return if (n > 0 && snapshot.size > n) snapshot.takeLast(n) else snapshot
    }

    override fun verify() {
        try {
            port.assertReady()
        } catch (e: Exception) {
            throw CoreException(
                CoreException.VERIFY_FAILED,
                "核心未加载：" + (e.message ?: e.toString())
            )
        }
    }

    // ---- 搬运过来的原始调用（行为不变，供 MiniVpnService / MainActivity /
    // BentoActivity / DelayTester / CoreRpc 直接用） ----

    /**
     * 核心验真 + 选加载目录（从 `MiniVpnService.doStart` 原样搬过来）：
     * 有已验真的更新版就优先用它，否则用内置版；内置版对不上拒绝启动。
     * 返回实际用的加载目录。
     */
    @JvmStatic
    fun resolveLoadDir(
        filesDir: File,
        nativeLibraryDir: File,
        readBuiltinExpected: () -> String?
    ): String {
        var loadDir = nativeLibraryDir.absolutePath
        val updateDir = CoreUpdate.installedDir(filesDir)
        if (updateDir != null) {
            val ver = CoreUpdate.readVersion(updateDir)
            if (ver != null &&
                CoreUpdate.verifyInstalled(updateDir, ver.clashSha, ver.jniSha)
            ) {
                loadDir = updateDir.absolutePath
            } else {
                CoreUpdate.clearInstalled(filesDir)
            }
        }
        if (loadDir == nativeLibraryDir.absolutePath) {
            val soFile = File(nativeLibraryDir, "libclash.so")
            val expected: String?
            try {
                expected = readBuiltinExpected()
            } catch (e: Exception) {
                throw Exception("核心校验文件缺失，已阻止启动")
            }
            if (!CoreVerify.verify(soFile, expected)) {
                throw Exception("核心文件校验失败（可能被篡改），已阻止启动")
            }
        }
        return loadDir
    }

    /**
     * 加载核心：`Clash.load()` + `assertReady()` 前置检查 + bridgeABI 校验。
     * 与搬运前一致：`load()` 失败时 `bridgeABI()` 抛 `IllegalStateException`
     *（含 initFailure 原因），由调用方按启动失败处理。
     */
    @JvmStatic
    fun load(loadDir: String) {
        port.load(loadDir)
        // G-6：assertReady 只查 loaded 标志，可安全放在 load 后做前置检查。
        port.assertReady()
        if (port.bridgeAbi() != CoreUpdate.EXPECTED_BRIDGE_ABI) {
            throw Exception("核心版本不匹配")
        }
    }

    /** quickSetup 的 initJson（home-dir / SDK 版本 / Go 堆封顶 256MB，原样）。 */
    @JvmStatic
    fun buildInitJson(homeDir: String, sdkInt: Int): String {
        return "{\"home-dir\": " + ConfigGen.jsonQuote(homeDir) +
            ", \"version\": " + sdkInt +
            ", \"memory-limit-mb\": 256}"
    }

    /**
     * 加载配置（quickSetup，15 秒超时；回调字符串非空即配置失败）。
     * 与 `MiniVpnService.doStart` 原来的逻辑一致。
     */
    @JvmStatic
    fun quickSetup(initJson: String, setupJson: String, timeoutMs: Long = QUICK_SETUP_TIMEOUT_MS) {
        val latch = CountDownLatch(1)
        val result = arrayOfNulls<String>(1)
        port.quickSetup(initJson, setupJson) { r ->
            result[0] = r
            latch.countDown()
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw Exception("核心初始化超时")
        }
        if (!result[0].isNullOrEmpty()) {
            throw Exception("核心配置失败：" + result[0])
        }
    }

    /**
     * 启动 TUN（gvisor / system 由调用方按顺序试；返回 null 表示已跑起来，
     * 否则是失败原因）。fd 所有权交核心：失败时核心关 fd，成功时 stopTun 关。
     */
    @JvmStatic
    fun startTun(
        fd: Int, tunBridge: TunInterface, device: String, stack: String,
        address: String, dns: String, mtu: Int
    ): String? {
        return port.startTun(fd, tunBridge, device, stack, address, dns, mtu)
    }

    /** 停 TUN（只调一次的 guard 与 1.2 秒上限留在 MiniVpnService）。 */
    @JvmStatic
    fun stopTun() {
        if (!port.isLoaded()) return
        port.stopTun()
    }

    /** 核心是否已加载（`Clash.isLoaded()` 原样）。 */
    @JvmStatic
    fun isLoaded(): Boolean = port.isLoaded()

    /**
     * `getTraffic()` 原样（Now：最近 1 秒窗口内的字节数，供速率采样用）。
     * 未加载时抛异常（`assertReady`），与搬运前 `Clash.getTraffic()` 一致。
     */
    @JvmStatic
    fun trafficJson(): String = port.getTraffic()

    /**
     * `getTotalTraffic()` 原样（Total：自启动以来的累计字节，供日统计用）。
     */
    @JvmStatic
    fun totalTrafficJson(): String = port.getTotalTraffic()

    /** 解析 `{"up":…,"down":…}`，取不到按 0 算（与调用方原来的 optLong 一致）。 */
    @JvmStatic
    fun parseTrafficJson(json: String?): Pair<Long, Long> {
        if (json.isNullOrEmpty()) return Pair(0L, 0L)
        return try {
            // 不用 org.json.JSONObject：它在 android.jar 里是桩（JVM 上抛
            // "Stub!"），单测跑不过；App 自带的 Json 解析器是纯 Kotlin。
            val o = Json.obj(Json.parse(json)) ?: return Pair(0L, 0L)
            Pair(Json.num(o, "up", 0), Json.num(o, "down", 0))
        } catch (e: Exception) {
            Pair(0L, 0L)
        }
    }

    /**
     * CONNECT 测速（从 `DelayTester.testDelayDetailed` 原样搬过来）：
     * 失败分三环——先探控制器通不通，再调 /delay；节点侧失败（408）时
     * 直连一次测速地址，分清是节点拉不到还是地址本身不通。
     * TCP / ICMP / 自动编排不动，仍在 `DelayTester` 里。
     */
    @JvmStatic
    fun testDelayDetailed(
        proxyName: String, testUrl: String, timeoutMs: Int
    ): DelayTester.DelayResult {
        if (!DelayTester.isControllerReachable(
                controllerPort, DelayTester.CONTROLLER_PROBE_TIMEOUT_MS
            )
        ) {
            return DelayTester.DelayResult(
                -1, DelayTester.Method.HTTP, DelayTester.FailReason.CONTROLLER_UNREACHABLE
            )
        }
        var conn: HttpURLConnection? = null
        try {
            val url = URL(DelayTester.delayUrl(proxyName, testUrl, timeoutMs, controllerPort))
            conn = url.openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs + 2000
            conn.readTimeout = timeoutMs + 2000
            conn.requestMethod = "GET"
            val code = conn.responseCode
            if (code == 200) {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                val ms = DelayTester.parseDelayJson(body)
                return if (ms >= 0) {
                    DelayTester.DelayResult(ms, DelayTester.Method.HTTP, DelayTester.FailReason.NONE)
                } else {
                    DelayTester.DelayResult(
                        -1, DelayTester.Method.HTTP, DelayTester.FailReason.UNKNOWN
                    )
                }
            }
            if (code == 408) {
                return if (DelayTester.checkTestUrlDirect(
                        testUrl, DelayTester.DIRECT_CHECK_TIMEOUT_MS
                    )
                ) {
                    DelayTester.DelayResult(
                        -1, DelayTester.Method.HTTP, DelayTester.FailReason.NODE_TIMEOUT
                    )
                } else {
                    DelayTester.DelayResult(
                        -1, DelayTester.Method.HTTP, DelayTester.FailReason.NODE_TIMEOUT,
                        "；直连测速地址也不通"
                    )
                }
            }
            return DelayTester.DelayResult(-1, DelayTester.Method.HTTP, DelayTester.FailReason.UNKNOWN)
        } catch (e: java.net.SocketTimeoutException) {
            return DelayTester.DelayResult(
                -1, DelayTester.Method.HTTP, DelayTester.FailReason.NODE_TIMEOUT
            )
        } catch (e: java.net.ConnectException) {
            return DelayTester.DelayResult(
                -1, DelayTester.Method.HTTP, DelayTester.FailReason.CONTROLLER_UNREACHABLE
            )
        } catch (ignored: Exception) {
            return DelayTester.DelayResult(-1, DelayTester.Method.HTTP, DelayTester.FailReason.UNKNOWN)
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 拉一次核心 `/connections` 快照的原始 JSON（G-11：端口走
     * `controllerPort`，不再硬编码 9090；超时与原来一致，各 3 秒）。
     * 非 200 抛异常，调用方（`fetchNodeTrafficSnapshot`）按原来那样跳过。
     */
    @JvmStatic
    fun connectionsSnapshotJson(): String {
        val url = URL("http://127.0.0.1:" + controllerPort + "/connections")
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        conn.requestMethod = "GET"
        try {
            if (conn.responseCode != 200) {
                throw Exception("控制器没响应（HTTP " + conn.responseCode + "）")
            }
            return conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            conn.disconnect()
        }
    }

    // ---- G-6 透传方法（已暴露、App 内无调用方，不接线） ----

    /**
     * `Clash.invokeAction` 透传：data 是 `{"id","method","data"}` JSON，
     * 方法字符串见上游 `constant.go`（如 `resetTraffic` / `startLog` /
     * `stopLog` / `getTraffic` / `changeProxy` / `testDelay`）。
     * 目前 App 内没有任何调用方。
     */
    @JvmStatic
    fun invokeAction(actionJson: String, onResult: (String?) -> Unit) {
        port.invokeAction(actionJson, onResult)
    }

    /**
     * `Clash.setEventListener` 透传：接核心事件流（`Message{Type:"log"}` 等）。
     * 传 null 清掉监听。调用方：`logs()` 的日志流（G-7，见本文件顶部注释）。
     */
    @JvmStatic
    fun setEventListener(onEvent: ((String?) -> Unit)?) {
        port.setEventListener(onEvent)
    }

    /** `Clash.suspended` 透传：true 挂起隧道（`tunnel.OnSuspend()`），false 恢复。 */
    @JvmStatic
    fun setSuspended(suspended: Boolean) {
        port.suspended(suspended)
    }

    /** `Clash.forceGC` 透传：强制一次 Go GC。 */
    @JvmStatic
    fun forceGC() {
        port.forceGC()
    }

    /**
     * `Clash.updateDNS` 透传：servers 是逗号分隔的 DNS 列表
     *（上游异步执行 `UpdateSystemDNS + FlushCacheWithDefaultResolver`）。
     */
    @JvmStatic
    fun updateDNS(serversCsv: String) {
        port.updateDNS(serversCsv)
    }

    /**
     * 流量计数清零（上游 `main.handleResetTraffic` → `ResetStatistic()`，
     * 只经 `invokeAction({"method":"resetTraffic"})` 触发）。
     * 只暴露、不接线、不调用：它存在，但 App 从未用过，别把它当已用 API。
     */
    @JvmStatic
    fun resetTraffic() {
        val action = "{\"id\":\"reset-traffic\",\"method\":\"resetTraffic\"}"
        port.invokeAction(action) { }
    }
}
