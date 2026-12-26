package com.jcclash.core

import com.jcclash.ConfigGen
import java.io.File

/**
 * 自研核组合适配器（2b 第 5 步，DESIGN.md §5.2）。
 *
 * 不是独立引擎，是“mihomo 前端 + jc-core 出站”的组合：
 * - `start`：先起 jc-core 引擎（SOCKS5 入口），再把磁盘上的
 *   config.yaml 里选中节点换成指向该入口的 socks5 条目，最后起
 *   mihomo 前端；引擎已在跑时只换出站目标，不重起监听；
 * - 数据面：流量先经过 mihomo 前端（TUN、规则、DNS、控制器都不动），
 *   再经 socks5 条目进 jc-core 出站；测速、流量、连接记录全部走前端，
 *   口径与默认核心模式一致；
 * - `selectNode`：只在引擎内原子切换出站目标，不调前端 SelectNode
 *   （前端的 PROXY 组选择恒定为那个 socks5 条目）；切到“自动选择”
 *   或不适用节点时返回 false，调用方按 §6.4 走重启回落；
 * - `stop`：先停前端、再停引擎（顺序不能反）。
 *
 * 注意：服务停止路径（`MiniVpnService.stopNow/onDestroy`）不停
 * `stop()`——TUN 由那边的 `stopTunBounded` 管，`stopTun` 调两次的
 * 安全性未知；那边只调 `CoreFactory.stopActiveEngine()` 停引擎。
 * `stop()` 只给 Core 接口的完整性（单测 / RPC）用。
 */
class JcCoreCombo(
    private val engine: JcCore,
    private val frontend: Core = MihomoCore
) : Core {

    override fun name(): String = "jc-core"

    override fun version(): String = engine.version()

    override fun capabilities(): CoreCapabilities = CoreCapabilities(
        outboundOnly = true,
        protocols = listOf("vless"),
        seamlessSwitch = true,
        delayViaCore = true,
        traffic = true,
        connections = true,
        logs = true,
        hotSetMode = false
    )

    override fun start(cfg: CoreConfig) {
        // 引擎已在跑只换出站目标（ApplyConfig，不重起监听）；
        // 否则起引擎——守卫在引擎内，不适用节点抛 NODE_NOT_ELIGIBLE。
        if (engine.state() == CoreState.RUNNING) {
            engine.applyConfig(cfg)
        } else {
            engine.start(cfg)
        }
        val port = parseSocksPort(engine.socksAddr())
        if (port <= 0) {
            runCatching { engine.stop() }
            throw Exception("自研核启动失败：SOCKS5 入口没起来")
        }
        // 重写磁盘上的 config.yaml：选中节点换成 socks5 条目（其余不动）。
        // 敏感参数（uuid/公钥/short-id）只走结构化通道进引擎，不进配置文件。
        val configFile = File(cfg.homeDir, "config.yaml")
        try {
            val text = configFile.readText(Charsets.UTF_8)
            val replaced = ConfigGen.replaceSelectedWithSocks5Yaml(text, cfg.selectedNode, port)
            // 只校验 YAML 结构（安卓侧没有 mihomo -t）；解析不过就保留原文件。
            MihomoCore.validate(
                CoreConfig(
                    nodes = cfg.nodes, selectedNode = cfg.selectedNode, mode = cfg.mode,
                    rawYaml = replaced, homeDir = cfg.homeDir, sdkInt = cfg.sdkInt
                )
            )
            configFile.writeText(replaced, Charsets.UTF_8)
        } catch (e: Exception) {
            runCatching { engine.stop() }
            throw e
        }
        try {
            frontend.start(cfg)
        } catch (e: Exception) {
            runCatching { engine.stop() }
            throw e
        }
    }

    override fun stop() {
        var first: Exception? = null
        try {
            frontend.stop()
        } catch (e: Exception) {
            first = e
        }
        try {
            engine.stop()
        } catch (e: Exception) {
            if (first == null) first = e
        }
        first?.let { throw it }
    }

    override fun state(): CoreState {
        val es = engine.state()
        val fs = frontend.state()
        return when {
            es == CoreState.RUNNING && fs == CoreState.RUNNING -> CoreState.RUNNING
            es == CoreState.STARTING || fs == CoreState.STARTING -> CoreState.STARTING
            es == CoreState.STOPPING || fs == CoreState.STOPPING -> CoreState.STOPPING
            else -> CoreState.IDLE
        }
    }

    override fun applyConfig(cfg: CoreConfig) {
        engine.applyConfig(cfg)
        if (cfg.rawYaml.isNotEmpty()) {
            var yaml = cfg.rawYaml
            val port = parseSocksPort(engine.socksAddr())
            if (port > 0) {
                yaml = runCatching {
                    ConfigGen.replaceSelectedWithSocks5Yaml(yaml, cfg.selectedNode, port)
                }.getOrDefault(yaml)
            }
            frontend.applyConfig(
                CoreConfig(
                    nodes = cfg.nodes, selectedNode = cfg.selectedNode, mode = cfg.mode,
                    rawYaml = yaml, homeDir = cfg.homeDir, sdkInt = cfg.sdkInt
                )
            )
        }
        // rawYaml 为空时不写文件：MihomoCore.applyConfig 会把空串写进
        // config.yaml（既有行为），组合里不触发这条路。
    }

    override fun validate(cfg: CoreConfig) {
        engine.validate(cfg)
        if (cfg.rawYaml.isNotEmpty()) {
            var yaml = cfg.rawYaml
            val port = parseSocksPort(engine.socksAddr())
            if (port > 0) {
                yaml = runCatching {
                    ConfigGen.replaceSelectedWithSocks5Yaml(yaml, cfg.selectedNode, port)
                }.getOrDefault(yaml)
            }
            frontend.validate(
                CoreConfig(
                    nodes = cfg.nodes, selectedNode = cfg.selectedNode, mode = cfg.mode,
                    rawYaml = yaml, homeDir = cfg.homeDir, sdkInt = cfg.sdkInt
                )
            )
        } else {
            frontend.validate(cfg)
        }
    }

    override fun selectNode(name: String): Boolean {
        // “自动选择”不是本方法的职责：返回 false，调用方重启，
        // 启动时工厂按新节点重新选核心（§6.4，设置值不变）。
        if (name == ConfigGen.AUTO_GROUP_NAME) return false
        return engine.selectNode(name)
    }

    override fun setMode(mode: CoreMode) {
        // 模式由前端执行（安卓前端是“记下模式、下次启动生效”）；
        // 引擎只记下模式。
        frontend.setMode(mode)
        engine.setMode(mode)
    }

    override fun testDelay(nodeName: String, testUrl: String, timeoutMs: Int): CoreDelayResult {
        // 经核心测速走前端控制器 /delay（流量经 socks5 条目 → 引擎 →
        // 目标节点，全程真实；失败原因分类与默认核心一致）。
        return frontend.testDelay(nodeName, testUrl, timeoutMs)
    }

    override fun nodeEndpoint(nodeName: String): Triple<String, Int, String>? {
        return engine.nodeEndpoint(nodeName) ?: frontend.nodeEndpoint(nodeName)
    }

    override fun traffic(): CoreTrafficSnapshot {
        // 前端的累计值（App 侧日/月统计继续用前端口径，与默认核心
        // 模式一致；引擎自己的累计只用于诊断，不换口径）。
        return frontend.traffic()
    }

    override fun connections(): List<CoreConnection> {
        // 前端的连接快照（连接记录的主来源）；引擎快照只给对账与诊断。
        return frontend.connections()
    }

    override fun logs(n: Int, level: String): List<CoreLogEvent> {
        // 引擎日志 + 前端日志按时间合并；任一端拿不到就只返回另一端；
        // 两边都拿不到才报不支持（前端 G-7 已于 2026-12-26 接线，见 MihomoCore）。
        val engLogs = try {
            engine.logs(n, level)
        } catch (e: Exception) {
            emptyList()
        }
        val frontLogs = try {
            frontend.logs(n, level)
        } catch (e: Exception) {
            emptyList()
        }
        if (engLogs.isEmpty() && frontLogs.isEmpty()) {
            throw CoreException(CoreException.NOT_SUPPORTED, "核心日志暂未接入")
        }
        val merged = (frontLogs + engLogs).sortedBy { it.atMs }
        return if (n > 0 && merged.size > n) merged.takeLast(n) else merged
    }

    override fun verify() {
        engine.verify()
        frontend.verify()
    }

    companion object {
        /**
         * `127.0.0.1:<端口>` → 端口号；未启动（""）或格式不对返回 0。
         * 入口地址取 `JcCore.socksAddr()`，不要自己拼端口。
         */
        @JvmStatic
        fun parseSocksPort(addr: String): Int {
            if (addr.isBlank()) return 0
            val idx = addr.lastIndexOf(':')
            if (idx < 0) return 0
            val port = addr.substring(idx + 1).trim().toIntOrNull() ?: return 0
            return if (port in 1..65535) port else 0
        }
    }
}
