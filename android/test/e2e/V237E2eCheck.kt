package com.jcclash

/**
 * v2.3.7 e2e 侧检查（JVM，不联网；跑在 test/e2e/run-e2e.sh 里）：
 * ConfigCompat 未知键、CoreRpc 方法表、LinkConvert 往返、
 * GeoUpdate 源地址、LanguageKit 四语解析。
 * 用法：java -cp test-classes:... com.jcclash.V237E2eCheck
 * 任一断言失败就 exit 1，run-e2e.sh 记 FAIL。
 */
object V237E2eCheck {
    private var passed = 0
    private var failed = 0

    private fun check(name: String, cond: Boolean) {
        if (cond) {
            passed++
            println("PASS: $name")
        } else {
            failed++
            println("FAIL: $name")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // ConfigCompat：带未知键的配置能检出说明，核心照常认得已知键
        val cfg = "mixed-port: 7890\nmode: rule\nunknown-key-xyz: 1\n" +
            "proxies:\n  - name: x\n    type: vless\n"
        val res = ConfigCompat.check(cfg)
        check("e2e-compat: 未知键检出", ConfigCompat.ignoredKeys(res).contains("unknown-key-xyz"))
        check("e2e-compat: 已知键不误报", !ConfigCompat.ignoredKeys(res).contains("mixed-port"))
        check("e2e-compat: 说明可进诊断", ConfigCompat.formatNotes(res).contains("已忽略"))

        // CoreRpc：方法表分类齐全，delay/proxy 已接上，tun/engine 未接
        check("e2e-rpc: 方法表有 11 个分类键",
            setOf("core", "config", "proxy", "delay", "convert", "provider", "rule", "geo", "traffic", "dns", "log", "engine", "tun")
                .all { cat -> CoreRpc.METHODS.keys.any { it.startsWith("$cat.") } })
        check("e2e-rpc: delay.test/proxy.select 已接上",
            CoreRpc.isSupported("delay.test") && CoreRpc.isSupported("proxy.select"))
        check("e2e-rpc: engine.start/tun.start 本版未接上",
            !CoreRpc.isSupported("engine.start") && !CoreRpc.isSupported("tun.start"))

        // LinkConvert：vless 往返
        val m = linkedMapOf<String, Any?>(
            "type" to "vless", "name" to "e2e 节点", "server" to "127.0.0.1",
            "port" to 10086, "uuid" to "353f644d-de84-4402-a4e5-b761aaef3a25"
        )
        val link = LinkConvert.encodeOne(m)
        val back = NodeUriParser.parse(link)
        check("e2e-convert: vless 编码往返",
            back["server"] == "127.0.0.1" && back["uuid"] == "353f644d-de84-4402-a4e5-b761aaef3a25")

        // GeoUpdate：源地址是 meta-rules-dat latest
        check("e2e-geo: geosite 源地址",
            GeoUpdate.geositeUrl().contains("MetaCubeX/meta-rules-dat/releases/download/latest/"))

        // LanguageKit：四语跟随系统
        check("e2e-lang: 系统日语→日语", LanguageKit.resolve("system", "ja-JP") == "ja")
        check("e2e-lang: 系统西语→西语", LanguageKit.resolve("system", "es-ES") == "es")
        check("e2e-lang: 系统德语→默认中文", LanguageKit.resolve("system", "de-DE") == "zh")

        println("V237E2E: passed=$passed failed=$failed")
        if (failed > 0) System.exit(1)
    }
}
