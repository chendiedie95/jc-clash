package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.jcclash.core.CoreConfig
import com.jcclash.core.CoreFactory
import com.jcclash.core.CoreMode
import com.jcclash.core.CoreNode
import com.jcclash.core.CoreState
import com.jcclash.core.MihomoCore
import io.github.oviron.libmihomo.TunInterface
import java.io.File
import org.json.JSONObject

/**
 * VpnService + mihomo 核心 TUN。
 *
 * 流程：MihomoCore.start()（验真 → load → quickSetup(config.yaml
 * + selected-map)）-> VpnService.Builder.establish() 取 fd
 * -> MihomoCore.startTun(fd, …, stack=system, address=172.19.0.1/30,
 *    dns=172.19.0.2, mtu=1400)。停止时 MihomoCore.stopTun()。
 * 由 MiniVpnService.java 迁移而来：类名、包名、行为不变。
 * 2b 步骤②：核心调用全走 MihomoCore（Core 接口的 mihomo 实现），
 * 本类不再直调 Clash；TUN 接线、状态机、速度线程语义不变。
 */
class MiniVpnService : VpnService() {

    companion object {
        const val ACTION_STATE = "com.jcclash.STATE"

        /** 显式停代理的 Intent action：点关先走这条（显式停 TUN + 写 running=false），再 stopService 兜底。 */
        const val ACTION_STOP = "com.jcclash.ACTION_STOP_PROXY"

        @JvmField
        @Volatile
        var running: Boolean = false

        @JvmField
        @Volatile
        var lastError: String? = null

        /**
         * 本次启动实际用的 TUN 栈（"gvisor" / "system"），诊断页显示用；
         * 启动失败或还没建 TUN 时为 null。
         */
        @JvmField
        @Volatile
        var tunStackUsed: String? = null

        /**
         * VpnService.protect(fd) 失败累计次数：AAR 的 TunInterface.protect
         * 返回 void、没有错误通道，只能计数 + 记日志。protect 失败会让
         * 核心出站连接进 TUN 形成环路、CPU 打满，是整机卡死/重启的元凶。
         */
        @JvmField
        @Volatile
        var protectFailCount: Int = 0

        /**
         * protect 连续失败达到这个次数就自动停代理（防环路烧机）：
         * protect 失败 = 核心出站连接没绕过 VPN，进 TUN 后又回到核心，
         * 形成环路、CPU 打满、内存暴涨，手机会卡死甚至热重启。
         * 之前只计数不处理，环路能一直跑到手机重启；现在到阈值就
         * 主动停 TUN、停核心，并把原因写进 lastError 让界面显示。
         * 阈值 10 次：偶发一两次失败（系统忙）不误杀，持续失败才停。
         */
        const val PROTECT_FAIL_LIMIT = 10

        @JvmField
        @Volatile
        var currentNode: String? = null

        /**
         * 本次启动自研核不稳、自动回落到默认核心时的说明（null = 没回落）。
         * MainActivity 读它显示在状态行/诊断页，让用户知道现在跑的是
         * 回落后的默认核心、而不是自研核。每次启动开始时清掉。
         */
        @JvmField
        @Volatile
        var coreFallbackNote: String? = null

        /**
         * 开/关状态机（v2.3 修“能开不能关”）：doStart 线程凭 Token 跑，
         * 点关作废旧 Token，过期线程写不回 running=true；延迟重起用
         * userStopGeneration 判断用户有没有在窗口内点关。
         */
        @JvmField
        val lifecycle = ProxyLifecycle()

        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "jc_clash"
    }

    private var worker: Thread? = null

    /** v2.3.4：代理模式（不建 TUN，只起核心 + 本机 7890 端口）。 */
    private var proxyMode = false

    /** v2.3.4：TUN 是不是真的建起来了（代理模式下没建，停时不用调 stopTun）。 */
    private var tunActive = false

    /** v2.3.4：通知栏实时速度采样线程。 */
    private var speedThread: Thread? = null
    @Volatile
    private var speedStop = false
    private val speedMeter = SpeedMeter()

    /** v2.3.4：MCP 服务（默认关闭，只监听本机）。 */
    private var mcpServer: McpServer? = null

    /** 停 TUN 只做一次的 guard：onDestroy 与过期启动线程的收尾可能同时调 stopTun。 */
    private val tunStopGuard = java.util.concurrent.atomic.AtomicBoolean(false)

    /** protect 失败到阈值时只触发一次自动停：native 线程可能连续调 protect，防重复抛停。 */
    private val protectStopPosted = java.util.concurrent.atomic.AtomicBoolean(false)

    // TunInterface 不能直接由本类实现：VpnService.protect(int) 返回 boolean，
    // 而 TunInterface.protect(int) 返回 void，签名冲突。用一个桥接对象转发。
    private val tunBridge = object : TunInterface {
        override fun protect(fd: Int) {
            // protect 失败没有错误通道：只计数 + 记日志，供诊断页看。
            // 失败意味着这条出站连接可能进 TUN 形成环路。
            if (!this@MiniVpnService.protect(fd)) {
                protectFailCount++
                Log.w("JCGo", "VpnService.protect($fd) failed (count=$protectFailCount)")
                // 防环路烧机：protect 持续失败 = 核心出站一直在进 TUN
                // 绕圈，CPU 打满、手机会卡死甚至热重启。之前只计数不处理，
                // 环路能一直跑到手机重启；现在到阈值就主动停代理。
                // 注意：protect 是 Go 核心在 native 线程里调的，不能直接
                // 在这里调 stopNow()（会堵 native 线程），抛到主线程去停。
                if (protectFailCount >= PROTECT_FAIL_LIMIT &&
                    protectStopPosted.compareAndSet(false, true)
                ) {
                    lastError = "代理保护失败（出站连接无法绕过 VPN，已自动停止以保护手机；请切换节点或重启代理再试）"
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        stopNow()
                    }
                }
            }
        }

        override fun resolverProcess(
            protocol: Int,
            source: String,
            target: String,
            uid: Int
        ): String {
            // 不做按应用分流，返回空即可
            return ""
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // 2b 步骤②：MihomoCore 的运行环境与状态来源（Core 接口的接线）。
        MihomoCore.bindEnvironment(File(applicationInfo.nativeLibraryDir)) {
            CoreVerify.readExpected(assets.open("core-sha256.txt"))
        }
        MihomoCore.bindStateProvider {
            when (lifecycle.state) {
                ProxyLifecycle.State.IDLE -> CoreState.IDLE
                ProxyLifecycle.State.STARTING -> CoreState.STARTING
                ProxyLifecycle.State.RUNNING -> CoreState.RUNNING
                ProxyLifecycle.State.STOPPING -> CoreState.STOPPING
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 显式停：点关先走这条——作废启动线程、显式停 TUN、写 running=false，
        // 再 stopSelf；不只靠 stopService → onDestroy。
        if (intent?.action == ACTION_STOP) {
            stopNow()
            return START_NOT_STICKY
        }
        // 已在启动/在跑时不再另起线程（旧 bug：只认 running，启动中途
        // 再点“开”会另起一个 doStart 线程，两个线程抢着写状态）。
        val token = lifecycle.requestStart() ?: return START_STICKY
        // 新一次启动：protect 失败计数清零（上一轮的失败不带到这一轮，
        // 否则刚启动就可能因旧计数直接触发自动停）。
        protectFailCount = 0
        protectStopPosted.set(false)
        if (intent != null) {
            currentNode = intent.getStringExtra("node")
            // v2.3.4：代理模式（MainActivity 按 prefs 里的 proxy_mode 传）
            proxyMode = intent.getBooleanExtra("proxy_mode", false)
        }
        startForeground(NOTIF_ID, buildNotification("正在启动…"))
        val w = Thread { doStart(token) }
        worker = w
        w.start()
        // v2.3.4：MCP 服务（开了才起；端口被占就静默失败，不影响代理）
        startMcpIfEnabled()
        return START_STICKY
    }

    /**
     * 显式停代理（点关的第一步）：作废启动凭证 → 先把 running 写 false
     * （界面立刻能变“已关闭”）→ 停 TUN（有 1.2 秒上限，native 卡住也
     * 不堵死）→ 停服务。stopService 是第二道兜底，调用方会再调一次。
     */
    private fun stopNow() {
        lifecycle.requestStop()
        running = false
        stopSpeedThread()
        worker?.interrupt()
        stopTunBounded()
        // 组合在跑时把引擎也停掉（TUN 已由上面停掉，这里只停引擎，
        // 不走 combo.stop()，避免 stopTun 调两次）；下次启动工厂重选。
        CoreFactory.stopActiveEngine()
        CoreFactory.setActive(MihomoCore)
        sendState()
        stopSelf()
    }

    /**
     * 停 TUN（带上限）：native 调用万一卡住，最多等 1.2 秒就继续走，
     * 不把 onDestroy / 主线程堵死；超时的那次调用由 daemon 线程自己跑完。
     * 同一实例里只真正调一次（onDestroy 与过期启动线程的收尾可能撞上）。
     */
    private fun stopTunBounded() {
        if (!MihomoCore.isLoaded()) return
        if (!tunActive) return
        if (!tunStopGuard.compareAndSet(false, true)) return
        val t = Thread {
            try {
                MihomoCore.stopTun()
            } catch (ignored: Exception) {
            }
        }
        t.isDaemon = true
        t.start()
        try {
            t.join(1200)
        } catch (ignored: InterruptedException) {
        }
    }

    /**
     * 建一条 TUN 通道，返回 detach 出来的 fd（int）。
     * 每次调用都重新 establish：startTUN 失败时 Go 侧会关掉 fd，
     * 回落重试不能复用旧 fd，必须重新拿。
     */
    private fun establishTunFd(): Int {
        val prefs: SharedPreferences = getSharedPreferences("jc_clash", MODE_PRIVATE)
        val b = Builder()
        b.addAddress("172.19.0.1", 30)
        b.addRoute("0.0.0.0", 0)
        b.addDnsServer("172.19.0.2")
        b.setMtu(1400)
        b.setSession("JCGo")
        b.setBlocking(false)
        // 按应用分流：用户在“更多”里选的 App 不走代理（直接联网）。
        // 某个包名加不上（已卸载等）就跳过，不影响整体启动。
        val excluded = prefs.getStringSet("excluded_apps", null)
        if (excluded != null) {
            for (pkg in excluded) {
                try {
                    b.addDisallowedApplication(pkg)
                } catch (ignored: Exception) {
                }
            }
        }
        val pfd: ParcelFileDescriptor? = b.establish()
        if (pfd == null) throw Exception("VPN 权限未授予")
        return pfd.detachFd()
    }

    private fun doStart(token: ProxyLifecycle.Token) {
        var tunStarted = false
        try {
            // 核心启动走工厂选出来的核心（2b 第 5 步，CoreFactory 一处）：
            // 自研核模式 + 当前节点适用时起组合适配器（先起 jc-core 引擎、
            // 再把 config.yaml 里选中节点换成 socks5 条目、最后起前端），
            // 否则起 MihomoCore；配置文件检查、节点非空、15 秒超时、
            // 配置失败的错误文案都在适配器里，与搬运前一致。
            // 2b 步骤②：TUN 仍由下面建，ProxyLifecycle 的凭证检查不变。
            val prefs: SharedPreferences = getSharedPreferences("jc_clash", MODE_PRIVATE)
            val node = currentNode ?: prefs.getString("selected_node", "")
            val nodes = try {
                SubStore.loadProxies(prefs, filesDir).mapNotNull { CoreNode.fromMap(it) }
            } catch (e: Exception) {
                emptyList()
            }
            val core = CoreFactory.create(
                prefs.getString(CoreChoice.PREF_CORE_CHOICE, null),
                node, nodes
            )
            CoreFactory.setActive(core)
            coreFallbackNote = null
            // 自研核不稳自动回落：默认是自研核，启动失败（引擎起不来、
            // SOCKS5 入口没起来、配置重写失败等）时不直接判死刑，改用
            // 默认核心 mihomo 再试一次，代理不断；只在自研核模式下回落，
            // 默认核心本身失败就按原路报错。回落原因记到 coreFallbackNote，
            // 界面/诊断页显示，让用户知道现在跑的是回落后的默认核心。
            var activeCore = core
            try {
                activeCore.start(
                    CoreConfig(
                        nodes = nodes,
                        selectedNode = node ?: "",
                        mode = CoreMode.fromString(prefs.getString("mode", null)),
                        homeDir = filesDir.absolutePath,
                        sdkInt = Build.VERSION.SDK_INT
                    )
                )
            } catch (e: Exception) {
                if (core is com.jcclash.core.JcCoreCombo) {
                    Log.w("JCGo", "自研核启动失败，回落到默认核心：" + e.message)
                    coreFallbackNote = "自研核启动失败，已自动切换到默认核心（" +
                        (e.message ?: "未知原因") + "）"
                    CoreFactory.stopActiveEngine()
                    activeCore = MihomoCore
                    CoreFactory.setActive(activeCore)
                    activeCore.start(
                        CoreConfig(
                            nodes = nodes,
                            selectedNode = node ?: "",
                            mode = CoreMode.fromString(prefs.getString("mode", null)),
                            homeDir = filesDir.absolutePath,
                            sdkInt = Build.VERSION.SDK_INT
                        )
                    )
                } else {
                    throw e
                }
            }
            // core 初始化是 15 秒等待，点关最可能发生在这里：醒来先查
            // 凭证，过期直接返回，不再建 TUN。
            if (!lifecycle.isCurrent(token)) return

            // TUN 栈：v2.3.2 起先试 gvisor，失败再回落 system。
            // system 栈走内核 TUN/NAT 路径，内核低于 5.10 的机器
            // （如荣耀 V20 麒麟 980，内核 4.9）上不可靠，sing-box 系
            // 客户端在这种内核上会自动回落 gvisor；gvisor 是用户空间
            // TCP/IP 栈，兼容性最好（代价是 CPU 稍高）。
            // 注意：startTUN 失败时 Go 侧会关掉 fd，所以每次尝试都要
            // 重新 establish 拿新 fd，不能复用旧 fd。
            // v2.3.4：代理模式不建 TUN（只起核心，本机 7890 端口接活）。
            tunStackUsed = null
            var lastTunErr: String? = null
            if (proxyMode) {
                tunStarted = true
                tunStackUsed = "proxy"
            } else {
            for (stack in arrayOf("gvisor", "system")) {
                if (!lifecycle.isCurrent(token)) return
                val fd = establishTunFd()
                val tunErr = MihomoCore.startTun(
                    fd, tunBridge, "JCGo", stack,
                    "172.19.0.1/30", "172.19.0.2", 1400
                )
                if (tunErr.isNullOrEmpty()) {
                    tunStarted = true
                    tunActive = true
                    tunStackUsed = stack
                    break
                }
                lastTunErr = tunErr
                Log.w("JCGo", "TUN stack $stack failed: $tunErr")
            }
            }
            if (!tunStarted) {
                throw Exception("TUN 启动失败：" + (lastTunErr ?: "未知错误"))
            }
            // 建完 TUN 再查一次：点关可能就发生在这一步里，过期了就地
            // 把刚建的 TUN 停掉再返回，绝不写 running = true。
            if (!lifecycle.isCurrent(token)) {
                stopTunBounded()
                return
            }

            // 最后一道门：只有当前凭证能翻成 RUNNING。点关后跑到这里的
            // 过期线程返回 false，TUN 刚建好就地停掉，running 保持 false。
            if (!lifecycle.finishStart(token)) {
                if (tunStarted) stopTunBounded()
                return
            }
            running = true
            lastError = null
            updateNotification(
                "运行中 · " + node + if (proxyMode) "（代理模式 7890 端口）" else ""
            )
            sendState()
            // v2.3.4：通知栏实时速度（每 2 秒采样核心累计流量，上下行分开显示）
            startSpeedThread(node)
        } catch (e: Exception) {
            // 过期线程的失败不许碰新一代服务：不写 lastError、不 stopSelf
            //（会把刚重开的新服务杀掉）；服务已经在停/停了，直接返回。
            if (!lifecycle.isCurrent(token)) {
                if (tunStarted) stopTunBounded()
                return
            }
            // 本代启动失败：组合的引擎可能已起来（前端起不来时组合自己
            // 已收尾；TUN 失败时在这里停），别留一个没人管的监听；
            // 过期线程不走这里（新一代服务还用着同一个引擎）。
            CoreFactory.stopActiveEngine()
            CoreFactory.setActive(MihomoCore)
            lastError = e.message ?: e.toString()
            sendState()
            stopSelf()
        }
    }

    override fun onDestroy() {
        // 先作废启动凭证 + 写 running = false（在停 TUN 之前，界面立刻能翻），
        // 再停 TUN（带 1.2 秒上限，native 卡住也不堵死 onDestroy）。
        lifecycle.requestStop()
        running = false
        stopSpeedThread()
        stopMcp()
        worker?.interrupt()
        stopTunBounded()
        CoreFactory.stopActiveEngine()
        CoreFactory.setActive(MihomoCore)
        stopForeground(true)
        lifecycle.finishStop()
        sendState()
        super.onDestroy()
    }

    override fun onRevoke() {
        lifecycle.requestStop()
        running = false
        worker?.interrupt()
        stopTunBounded()
        CoreFactory.stopActiveEngine()
        CoreFactory.setActive(MihomoCore)
        sendState()
        stopSelf()
    }

    // ---- v2.3.4：通知栏实时速度 + MCP 服务 ----

    /** 通知栏实时速度：每 2 秒采一次核心累计流量，算速率刷新通知。 */
    private fun startSpeedThread(node: String?) {
        speedStop = false
        speedMeter.reset()
        val t = Thread {
            while (!speedStop && running) {
                try {
                    val o = JSONObject(MihomoCore.trafficJson())
                    val rates = speedMeter.sample(
                        o.optLong("up"), o.optLong("down"),
                        System.currentTimeMillis()
                    )
                    updateNotification(
                        rates.displayText() + " · " + (node ?: "") +
                            if (proxyMode) "（代理模式）" else ""
                    )
                } catch (ignored: Exception) {
                }
                try {
                    Thread.sleep(2000)
                } catch (ignored: InterruptedException) {
                    break
                }
            }
        }
        t.isDaemon = true
        speedThread = t
        t.start()
    }

    private fun stopSpeedThread() {
        speedStop = true
        speedThread?.interrupt()
        speedThread = null
    }

    /** MCP 服务：开了就在本机 127.0.0.1 上监听（默认关闭）。 */
    private fun startMcpIfEnabled() {
        try {
            val prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
            if (!prefs.getBoolean(McpServer.PREF_ENABLED, false)) return
            if (mcpServer?.isRunning == true) return
            val port = McpServer.clampPort(
                prefs.getInt(McpServer.PREF_PORT, McpServer.DEFAULT_PORT)
            )
            val server = McpServer(port, object : McpServer.Provider {
                override fun statusJson(): String {
                    return "{\"running\":" + running +
                        ",\"node\":" + ConfigGen.jsonQuote(currentNode) +
                        ",\"mode\":" + ConfigGen.jsonQuote(
                            if (proxyMode) "proxy" else "tun"
                        ) + "}"
                }

                override fun nodesJson(): String {
                    return try {
                        val prefs2 = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                        val names = SubParser.names(
                            SubStore.loadProxies(prefs2, filesDir)
                        )
                        "[" + names.joinToString(",") { ConfigGen.jsonQuote(it) } + "]"
                    } catch (e: Exception) {
                        "[]"
                    }
                }

                override fun diagnosisJson(): String {
                    return ConfigGen.jsonQuote(
                        "代理" + (if (running) "运行中" else "未开启") +
                            "，当前节点：" + (currentNode ?: "未选")
                    )
                }

                override fun connectionsJson(): String {
                    return "[]"
                }

                override fun switchNode(name: String): Boolean {
                    val prefs2 = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                    prefs2.edit().putString("selected_node", name).apply()
                    currentNode = name
                    return if (running) SeamlessSwitch.trySwitch(name) else true
                }
            })
            if (server.start()) mcpServer = server
        } catch (ignored: Exception) {
        }
    }

    private fun stopMcp() {
        try {
            mcpServer?.stop()
        } catch (ignored: Exception) {
        }
        mcpServer = null
    }

    // ---- 通知与状态广播 ----

    private fun createChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID, "代理状态", NotificationManager.IMPORTANCE_LOW
        )
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val i = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 通知栏常驻开关：点一下开/关代理
        val togglePi = PendingIntent.getBroadcast(
            this, 0,
            Intent(this, ProxyToggleReceiver::class.java)
                .setAction(ProxyToggleReceiver.ACTION_TOGGLE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 通知栏快捷换节点：点一下弹节点列表通知，选一行直接切过去
        val switchPi = PendingIntent.getBroadcast(
            this, 1,
            Intent(this, NodeSwitchReceiver::class.java)
                .setAction(NodeSwitchReceiver.ACTION_SHOW_LIST),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 通知栏快捷切模式：规则 → 全局 → 直连循环切一次，不用进 App
        val modePi = PendingIntent.getBroadcast(
            this, 2,
            Intent(this, ModeSwitchReceiver::class.java)
                .setAction(ModeSwitchReceiver.ACTION_CYCLE_MODE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val nb: Notification.Builder = Notification.Builder(this, CHANNEL_ID)
        return nb.setContentTitle("JCGo")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pi)
            .setOngoing(true)
            .addAction(
                if (running) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play,
                if (running) "停止" else "开启",
                togglePi
            )
            .addAction(
                android.R.drawable.ic_menu_sort_by_size,
                "换节点",
                switchPi
            )
            .addAction(
                android.R.drawable.ic_menu_preferences,
                "切模式",
                modePi
            )
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(text))
    }

    private fun sendState() {
        sendBroadcast(Intent(ACTION_STATE))
        // 桌面小部件的状态跟着代理走
        ProxyWidgetProvider.updateAll(this)
    }
}
