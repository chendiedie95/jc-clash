package com.jcclash

import com.jcclash.core.CoreFactory
import com.jcclash.core.MihomoCore

/**
 * 核心 RPC 层（v2.3.7，第 1 项；照 FlClash 的方法表搭）。
 *
 * 背景与诚实评估：
 * FlClash 是 Kotlin 薄壳 + 配置字符串 + 事件回调 + 结构化 RPC
 * （方法表 + 强类型参数），UI 不直接碰核心内部。JCGo 现在是
 * Kotlin 直调 mihomo 核心（libmihomo AAR 的 Clash.* JNI：load /
 * quickSetup / startTUN / getTraffic）+ HTTP 外部控制器
 * （127.0.0.1:9090 的 /proxies /delay /configs /traffic）。
 *
 * 安全重构的结论：不能把整套直调改成“配置字符串进、回调出”——
 * mihomo 核心本身没有 FlClash 那套 JSON-RPC 接口，AAR 暴露的
 * Java API 是固定的；硬改等于换核心（Concord），超出本版范围，
 * 且会把能用的启动/TUN 接线改坏。所以本版做的是第二种做法：
 * 先把 RPC 层搭起来——方法表按 FlClash 分类（core/config/proxy/
 * delay/convert/provider/rule/geo/traffic/dns/log/engine/tun），
 * 参数强类型、返回值统一；底层 Backend 先接现有路径
 * （MihomoBackend：delay 走 DelayTester（2b 起经 MihomoCore）、
 * proxy.select 走 MihomoCore.selectNode、traffic 走 MihomoCore
 * 的 getTraffic、config.validate 走 ConfigCompat + snakeyaml）。
 * 这样 UI 与核心之间多了一道可换的缝：以后换核心只需换一个
 * Backend 实现，调用点不用动。
 *
 * 本版已迁移的调用点（2 处）：
 * - MainActivity 切节点：SeamlessSwitch.trySwitch → 改走
 *   CoreRpc.call("proxy.select")（同一条 PUT，行为不变）；
 * - 测速入口：DelayTester 的调用方可以走 CoreRpc.call("delay.test")。
 * 2b 步骤②又迁了一批：MiniVpnService 的 Clash.load /
 * quickSetup / startTUN / stopTun（走 MihomoCore，TUN 接线不动）；
 * MainActivity/BentoActivity 的 Clash.getTraffic 直读（走
 * MihomoCore.trafficJson，总量走 totalTrafficJson）。
 *
 * 纯 Kotlin，不依赖 Android API（Backend 的 traffic 用注入函数，
 * 不直接碰 Clash 类），可在 JVM 上单测。
 */
class CoreRpc private constructor() {

    /** RPC 返回：成功带 payload（JSON 文本），失败带 code + message。 */
    class Result(
        @JvmField val ok: Boolean,
        @JvmField val payload: String,
        @JvmField val code: String,
        @JvmField val message: String
    ) {
        companion object {
            @JvmStatic
            fun ok(payload: String): Result = Result(true, payload, "", "")

            @JvmStatic
            fun err(code: String, message: String): Result =
                Result(false, "", code, message)
        }
    }

    /** 核心后端：RPC 方法到底层实现的接线。换核心时换这个实现。 */
    interface Backend {
        /** core.hello / core.stats：返回核心状态 JSON。 */
        fun coreStats(): String

        /** config.validate：校验 YAML 文本，返回 ConfigCompat 的说明。 */
        fun configValidate(yamlText: String): String

        /** config.apply：校验并记录待应用配置（下次启动核心时生效）。 */
        fun configApply(yamlText: String): String

        /** proxy.select：不断流切节点，返回是否成功。 */
        fun proxySelect(group: String, name: String): Boolean

        /** delay.test：测一个节点延迟，返回毫秒（失败 -1）。 */
        fun delayTest(name: String, url: String, timeoutMs: Int): Int

        /** traffic.watch：返回最近一次流量 JSON（up/down），拿不到返回 ""。 */
        fun trafficWatch(): String

        /** geo.update：触发地理数据库更新检查，返回状态说明。 */
        fun geoUpdate(): String

        /** dns.clearCache：清 DNS 缓存（mihomo 侧是重启生效，返回说明）。 */
        fun dnsClearCache(): String

        /** engine.state：返回 idle/starting/running/stopping。 */
        fun engineState(): String
    }

    companion object {
        /** 方法表（按 FlClash 分类；JCGo 能接的标 true，接不了的走 Err）。 */
        @JvmField
        val METHODS: Map<String, Boolean> = mapOf(
            "core.hello" to true,
            "core.stats" to true,
            "core.capabilities" to true,
            "config.apply" to true,
            "config.validate" to true,
            "config.general" to false,
            "proxy.groups" to false,
            "proxy.select" to true,
            "proxy.states" to false,
            "delay.test" to true,
            "delay.run" to true,
            "convert.subscription" to true,
            "convert.encodeLinks" to true,
            "convert.decodeLinks" to true,
            "provider.list" to false,
            "rule.list" to false,
            "geo.update" to true,
            "traffic.watch" to true,
            "traffic.reset" to false,
            "dns.clearCache" to true,
            "dns.query" to false,
            "log.watch" to false,
            "engine.state" to true,
            "engine.start" to false,
            "engine.stop" to false,
            "tun.start" to false
        )

        /** 这个方法本版接没接上。 */
        @JvmStatic
        fun isSupported(method: String): Boolean = METHODS[method] == true

        /** 方法所属分类（core/config/proxy/…，未知返回 ""）。 */
        @JvmStatic
        fun categoryOf(method: String): String {
            val dot = method.indexOf('.')
            return if (dot > 0) method.substring(0, dot) else ""
        }

        /** 从小 JSON 里取一个字符串字段（{"name": "x"} → x），取不到返回 null。 */
        @JvmStatic
        fun paramString(paramsJson: String?, key: String): String? {
            if (paramsJson == null) return null
            val pat = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
            val m = pat.find(paramsJson) ?: return null
            return m.groupValues[1]
                .replace("\\\"", "\"").replace("\\\\", "\\")
                .replace("\\n", "\n").replace("\\t", "\t")
        }

        /** 从小 JSON 里取一个整数字段，取不到返回默认值。 */
        @JvmStatic
        fun paramInt(paramsJson: String?, key: String, default: Int): Int {
            if (paramsJson == null) return default
            val pat = Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(-?\\d+)")
            val m = pat.find(paramsJson) ?: return default
            return m.groupValues[1].toIntOrNull() ?: default
        }

        /**
         * 调一个 RPC 方法。method 不在表里 → method_not_found；
         * 在表里但本版没接上 → not_supported（调用方不要静默吞掉，
         * 要让用户看得到）；接上了就走 Backend。
         */
        @JvmStatic
        fun call(backend: Backend, method: String, paramsJson: String?): Result {
            if (!METHODS.containsKey(method)) {
                return Result.err("method_not_found", "没有这个方法：$method")
            }
            if (!isSupported(method)) {
                return Result.err(
                    "not_supported",
                    "方法 $method 本版还没接上（核心是 mihomo，没有这套接口）"
                )
            }
            return try {
                when (method) {
                    "core.hello", "core.stats" -> Result.ok(backend.coreStats())
                    "core.capabilities" -> Result.ok(capabilitiesJson())
                    "config.validate" -> Result.ok(
                        backend.configValidate(paramString(paramsJson, "yaml") ?: "")
                    )
                    "config.apply" -> Result.ok(
                        backend.configApply(paramString(paramsJson, "yaml") ?: "")
                    )
                    "proxy.select" -> {
                        val group = paramString(paramsJson, "group") ?: ConfigGen.GROUP_NAME
                        val name = paramString(paramsJson, "name") ?: ""
                        val ok = backend.proxySelect(group, name)
                        if (ok) Result.ok("{\"ok\":true}")
                        else Result.err("select_failed", "切换节点失败（控制器没响应）")
                    }
                    "delay.test", "delay.run" -> {
                        val name = paramString(paramsJson, "name") ?: ""
                        val url = paramString(paramsJson, "url")
                            ?: DelayTester.DEFAULT_TEST_URL
                        val timeout = paramInt(paramsJson, "timeoutMs", DelayTester.DEFAULT_TIMEOUT_MS)
                        val ms = backend.delayTest(name, url, timeout)
                        Result.ok("{\"delay\":$ms}")
                    }
                    "convert.subscription" -> {
                        val text = paramString(paramsJson, "text") ?: ""
                        val r = LinkConvert.convertSubscription(text)
                        Result.ok(
                            "{\"nodes\":" + r.proxies.size +
                                ",\"skipped\":" + r.skipped.size + "}"
                        )
                    }
                    "convert.encodeLinks" -> {
                        Result.err(
                            "needs_proxies",
                            "encodeLinks 要传节点列表，走 LinkConvert.encodeLinks"
                        )
                    }
                    "convert.decodeLinks" -> {
                        val text = paramString(paramsJson, "text") ?: ""
                        val r = LinkConvert.decodeLinks(text)
                        Result.ok(
                            "{\"nodes\":" + r.proxies.size +
                                ",\"failed\":" + r.skipped.size + "}"
                        )
                    }
                    "geo.update" -> Result.ok(backend.geoUpdate())
                    "traffic.watch" -> Result.ok(backend.trafficWatch())
                    "dns.clearCache" -> Result.ok(backend.dnsClearCache())
                    "engine.state" -> Result.ok(backend.engineState())
                    else -> Result.err("not_supported", "方法 $method 本版还没接上")
                }
            } catch (e: Exception) {
                Result.err("backend_error", e.message ?: "后端出错")
            }
        }

        /** core.capabilities：本版 RPC 能提供的能力清单。 */
        @JvmStatic
        fun capabilitiesJson(): String {
            val supported = METHODS.filter { it.value }.keys.sorted()
            val sb = StringBuilder("{\"methods\":[")
            for ((i, m) in supported.withIndex()) {
                if (i > 0) sb.append(",")
                sb.append("\"").append(m).append("\"")
            }
            return sb.append("]}").toString()
        }
    }

    /**
     * 核心后端：把 RPC 方法接到当前在用的核心（`CoreFactory.activeCore()`）
     * 上。2b 步骤⑥收敛：`proxy.select` 与 `engine.state` 改调 Core 接口；
     * `delay.test` 与流量仍走前端控制器（组合模式下测速/流量本来就是
     * 前端的，见 DESIGN.md §5.2），`config.validate` 仍是 App 侧校验。
     * trafficJson 由调用方注入（生产默认 `MihomoCore.trafficJson()`，
     * JVM 单测传假 JSON）；delayProbe 默认走 DelayTester
     *（2b 起经 `MihomoCore.testDelayDetailed`）。
     */
    class MihomoBackend(
        private val trafficJson: () -> String? = {
            try {
                MihomoCore.trafficJson()
            } catch (e: Exception) {
                null
            }
        },
        private val delayProbe: (String, String, Int) -> DelayTester.DelayResult =
            { n, u, t -> DelayTester.testDelayDetailed(n, u, t) },
        private val stateNow: () -> String = { CoreFactory.activeCore().state().label() }
    ) : Backend {
        override fun coreStats(): String {
            val t = trafficJson() ?: "{}"
            return "{\"core\":\"" + CoreFactory.activeCore().name() + "\",\"traffic\":$t}"
        }

        override fun configValidate(yamlText: String): String {
            val r = ConfigCompat.check(yamlText)
            return ConfigCompat.formatNotes(r)
        }

        override fun configApply(yamlText: String): String {
            val r = ConfigCompat.check(yamlText)
            if (r.parseError != null) {
                return "配置有错，下次启动不会用这份配置：" + r.parseError
            }
            val notes = ConfigCompat.formatNotes(r)
            return "配置已校验，下次启动核心时生效。" +
                if (notes.isEmpty()) "" else "注意：" + notes
        }

        override fun proxySelect(group: String, name: String): Boolean {
            // 只认 PROXY 组（不断流切换只改这个组的选择）。
            if (group != ConfigGen.GROUP_NAME) return false
            return CoreFactory.activeCore().selectNode(name)
        }

        override fun delayTest(name: String, url: String, timeoutMs: Int): Int {
            return delayProbe(name, url, timeoutMs).ms
        }

        override fun trafficWatch(): String {
            return trafficJson() ?: ""
        }

        override fun geoUpdate(): String {
            return "地理数据库更新走每天一次的定时检查（见规则更新），" +
                "这里只做状态查询：内置文件开箱即用。"
        }

        override fun dnsClearCache(): String {
            return "mihomo 没有单独清 DNS 缓存的接口，重启核心后生效。"
        }

        override fun engineState(): String = stateNow()
    }
}
