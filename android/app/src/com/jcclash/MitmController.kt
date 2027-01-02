package com.jcclash

import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * MitM 控制器（v3.0）。
 *
 * 管三件事：CA（生成/删除/指纹/加载）、总开关状态机、模块持久化，
 * 再加局域网 CA 分享服务（扫码装 CA 用）。
 *
 * 状态机（MitmState）：
 * - OFF：默认，未开。
 * - NEEDS_CA：想开但还没生成 CA。
 * - NEEDS_INSTALL：CA 已生成，但用户还没确认装到系统信任列表。
 * - RUNNING：代理在跑。
 * - ERROR：启动失败（带错误信息）。
 *
 * 只有在 CA 已生成 + 用户确认已安装之后才能开；开起来之后
 * MitmProxyServer 才真正监听。关闭即停代理、停分享，不留后台拦截。
 *
 * 本类尽量不依赖 Android API（只用 java.io/java.net），方便 JVM 单测；
 * 持久化目录由调用方传入（生产用 context.filesDir/mitm）。
 */
class MitmController(
    private val dir: File,
    private val flows: MitmFlowStore = MitmFlowStore()
) {

    /** MitM 状态快照（给 UI 与 VPN 服务用）。 */
    enum class State {
        OFF,
        NEEDS_CA,
        NEEDS_INSTALL,
        RUNNING,
        ERROR
    }

    data class Snapshot(
        val state: State,
        val error: String,
        val caExists: Boolean,
        val caFingerprint: String,
        val installedConfirmed: Boolean,
        val enabled: Boolean,
        /** 全部模块名。 */
        val modules: List<String>,
        /** 已启用模块名。 */
        val enabledModules: List<String>,
        val flowCount: Int,
        val caShareUrl: String,
        val lanIp: String
    )

    companion object {
        const val CA_CERT_NAME = "ca-cert.pem"
        const val CA_KEY_NAME = "ca-key.pem"
        const val MODULES_FILE = "modules.json"
        const val PREFS_NAME = "mitm_prefs"
        const val PREF_ENABLED = "mitm_enabled"
        const val PREF_INSTALLED = "mitm_installed_confirmed"
    }

    private val lock = Any()
    private var enabled: Boolean = false
    private var installedConfirmed: Boolean = false
    private var lastError: String = ""
    private var proxy: MitmProxyServer? = null
    private var shareServer: ServerSocket? = null
    private var shareThread: Thread? = null
    private val manager = MitmManager()
    private val engine = MitmEngine(manager)
    /** 模块原文（name → 导入时的模块文本；Manager 只留解析结果，原文由这里留着做持久化）。 */
    private val moduleContents = LinkedHashMap<String, String>()

    /** 从持久化状态恢复开关与“已安装确认”（App 启动时由 MainActivity 调用）。 */
    fun restore(enabled: Boolean, installedConfirmed: Boolean) {
        this.enabled = enabled
        this.installedConfirmed = installedConfirmed
    }

    /** 是否有 CA（证书+私钥都在）。 */
    fun caExists(): Boolean {
        return File(dir, CA_CERT_NAME).exists() && File(dir, CA_KEY_NAME).exists()
    }

    /** 生成根 CA（ECDSA P-384，CN=JCGo MITM CA，10 年）。失败返回错误。 */
    fun generateCa(): String? {
        return try {
            MitmCa.ensureProvider()
            val ca = MitmCa.generate()
            dir.mkdirs()
            MitmCa.save(ca, dir)
            null
        } catch (e: Exception) {
            "生成 CA 失败：" + (e.message ?: e.toString())
        }
    }

    /** 删除 CA（同时停分享、停代理、清掉“已安装确认”）。 */
    fun deleteCa() {
        stopShare()
        stopProxy()
        try {
            File(dir, CA_CERT_NAME).delete()
            File(dir, CA_KEY_NAME).delete()
        } catch (_: Exception) {
        }
        installedConfirmed = false
    }

    /** 加载磁盘上的 CA；没有返回 null。 */
    fun loadCa(): MitmCa.CaBundle? {
        if (!caExists()) return null
        return try {
            MitmCa.load(dir)
        } catch (_: Exception) {
            null
        }
    }

    /** CA 证书 SHA-256 指纹（冒号分隔大写十六进制，安装时核对用）。 */
    fun caFingerprint(): String {
        return try {
            loadCa()?.fingerprint() ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    /** 用户确认已把 CA 装进系统信任列表。 */
    fun confirmInstalled() {
        installedConfirmed = true
    }

    fun isInstalledConfirmed(): Boolean = installedConfirmed

    /** 开启总开关：满足条件才真正启动代理，否则返回原因。 */
    fun enable(): String? {
        synchronized(lock) {
            val ca = loadCa()
            if (ca == null) return "还没生成 CA：请先在 MitM 页生成 CA"
            if (!installedConfirmed) return "CA 还没确认安装：请先把证书装进系统信任列表再开"
            enabled = true
            lastError = ""
            val err = startProxyLocked(ca)
            if (err != null) {
                enabled = false
                lastError = err
                return err
            }
            return null
        }
    }

    /** 关闭总开关：停代理、停分享。 */
    fun disable() {
        synchronized(lock) {
            enabled = false
            stopProxy()
            stopShare()
        }
    }

    fun isEnabled(): Boolean = enabled

    fun isRunning(): Boolean = proxy?.isRunning() == true

    fun lastError(): String = lastError

    /** 当前状态（给 UI 显示）。 */
    fun state(): State {
        if (isRunning()) return State.RUNNING
        if (lastError.isNotEmpty()) return State.ERROR
        if (!enabled) {
            if (!caExists()) return State.NEEDS_CA
            if (!installedConfirmed) return State.NEEDS_INSTALL
            return State.OFF
        }
        if (!caExists()) return State.NEEDS_CA
        if (!installedConfirmed) return State.NEEDS_INSTALL
        return State.OFF
    }

    /** 状态快照（UI 一次取全）。 */
    fun snapshot(): Snapshot {
        return Snapshot(
            state = state(),
            error = lastError,
            caExists = caExists(),
            caFingerprint = if (caExists()) caFingerprint() else "",
            installedConfirmed = installedConfirmed,
            enabled = enabled,
            modules = manager.list(),
            enabledModules = manager.enabledModules().map { it.name },
            flowCount = flows.size(),
            caShareUrl = caShareUrl(),
            lanIp = lanIpv4()
        )
    }

    /** MitM 域名表（给 ConfigGen 接线用）。 */
    fun mitmHostnames(): List<String> {
        return manager.enabledModules().flatMap { it.hostnames }
    }

    /** 是否启用且跑着（给 VPN 服务决定是否启动代理用）。 */
    fun shouldRunProxy(): Boolean = enabled && caExists() && installedConfirmed

    /**
     * 供 MiniVpnService 在 VPN 启动成功后调用：条件满足就启动代理，
     * 失败只记错误、不让 VPN 启动失败。
     */
    fun startProxyIfNeeded(): String? {
        synchronized(lock) {
            if (!shouldRunProxy()) return null
            if (isRunning()) return null
            val ca = loadCa() ?: return "MITM 代理启动失败：CA 读不出来"
            val err = startProxyLocked(ca)
            if (err != null) lastError = err
            return err
        }
    }

    /** 供 MiniVpnService 在 VPN 停止/销毁时调用。 */
    fun stopProxyIfRunning() {
        synchronized(lock) { stopProxy() }
    }

    /** Flows 存储（FlowsActivity 用）。 */
    fun flowStore(): MitmFlowStore = flows

    /** MitmManager（模块管理）。 */
    fun mitmManager(): MitmManager = manager

    // ---------------- 模块持久化 ----------------

    /** 导入一个模块（解析并持久化）。返回解析错误信息（null 表示解析 OK）。 */
    fun addModule(name: String, content: String): MitmModule {
        val mod = manager.add(name, content)
        moduleContents[name] = content
        saveModules()
        return mod
    }

    /** 删除一个模块（同时清掉原文并持久化）。 */
    fun removeModule(name: String) {
        manager.remove(name)
        moduleContents.remove(name)
        saveModules()
    }

    /** 启用/停用模块（同时持久化）。 */
    fun setModuleEnabled(name: String, on: Boolean): String? {
        val err = manager.setEnabled(name, on)
        if (err == null) saveModules()
        return err
    }

    /** 从磁盘读模块（没有文件时返回 null）。 */
    fun loadModules(): String? {
        return try {
            val f = File(dir, MODULES_FILE)
            if (!f.exists()) return null
            val json = f.readText(Charsets.UTF_8)
            val arr = MiniJson.parse(json)
            if (arr !is List<*>) return "模块文件格式不对"
            for (item in arr) {
                if (item !is Map<*, *>) continue
                val m = MiniJson.asMap(item) ?: continue
                val name = m["name"] as? String ?: continue
                val content = m["content"] as? String ?: continue
                val enabled = (m["enabled"] as? Boolean) ?: true
                manager.add(name, content)
                moduleContents[name] = content
                manager.setEnabled(name, enabled)
            }
            null
        } catch (e: Exception) {
            "读模块失败：" + (e.message ?: e.toString())
        }
    }

    /** 把当前模块（原文 + 启停）写回磁盘。 */
    fun saveModules(): String? {
        return try {
            dir.mkdirs()
            val enabledSet = manager.enabledModules().map { it.name }.toSet()
            val sb = StringBuilder()
            sb.append('[')
            var first = true
            for ((name, content) in moduleContents) {
                if (!first) sb.append(',')
                first = false
                sb.append('{')
                sb.append("\"name\":").append(jsonEsc(name)).append(',')
                sb.append("\"content\":").append(jsonEsc(content)).append(',')
                sb.append("\"enabled\":").append(if (enabledSet.contains(name)) "true" else "false")
                sb.append('}')
            }
            sb.append(']')
            File(dir, MODULES_FILE).writeText(sb.toString(), Charsets.UTF_8)
            null
        } catch (e: Exception) {
            "保存模块失败：" + (e.message ?: e.toString())
        }
    }

    private fun jsonEsc(s: String): String {
        val sb = StringBuilder()
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code)) else sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    // ---------------- 局域网 CA 分享（扫码装 CA） ----------------

    /** 本机局域网 IPv4（优先站内地址；拿不到返回空字符串）。 */
    fun lanIpv4(): String {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            var fallback: String? = null
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is InetAddress && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.contains(":")) continue // 只要 IPv4
                        if (addr.isSiteLocalAddress) return ip
                        if (fallback == null) fallback = ip
                    }
                }
            }
            fallback ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    /** CA 安装地址（局域网设备扫码后打开下载证书）。 */
    fun caShareUrl(): String {
        if (!caExists()) return ""
        val ip = lanIpv4()
        if (ip.isEmpty()) return ""
        return "http://$ip:${MitmProxyServer.CA_SHARE_PORT}/$CA_CERT_NAME"
    }

    /** 启动局域网分享服务（只 serve 公开证书与说明页，绝不 serve 私钥）。 */
    fun startShare(): String? {
        synchronized(lock) {
            if (shareServer != null && shareServer?.isClosed == false) return null
            if (!caExists()) return "还没生成 CA：请先生成 CA"
            if (lanIpv4().isEmpty()) return "拿不到局域网 IP：请先连 Wi-Fi"
            return try {
                val ss = ServerSocket(MitmProxyServer.CA_SHARE_PORT, 50, InetAddress.getByName("0.0.0.0"))
                shareServer = ss
                val t = Thread({
                    while (!ss.isClosed) {
                        try {
                            val s = ss.accept()
                            val ct = Thread({ serveShareConn(s) }, "mitm-ca-share-conn")
                            ct.isDaemon = true
                            ct.start()
                        } catch (_: Exception) {
                            if (ss.isClosed) return@Thread
                        }
                    }
                }, "mitm-ca-share-accept")
                t.isDaemon = true
                t.start()
                shareThread = t
                null
            } catch (e: Exception) {
                "CA 分享启动失败：" + (e.message ?: e.toString())
            }
        }
    }

    /** 停分享服务。 */
    fun stopShare() {
        synchronized(lock) {
            try {
                shareServer?.close()
            } catch (_: Exception) {
            }
            shareServer = null
            shareThread = null
        }
    }

    fun isSharing(): Boolean = shareServer != null && shareServer?.isClosed == false

    private fun serveShareConn(sock: Socket) {
        try {
            sock.soTimeout = 10_000
            val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
            val output = sock.getOutputStream().buffered()
            val requestLine = input.readLine() ?: return
            // 读掉请求头。
            while (true) {
                val line = input.readLine() ?: return
                if (line.isEmpty()) break
            }
            val target = requestLine.split(" ").getOrNull(1) ?: "/"
            if (target == "/$CA_CERT_NAME" || target == "/ca-cert.pem") {
                val certBytes = File(dir, CA_CERT_NAME).readBytes()
                val head = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/x-x509-ca-cert\r\n" +
                    "Content-Disposition: attachment; filename=\"JCGo-MITM-CA.crt\"\r\n" +
                    "Content-Length: ${certBytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(head.toByteArray(Charsets.UTF_8))
                output.write(certBytes)
                output.flush()
            } else if (target == "/" || target == "/index.html") {
                val fp = caFingerprint()
                val body = (
                    "<!doctype html><html lang=\"zh\"><head><meta charset=\"utf-8\">" +
                        "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                        "<title>JCGo MITM CA 安装</title></head><body>" +
                        "<h1>JCGo MITM CA 安装</h1>" +
                        "<p>这是你自己的 JCGo 抓包根证书，只装到你自己的设备上。</p>" +
                        "<p><a href=\"/$CA_CERT_NAME\">点这里下载证书</a>，然后按系统提示安装到受信任的根证书里。</p>" +
                        "<p>指纹（SHA-256，安装前请核对）：<br><code>$fp</code></p>" +
                        "<p>装完后回到 JCGo 的 MitM 页，点“我已安装 CA”再开启抓包。</p>" +
                        "</body></html>"
                    ).toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(head.toByteArray(Charsets.UTF_8))
                output.write(body)
                output.flush()
            } else {
                // 尤其不 serve 私钥与其他文件。
                val body = "404 Not Found".toByteArray(Charsets.UTF_8)
                val head = "HTTP/1.1 404 Not Found\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                output.write(head.toByteArray(Charsets.UTF_8))
                output.write(body)
                output.flush()
            }
        } catch (_: Exception) {
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- 内部 ----------------

    private fun startProxyLocked(ca: MitmCa.CaBundle): String? {
        val p = MitmProxyServer(ca, manager, engine, flows)
        val err = p.start()
        if (err != null) return err
        proxy = p
        return null
    }

    private fun stopProxy() {
        proxy?.stop()
        proxy = null
    }
}

/**
 * 进程内 MitM 运行时单例（Activity 与 MiniVpnService 共用同一实例）。
 * 首次调用 init(context.filesDir/mitm) 初始化。
 */
object MitmRuntime {
    @Volatile
    private var controller: MitmController? = null

    fun init(dir: File): MitmController {
        val c = controller
        if (c != null) return c
        synchronized(this) {
            val existing = controller
            if (existing != null) return existing
            val created = MitmController(dir)
            created.loadModules()
            controller = created
            return created
        }
    }

    fun get(): MitmController? = controller
}
