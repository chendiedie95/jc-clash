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
    /** Basic 鉴权用户名（仅 TrustTunnel 节点）。 */
    @JvmField val username: String = "",
    /** TrustTunnel client_random 派生鉴权 key（仅 TT 节点，hex 字符串；空 = 不派生）。 */
    @JvmField val clientRandomAuthKey: String = "",
    /** 加密方式（仅 SS / VMess 节点）。 */
    @JvmField val cipher: String = "",
    /** VMess alterId（仅 VMess 节点，自研核只认 0）。 */
    @JvmField val alterId: Int = 0,
    /** TUIC 拥塞控制（仅 TUIC 节点，自研核只认 cubic / new_reno）。 */
    @JvmField val congestionControl: String = "",
    /** TUIC UDP 中继模式（仅 TUIC 节点，自研核只认 native）。 */
    @JvmField val udpRelayMode: String = "",
    /** TUIC 0-RTT（仅 TUIC 节点）。 */
    @JvmField val zeroRTT: Boolean = false,
    /** 跳过证书校验（Trojan / VMess+TLS / TUIC / Hy2 / TT 自签测试用）。 */
    @JvmField val skipCertVerify: Boolean = false,
    /** Hy2 混淆类型（仅 Hy2 节点："" 或 "salamander"）。 */
    @JvmField val obfsType: String = "",
    /** Hy2 salamander 混淆密码（仅 Hy2 节点）。 */
    @JvmField val obfsPassword: String = "",
    /** Hy2 跳跃端口范围（仅 Hy2 节点，如 "20000-50000"；空 = 不跳跃）。 */
    @JvmField val hopPorts: String = "",
    /** Hy2 跳跃间隔秒数（仅 Hy2 节点；0 = 默认 60）。 */
    @JvmField val hopIntervalSeconds: Int = 0,
    /** Hy2 上行带宽上限（仅 Hy2 节点，字节/秒；0 = 不设置、服务端说了算）。 */
    @JvmField val upBandwidthBps: Long = 0,
    /** Hy2 下行带宽上限（仅 Hy2 节点，字节/秒；0 = 不设置）。 */
    @JvmField val downBandwidthBps: Long = 0,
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
            // SNI：订阅 map 里 Hy2 / TT 用 "sni"，其余协议用 "servername"。
            val serverName = map["servername"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: map["sni"]?.toString()?.trim() ?: ""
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
                serverName = serverName,
                fingerprint = map["fingerprint"]?.toString() ?: "",
                alpn = alpn,
                flow = map["flow"]?.toString()?.trim() ?: "",
                network = map["network"]?.toString()?.trim() ?: "",
                realityPublicKey = realityOpts?.get("public-key")?.toString() ?: "",
                realityShortId = realityOpts?.get("short-id")?.toString() ?: "",
                username = map["username"]?.toString() ?: "",
                clientRandomAuthKey = map["client-random-auth-key"]?.toString()?.trim()
                    ?: map["client_random_auth_key"]?.toString()?.trim() ?: "",
                cipher = map["cipher"]?.toString()?.trim() ?: "",
                alterId = toInt(map["alterId"]),
                congestionControl = map["congestion-controller"]?.toString()?.trim() ?: "",
                udpRelayMode = map["udp-relay-mode"]?.toString()?.trim() ?: "",
                zeroRTT = toBool(map["zero-rtt"]),
                skipCertVerify = toBool(map["skip-cert-verify"]),
                obfsType = map["obfs"]?.toString()?.trim() ?: "",
                obfsPassword = map["obfs-password"]?.toString() ?: "",
                hopPorts = map["ports"]?.toString()?.trim() ?: "",
                hopIntervalSeconds = parseHopInterval(map["hop-interval"]),
                upBandwidthBps = parseBandwidth(map["up"]),
                downBandwidthBps = parseBandwidth(map["down"]),
                raw = map
            )
        }

        /** map 值转 Int：数字直取，字符串解析，解析失败返回 0（缺字段）。 */
        private fun toInt(v: Any?): Int {
            return when (v) {
                is Number -> v.toInt()
                is String -> v.trim().toIntOrNull() ?: 0
                else -> 0
            }
        }

        /** map 值转 Boolean：布尔直取，字符串认 "true"/"1"。 */
        private fun toBool(v: Any?): Boolean {
            return when (v) {
                is Boolean -> v
                is String -> v.equals("true", ignoreCase = true) || v == "1"
                is Number -> v.toInt() != 0
                else -> false
            }
        }

        /** hop-interval 解析：数字是秒数，字符串认 "60s" / "60"，解析失败返回 0（默认 60）。 */
        private fun parseHopInterval(v: Any?): Int {
            return when (v) {
                is Number -> v.toInt()
                is String -> v.trim().removeSuffix("s").removeSuffix("S").toIntOrNull() ?: 0
                else -> 0
            }
        }

        /**
         * Hy2 up / down 带宽解析，返回字节/秒（与 Windows 端 parseBandwidth、
         * Go 侧 coreapi.Node.UpBandwidthBps / DownBandwidthBps 同一份语义）：
         * 数字直取（就是字节/秒）；字符串认 "100 Mbps" / "10 MB/s" /
         * "1.5 Gbps" / "1024"（裸数字 = 字节/秒）；解析失败返回 0（缺字段）。
         * 带 bps 后缀的按比特算（除以 8），不带 bps 的按字节算；
         * K/M/G/T 按 1000 进，Ki/Mi/Gi/Ti 按 1024 进；单位不区分大小写，
         * 所以 "MBps" 与 "Mbps" 无法区分、一律按比特算，要写字节就用 "MB/s"。
         * 负数原样返回，由 Go 侧 ValidateNode 拒掉（App 侧准入也判不适用）。
         */
        private fun parseBandwidth(v: Any?): Long {
            return when (v) {
                is Number -> v.toLong()
                is String -> parseBandwidthString(v.trim())
                else -> 0L
            }
        }

        private fun parseBandwidthString(s: String): Long {
            if (s.isEmpty()) return 0L
            var i = 0
            while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == '-' || s[i] == '+')) i++
            if (i == 0) return 0L
            val num = s.substring(0, i).toDoubleOrNull() ?: return 0L
            val unit = s.substring(i).trim().lowercase().removeSuffix("/s")
            var mult = 1.0
            var isBits = false
            when (unit) {
                "", "b" -> {}
                "kb" -> mult = 1e3
                "mb" -> mult = 1e6
                "gb" -> mult = 1e9
                "tb" -> mult = 1e12
                "kib" -> mult = 1024.0
                "mib" -> mult = 1024.0 * 1024
                "gib" -> mult = 1024.0 * 1024 * 1024
                "tib" -> mult = 1024.0 * 1024 * 1024 * 1024
                "bps", "bit", "bits" -> isBits = true
                "kbps", "kbit", "kbits" -> { mult = 1e3; isBits = true }
                "mbps", "mbit", "mbits" -> { mult = 1e6; isBits = true }
                "gbps", "gbit", "gbits" -> { mult = 1e9; isBits = true }
                "tbps", "tbit", "tbits" -> { mult = 1e12; isBits = true }
                else -> return 0L
            }
            var value = num * mult
            if (isBits) value /= 8.0
            if (value >= 9.22e18) return Long.MAX_VALUE
            return value.toLong()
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

/**
 * 自研核的准入判定（全协议，与 Go 侧 `config.ValidateNode` 同义，
 * 2026-12-26 从仅 VLESS 扩到 9 个协议；App 侧镜像只做字段级判定，
 * 边界情况（如跳跃范围格式、2022 PSK 长度）以 Go 侧校验为准，
 * JcCore 启动时还会再查一遍，不适用回 ErrNodeNotEligible）。
 */
fun isJcCoreEligible(n: CoreNode): Boolean {
    if (n.name.isEmpty() || n.server.isEmpty()) return false
    if (n.port < 1 || n.port > 65535) return false
    return when (n.type.lowercase()) {
        "vless" -> isVlessReality(n)
        "trojan" -> n.password.isNotEmpty() && n.tls &&
            (n.network.isEmpty() || n.network == "tcp")
        "ss", "shadowsocks" -> n.password.isNotEmpty() && isSupportedSsCipher(n.cipher)
        "vmess" -> n.uuid.isNotEmpty() && n.alterId == 0 &&
            (n.cipher.isEmpty() || n.cipher == "auto" || n.cipher == "aes-128-gcm" || n.cipher == "chacha20-poly1305") &&
            (n.network.isEmpty() || n.network == "tcp")
        "tuic" -> n.uuid.isNotEmpty() && n.password.isNotEmpty() &&
            (n.congestionControl.isEmpty() || n.congestionControl == "cubic" || n.congestionControl == "new_reno") &&
            (n.udpRelayMode.isEmpty() || n.udpRelayMode == "native")
        "anytls" -> n.password.isNotEmpty()
        "hysteria2" -> n.password.isNotEmpty() && isValidHy2Obfs(n) &&
            isValidHopPorts(n.hopPorts) &&
            (n.hopIntervalSeconds == 0 || n.hopIntervalSeconds >= 5) &&
            n.upBandwidthBps >= 0 && n.downBandwidthBps >= 0 &&
            (n.alpn.isEmpty() || n.alpn.any { it.trim() == "h3" })
        "trusttunnel" -> n.username.isNotEmpty() && n.password.isNotEmpty() &&
            n.serverName.isNotEmpty() &&
            (n.network.isEmpty() || n.network == "tcp" || n.network == "udp") &&
            (n.fingerprint.isEmpty() || n.fingerprint.lowercase() in setOf("chrome", "chrome133", "firefox", "safari")) &&
            (n.alpn.isEmpty() || n.alpn.any { it.trim() == "h2" || it.trim() == "h3" }) &&
            // 显式 h3 + client_random key 不适用（QUIC TLS 没有注入点；auto + key 允许）。
            !(n.clientRandomAuthKey.isNotEmpty() && n.alpn.any { it.trim() == "h3" } && n.alpn.none { it.trim() == "h2" })
        else -> false
    }
}

private fun isSupportedSsCipher(cipher: String): Boolean {
    return cipher in setOf(
        "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm"
    )
}

private fun isValidHy2Obfs(n: CoreNode): Boolean {
    val t = n.obfsType.trim().lowercase()
    if (t != "" && t != "salamander") return false
    if (t == "salamander" && (n.obfsPassword.isEmpty() || n.obfsPassword.length < 4)) return false
    if (t == "" && n.obfsPassword.isNotEmpty()) return false
    return true
}

/** 跳跃范围轻量校验：逗号分隔的单端口或 start-end 区间，端口须 1–65535；空 = 不跳跃。 */
private fun isValidHopPorts(hopPorts: String): Boolean {
    if (hopPorts.isBlank()) return true
    val s = hopPorts.trim()
    if (s == "all" || s == "*") return false
    for (part in s.split(",")) {
        val p = part.trim()
        if (p.isEmpty()) return false
        if (p.contains("-")) {
            val bounds = p.split("-")
            if (bounds.size != 2) return false
            val a = bounds[0].trim().toIntOrNull() ?: return false
            val b = bounds[1].trim().toIntOrNull() ?: return false
            if (a < 1 || a > 65535 || b < 1 || b > 65535) return false
        } else {
            val v = p.toIntOrNull() ?: return false
            if (v < 1 || v > 65535) return false
        }
    }
    return true
}

/**
 * 不适用时的一句话原因（与 Go 侧 `config.ExplainIneligible` 同义，
 * 先报最先不满足的一项；适用时返回 ""）。
 */
fun explainJcCoreIneligible(n: CoreNode): String {
    if (n.name.isEmpty() || n.server.isEmpty() || n.port < 1 || n.port > 65535) return "节点配置不完整"
    return when (n.type.lowercase()) {
        "vless" -> when {
            !n.tls -> "没有开 TLS"
            n.realityPublicKey.isBlank() -> "没有 Reality 公钥"
            n.realityShortId.isBlank() -> "没有 Reality short-id"
            n.flow.isNotEmpty() && n.flow != "xtls-r-vision" && n.flow != "xtls-rprx-vision" -> "不支持该 flow"
            n.network.isNotEmpty() && n.network != "tcp" -> "不支持该传输层"
            else -> ""
        }
        "trojan" -> when {
            n.password.isEmpty() -> "没有填密码"
            !n.tls -> "Trojan 必须开 TLS"
            n.network.isNotEmpty() && n.network != "tcp" -> "只支持 tcp"
            else -> ""
        }
        "ss", "shadowsocks" -> when {
            n.cipher.isEmpty() -> "没有填加密方式"
            n.password.isEmpty() -> "没有填密码"
            !isSupportedSsCipher(n.cipher) -> "节点配置不符合要求"
            else -> ""
        }
        "vmess" -> when {
            n.uuid.isEmpty() -> "没有填 UUID"
            !isJcCoreEligible(n) -> "节点配置不符合要求"
            else -> ""
        }
        "tuic" -> when {
            n.uuid.isEmpty() -> "没有填 UUID"
            n.password.isEmpty() -> "没有填密码"
            !isJcCoreEligible(n) -> "节点配置不符合要求"
            else -> ""
        }
        "anytls" -> when {
            n.password.isEmpty() -> "没有填密码"
            !isJcCoreEligible(n) -> "节点配置不符合要求"
            else -> ""
        }
        "hysteria2" -> when {
            n.password.isEmpty() -> "没有填密码"
            !isJcCoreEligible(n) -> "节点配置不符合要求"
            else -> ""
        }
        "trusttunnel" -> when {
            n.username.isEmpty() -> "没有填用户名"
            n.password.isEmpty() -> "没有填密码"
            n.serverName.isEmpty() -> "没有填 SNI"
            n.clientRandomAuthKey.isNotEmpty() && n.alpn.any { it.trim() == "h3" } && n.alpn.none { it.trim() == "h2" } -> "client_random 鉴权要用 HTTP/2，不能只走 HTTP/3"
            !isJcCoreEligible(n) -> "节点配置不符合要求"
            else -> ""
        }
        "" -> "没有填类型"
        else -> "不支持该协议类型"
    }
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
