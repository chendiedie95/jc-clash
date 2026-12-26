package com.jcclash

/**
 * Tailscale Mesh 状态机（安卓侧，v2.3.7 第 8 项）。
 *
 * 沙箱里没有 Android SDK/NDK、没有 Tailscale 安卓库，所以真连通
 * 在这里做不了：本文件只做与平台无关的状态模型 + 校验 + 映射，
 * 与 Go 版 tailscale.go 的状态判定严格一致（Connected 只在
 * BackendState == "Running" 且拿到 Tailscale IP 时才为 true）。
 * 真正的传输层有两条路（见 INTEGRATION.md）：
 *   A. 官方 Tailscale 安卓 IPN 库（AAR）：把 Go 的 IPN 层包成安卓库，
 *      VpnService 仍归 JCGo 的 MiniVpnService 管；
 *   B. gomobile bind：把本包的 Go 代码（tailscale.go）编成 AAR，
 *      Kotlin 经 JNI/桥接调 Start/Status/SetExitNode。
 * 两条路在沙箱里都编不出来（没 NDK、没 Maven/Gradle），属诚实缺口。
 *
 * 纯 Kotlin，不依赖 Android API，可进 JVM 单测。
 */
enum class MeshState(val label: String) {
    NOT_STARTED("未启动"),
    NEEDS_LOGIN("需要登录"),
    STARTING("启动中"),
    CONNECTED("已连接"),
    STOPPED("已停止"),
    ERROR("出错")
}

data class MeshConfig(
    val hostname: String = "",
    val authKey: String = "",
    val controlUrl: String = "",
    val ephemeral: Boolean = false,
    val acceptRoutes: Boolean = false,
    val advertiseExitNode: Boolean = false,
    val exitNode: String = "",
    val exitNodeAllowLan: Boolean = false
)

data class MeshPeer(
    val id: String,
    val name: String,
    val dnsName: String,
    val ip: String,
    val online: Boolean,
    val isExitNode: Boolean
)

data class MeshStatus(
    val connected: Boolean,
    val state: MeshState,
    val backendState: String = "",
    val selfIp: String = "",
    val hostname: String = "",
    val tailnet: String = "",
    val dnsSuffix: String = "",
    val exitNode: String = "",
    val exitNodeOnline: Boolean = false,
    val peers: List<MeshPeer> = emptyList(),
    val authUrl: String = "",
    val error: String = ""
) {
    companion object {
        fun notStarted() = MeshStatus(false, MeshState.NOT_STARTED, "NoState")
    }
}

sealed class MeshStartError(val msg: String) {
    /** 没 auth key、本地也没有旧登录状态：必须让用户去拿 key 或开授权链接。 */
    object AuthKeyRequired : MeshStartError(
        "Tailscale 需要登录：没有 auth key，本地也没有旧登录状态。" +
        "请在 Tailscale 后台生成一个 auth key 后填入，或点“登录”去浏览器开授权链接"
    )
    class InvalidConfig(detail: String) : MeshStartError(detail)
}

object TailscaleMesh {
    /** 启动前校验（不碰网络）。返回 null 表示可以启动。 */
    fun validateStart(cfg: MeshConfig, hasLoginState: Boolean): MeshStartError? {
        if (cfg.hostname.isNotEmpty()) {
            for (c in cfg.hostname) {
                if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '.')) {
                    return MeshStartError.InvalidConfig("主机名 \"${cfg.hostname}\" 含非法字符（只允许字母、数字、-、.）")
                }
            }
        }
        if (cfg.controlUrl.isNotEmpty() &&
            !cfg.controlUrl.startsWith("http://") && !cfg.controlUrl.startsWith("https://")
        ) {
            return MeshStartError.InvalidConfig("control 地址 \"${cfg.controlUrl}\" 须以 http:// 或 https:// 开头")
        }
        if (cfg.authKey.contains(" ") || cfg.authKey.contains("\n")) {
            return MeshStartError.InvalidConfig("auth key 里不应有空格或换行（是不是多复制了空白？）")
        }
        if (cfg.authKey.isEmpty() && !hasLoginState) {
            return MeshStartError.AuthKeyRequired
        }
        return null
    }

    /**
     * 把 control 回报的后端状态映射成界面状态。
     * 与 Go 版 fromIPNStatus 严格一致：只有 Running + 有 IP 才算已连接。
     */
    fun mapBackendState(
        backendState: String,
        selfIps: List<String>,
        selfHostname: String = "",
        tailnet: String = "",
        dnsSuffix: String = "",
        exitNode: String = "",
        exitNodeOnline: Boolean = false,
        peers: List<MeshPeer> = emptyList(),
        authUrl: String = ""
    ): MeshStatus {
        val connected = backendState == "Running" && selfIps.isNotEmpty()
        val state = when (backendState) {
            "Running" -> if (connected) MeshState.CONNECTED else MeshState.STARTING
            "NeedsLogin", "NeedsMachineAuth" -> MeshState.NEEDS_LOGIN
            "Starting" -> MeshState.STARTING
            "Stopped" -> MeshState.STOPPED
            "NoState" -> MeshState.NOT_STARTED
            else -> MeshState.ERROR
        }
        return MeshStatus(
            connected = connected,
            state = state,
            backendState = backendState,
            selfIp = selfIps.firstOrNull() ?: "",
            hostname = selfHostname,
            tailnet = tailnet,
            dnsSuffix = dnsSuffix,
            exitNode = exitNode,
            exitNodeOnline = exitNodeOnline,
            peers = peers,
            authUrl = authUrl,
            error = if (state == MeshState.ERROR) "未知的后端状态：$backendState" else ""
        )
    }

    /** 在 peers 里按名字 / MagicDNS 全名 / IP 找出口节点。找不到返回 null。 */
    fun findExitNode(peers: List<MeshPeer>, target: String): MeshPeer? {
        val t = target.trim().lowercase().trimEnd('.')
        for (p in peers) {
            val dns = p.dnsName.lowercase().trimEnd('.')
            if (t == dns || t == p.name.lowercase() || t == p.ip.lowercase() || t == p.id.lowercase()) {
                return p
            }
        }
        return null
    }

    /** 脱敏：把日志里的 auth key 换成占位符。 */
    fun scrubLog(text: String, authKey: String): String {
        if (authKey.isEmpty()) return text
        return text.replace(authKey, "[auth-key 已隐藏]")
    }
}
