package com.jcclash

import java.io.File

/**
 * v2.3.7 单测：FlClash 借鉴 1–7、10 项 + 四语（中文/英文/日语/西班牙语）。
 * 用法：java -cp ... com.jcclash.V237Test
 * （ExitInfo 多源回落用注入的假 fetcher，不真联网；CoreRpc 的
 * proxy.select 在 JVM 环境里控制器不存在，断言优雅失败不抛异常。）
 */
object V237Test {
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

    private class FakeBackend : CoreRpc.Backend {
        override fun coreStats() = "{\"core\":\"fake\"}"
        override fun configValidate(yamlText: String) = "ok"
        override fun configApply(yamlText: String) = "applied"
        override fun proxySelect(group: String, name: String) = group == "PROXY" && name == "节点A"
        override fun delayTest(name: String, url: String, timeoutMs: Int) = 123
        override fun trafficWatch() = "{\"up\":1,\"down\":2}"
        override fun geoUpdate() = "geo-ok"
        override fun dnsClearCache() = "dns-ok"
        override fun engineState() = "running"
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File("test/out/v237-tmp").apply { mkdirs() }
        val now = System.currentTimeMillis()

        // ============ 多语言：LanguageKit（四语 + 跟随系统） ============
        check("语言：系统中文→中文", LanguageKit.resolve("system", "zh-CN") == "zh")
        check("语言：系统繁中→中文", LanguageKit.resolve("system", "zh-TW") == "zh")
        check("语言：系统英文→英文", LanguageKit.resolve("system", "en-US") == "en")
        check("语言：系统日语→日语", LanguageKit.resolve("system", "ja-JP") == "ja")
        check("语言：系统西语→西语", LanguageKit.resolve("system", "es-ES") == "es")
        check("语言：系统墨西哥西语→西语", LanguageKit.resolve("system", "es-MX") == "es")
        check("语言：系统德文→默认中文", LanguageKit.resolve("system", "de-DE") == "zh")
        check("语言：系统法文→默认中文", LanguageKit.resolve("system", "fr-FR") == "zh")
        check("语言：系统未知→默认中文", LanguageKit.resolve("system", null) == "zh")
        check("语言：手动日语压过系统英文", LanguageKit.resolve("ja", "en-US") == "ja")
        check("语言：手动西语压过系统中文", LanguageKit.resolve("es", "zh-CN") == "es")
        check("语言：手动英文压过系统日语", LanguageKit.resolve("en", "ja-JP") == "en")
        check("语言：手动中文压过系统英文", LanguageKit.resolve("zh", "en-US") == "zh")
        check("语言：非法值按跟随系统", LanguageKit.resolve("xx", "en-US") == "en")
        check("语言：null 按跟随系统", LanguageKit.resolve(null, "ja-JP") == "ja")
        check("语言：localeTag 日语", LanguageKit.localeTag("ja") == "ja-JP")
        check("语言：localeTag 西语", LanguageKit.localeTag("es") == "es-ES")
        check("语言：localeTag 英文", LanguageKit.localeTag("en") == "en-US")
        check("语言：localeTag 中文", LanguageKit.localeTag("zh") == "zh-CN")
        check("语言：五档都合法", LanguageKit.isValidPref("system") && LanguageKit.isValidPref("zh") &&
            LanguageKit.isValidPref("en") && LanguageKit.isValidPref("ja") && LanguageKit.isValidPref("es"))
        check("语言：四语都在 SUPPORTED", LanguageKit.SUPPORTED.size == 4)

        // ============ 1. CoreRpc ============
        check("RPC：方法表含 core/config/proxy/delay/convert/geo/traffic/dns/engine/tun 分类",
            CoreRpc.categoryOf("delay.test") == "delay" &&
                CoreRpc.categoryOf("convert.encodeLinks") == "convert" &&
                CoreRpc.categoryOf("geo.update") == "geo" &&
                CoreRpc.categoryOf("tun.start") == "tun")
        check("RPC：delay.test 已接上", CoreRpc.isSupported("delay.test"))
        check("RPC：proxy.select 已接上", CoreRpc.isSupported("proxy.select"))
        check("RPC：engine.start 本版没接上", !CoreRpc.isSupported("engine.start"))
        check("RPC：tun.start 本版没接上", !CoreRpc.isSupported("tun.start"))
        val fake = FakeBackend()
        check("RPC：未知方法报 method_not_found",
            CoreRpc.call(fake, "nope.nope", null).code == "method_not_found")
        check("RPC：没接上的方法报 not_supported",
            CoreRpc.call(fake, "engine.start", null).code == "not_supported")
        check("RPC：delay.test 走后端返回毫秒",
            CoreRpc.call(fake, "delay.test", "{\"name\":\"节点A\"}").payload.contains("\"delay\":123"))
        check("RPC：proxy.select 成功",
            CoreRpc.call(fake, "proxy.select", "{\"group\":\"PROXY\",\"name\":\"节点A\"}").ok)
        check("RPC：proxy.select 名字不对失败",
            !CoreRpc.call(fake, "proxy.select", "{\"group\":\"PROXY\",\"name\":\"节点B\"}").ok)
        check("RPC：paramString 取得到转义后的值",
            CoreRpc.paramString("{\"name\":\"a\\\"b\"}", "name") == "a\"b")
        check("RPC：paramInt 取不到返回默认",
            CoreRpc.paramInt("{}", "timeoutMs", 8000) == 8000)
        check("RPC：capabilities 含已接方法",
            CoreRpc.capabilitiesJson().contains("delay.test") &&
                !CoreRpc.capabilitiesJson().contains("engine.start"))
        val mihomo = CoreRpc.MihomoBackend(
            trafficJson = { "{\"up\":10,\"down\":20}" },
            delayProbe = { _, _, _ -> DelayTester.DelayResult(77, DelayTester.Method.TCP, DelayTester.FailReason.NONE) }
        )
        check("RPC：mihomo 后端 delay.test 用注入的探针",
            CoreRpc.call(mihomo, "delay.test", "{\"name\":\"x\"}").payload.contains("\"delay\":77"))
        check("RPC：mihomo 后端 config.validate 认得出未知键",
            CoreRpc.call(mihomo, "config.validate", "{\"yaml\":\"mixed-port: 7890\\nmesh: {}\" }").payload.contains("mesh"))
        check("RPC：mihomo 后端 proxy.select 无控制器时优雅失败不抛异常",
            !CoreRpc.call(mihomo, "proxy.select", "{\"group\":\"PROXY\",\"name\":\"节点A\"}").ok)
        check("RPC：convert.decodeLinks 走 LinkConvert",
            CoreRpc.call(mihomo, "convert.decodeLinks", "{\"text\":\"vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443#n\"}").payload.contains("\"nodes\":1"))

        // ============ 2. ConfigCompat ============
        val cleanYaml = "mixed-port: 7890\nmode: rule\nproxies:\n  - name: a\n    type: vless\n"
        val cleanRes = ConfigCompat.check(cleanYaml)
        check("兼容：认识的键不报", cleanRes.ignored.isEmpty() && cleanRes.parseError == null)
        val unknownYaml = "mixed-port: 7890\nfoo-bar: 1\nmesh:\n  tailscale: {}\n"
        val unkRes = ConfigCompat.check(unknownYaml)
        check("兼容：未知键报出来", ConfigCompat.ignoredKeys(unkRes).contains("foo-bar"))
        check("兼容：FlClash 组网键给专属说明",
            unkRes.ignored.any { it.key == "mesh" && it.note.contains("FlClash") })
        check("兼容：clash-for-android 给专属说明",
            ConfigCompat.check("clash-for-android: {}").ignored.any { it.note.contains("Clash for Android") })
        check("兼容：坏 YAML 报 parseError",
            ConfigCompat.check(":\n  - [unclosed").parseError != null)
        check("兼容：空配置报 parseError",
            ConfigCompat.check("").parseError != null)
        check("兼容：formatNotes 干净配置返回空",
            ConfigCompat.formatNotes(cleanRes).isEmpty())
        check("兼容：formatNotes 含键名和说明",
            ConfigCompat.formatNotes(unkRes).contains("foo-bar") &&
                ConfigCompat.formatNotes(unkRes).contains("已忽略"))
        // SubParser 接线：顶层未知键进 ignoredKeys
        val subYaml = "mixed-port: 7890\nweird-key: 1\nproxies:\n  - name: 节点A\n    type: vless\n    server: 1.2.3.4\n    port: 443\n    uuid: 11111111-1111-1111-1111-111111111111\n"
        val parsed = SubParser.parse(subYaml)
        check("兼容：SubParser 把未知键记进 ignoredKeys",
            parsed.proxies.size == 1 &&
                parsed.ignoredKeys.any { it.key == "weird-key" })

        // ============ 3. GeoUpdate ============
        check("地理：geosite 地址走 meta-rules-dat latest",
            GeoUpdate.geositeUrl() == "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geosite.dat")
        check("地理：geoip 地址走 meta-rules-dat latest",
            GeoUpdate.geoipUrl() == "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geoip.metadb")
        check("地理：sha 地址带 .sha256sum",
            GeoUpdate.shaUrlFor("geosite.dat").endsWith("geosite.dat.sha256sum"))
        check("地理：isMetaRulesDatUrl 认得出自家地址",
            GeoUpdate.isMetaRulesDatUrl(GeoUpdate.geositeUrl()) &&
                !GeoUpdate.isMetaRulesDatUrl("https://example.com/x.dat"))
        check("地理：filePlans 有两个文件",
            GeoUpdate.filePlans().size == 2 &&
                GeoUpdate.filePlans()[0].name == "geosite.dat")
        check("地理：从没查过就要查",
            GeoUpdate.shouldCheck(0L, now))
        check("地理：25 小时前查过就要查",
            GeoUpdate.shouldCheck(now - 25 * 3600 * 1000L, now))
        check("地理：1 小时前查过不用查",
            !GeoUpdate.shouldCheck(now - 3600 * 1000L, now))
        val emptyHome = File(dir, "home-empty").apply { mkdirs() }
        check("地理：home 里没文件报缺失",
            GeoUpdate.bundledStatus(emptyHome).contains("缺失"))
        check("地理：home 为 null 报未就绪",
            GeoUpdate.bundledStatus(null).contains("未就绪"))
        check("地理：autoUpdateStatus 没查过给提示",
            GeoUpdate.autoUpdateStatus(0L, now).contains("还没检查过"))

        // ============ 4. LinkConvert ============
        val vlessMap = linkedMapOf<String, Any?>(
            "type" to "vless", "name" to "测试-VLESS", "server" to "1.2.3.4",
            "port" to 443, "uuid" to "11111111-1111-1111-1111-111111111111",
            "tls" to true, "servername" to "example.com",
            "network" to "ws",
            "ws-opts" to mapOf("path" to "/ws", "headers" to mapOf("Host" to "example.com"))
        )
        val vlessLink = LinkConvert.encodeOne(vlessMap)
        val vlessBack = NodeUriParser.parse(vlessLink)
        check("转换：vless 编码往返（tls/ws 字段都在）",
            vlessBack["server"] == "1.2.3.4" && vlessBack["uuid"] == "11111111-1111-1111-1111-111111111111" &&
                vlessBack["network"] == "ws" && vlessBack["servername"] == "example.com")
        val vmessMap = linkedMapOf<String, Any?>(
            "type" to "vmess", "name" to "测试-VMess", "server" to "5.6.7.8",
            "port" to 10086, "uuid" to "22222222-2222-2222-2222-222222222222",
            "alterId" to 0, "network" to "tcp", "tls" to true, "servername" to "vm.example.com"
        )
        val vmessBack = NodeUriParser.parse(LinkConvert.encodeOne(vmessMap))
        check("转换：vmess 编码往返",
            vmessBack["server"] == "5.6.7.8" && vmessBack["uuid"] == "22222222-2222-2222-2222-222222222222" &&
                vmessBack["tls"] == true && vmessBack["servername"] == "vm.example.com")
        val trojanMap = linkedMapOf<String, Any?>(
            "type" to "trojan", "name" to "测试-Trojan", "server" to "9.9.9.9",
            "port" to 443, "password" to "secret-pass", "sni" to "trojan.example.com"
        )
        val trojanBack = NodeUriParser.parse(LinkConvert.encodeOne(trojanMap))
        check("转换：trojan 编码往返",
            trojanBack["password"] == "secret-pass" && trojanBack["sni"] == "trojan.example.com")
        val ssMap = linkedMapOf<String, Any?>(
            "type" to "ss", "name" to "测试-SS", "server" to "2.3.4.5",
            "port" to 8388, "cipher" to "aes-256-gcm", "password" to "ss-pass"
        )
        val ssBack = NodeUriParser.parse(LinkConvert.encodeOne(ssMap))
        check("转换：ss 编码往返",
            ssBack["cipher"] == "aes-256-gcm" && ssBack["password"] == "ss-pass")
        val hy2Map = linkedMapOf<String, Any?>(
            "type" to "hysteria2", "name" to "测试-Hy2", "server" to "3.4.5.6",
            "port" to 443, "password" to "hy2-pass", "sni" to "hy2.example.com",
            "obfs" to "salamander", "obfs-password" to "obfs-pass"
        )
        val hy2Back = NodeUriParser.parse(LinkConvert.encodeOne(hy2Map))
        check("转换：hy2 编码往返",
            hy2Back["password"] == "hy2-pass" && hy2Back["obfs"] == "salamander" &&
                hy2Back["obfs-password"] == "obfs-pass")
        val tuicMap = linkedMapOf<String, Any?>(
            "type" to "tuic", "name" to "测试-TUIC", "server" to "4.5.6.7",
            "port" to 443, "uuid" to "33333333-3333-3333-3333-333333333333",
            "password" to "tuic-pass", "congestion-controller" to "bbr"
        )
        val tuicBack = NodeUriParser.parse(LinkConvert.encodeOne(tuicMap))
        check("转换：tuic 编码往返",
            tuicBack["uuid"] == "33333333-3333-3333-3333-333333333333" &&
                tuicBack["congestion-controller"] == "bbr")
        val anytlsMap = linkedMapOf<String, Any?>(
            "type" to "anytls", "name" to "测试-AnyTLS", "server" to "6.7.8.9",
            "port" to 443, "password" to "any-pass", "sni" to "any.example.com"
        )
        val anytlsBack = NodeUriParser.parse(LinkConvert.encodeOne(anytlsMap))
        check("转换：anytls 编码往返",
            anytlsBack["password"] == "any-pass" && anytlsBack["sni"] == "any.example.com")
        val socksMap = linkedMapOf<String, Any?>(
            "type" to "socks5", "name" to "测试-Socks", "server" to "7.8.9.10",
            "port" to 1080, "username" to "user1", "password" to "pass1"
        )
        val socksBack = NodeUriParser.parse(LinkConvert.encodeOne(socksMap))
        check("转换：socks5 编码往返",
            socksBack["username"] == "user1" && socksBack["password"] == "pass1")
        val ttMap = linkedMapOf<String, Any?>(
            "type" to "trusttunnel", "name" to "测试-TT", "server" to "1.1.1.1", "port" to 9443
        )
        val ttEnc = LinkConvert.encodeLinks(listOf(ttMap))
        check("转换：trusttunnel 没有标准分享链接格式，编不出来要记原因",
            ttEnc.links.isEmpty() && ttEnc.failed.size == 1)
        val allMaps = listOf(vlessMap, vmessMap, trojanMap, ssMap, hy2Map, tuicMap, anytlsMap, socksMap)
        val encAll = LinkConvert.encodeLinks(allMaps)
        check("转换：8 个节点一次编完",
            encAll.links.size == 8 && encAll.failed.isEmpty())
        val decAll = LinkConvert.decodeLinks(encAll.links.joinToString("\n"))
        check("转换：编出来的链接能整批解回来",
            decAll.proxies.size == 8 && decAll.skipped.isEmpty())
        val decBad = LinkConvert.decodeLinks("vless://not-a-link\nss://bad")
        check("转换：坏链接进 skipped 不抛异常",
            decBad.proxies.isEmpty() && decBad.skipped.size == 2)
        val subRes = LinkConvert.convertSubscription(subYaml)
        check("转换：convertSubscription 复用订阅解析",
            subRes.proxies.size == 1 && subRes.ignoredKeys.any { it.key == "weird-key" })

        // ============ 5. DelayQueue ============
        val q = DelayQueue.of(listOf("A", "B", "A", " ", "C"))
        check("测速队列：去重保序", q.size() == 3)
        val t1 = q.takeNext()
        check("测速队列：先取 A", t1 != null && t1.name == "A" && t1.phase == DelayQueue.Phase.RUNNING)
        q.markDone(t1)
        check("测速队列：A 完成后阶段 DONE", q.phaseOf("A") == DelayQueue.Phase.DONE)
        val t2 = q.takeNext()
        q.markFailed(t2)
        check("测速队列：B 失败后阶段 FAILED", q.phaseOf("B") == DelayQueue.Phase.FAILED)
        q.cancel()
        check("测速队列：取消后排队的 C 变 CANCELLED",
            q.phaseOf("C") == DelayQueue.Phase.CANCELLED)
        check("测速队列：取消后 takeNext 返回 null", q.takeNext() == null)
        check("测速队列：全部终态后 isFinished", q.isFinished())
        val snap = q.snapshot()
        check("测速队列：快照计数对得上",
            snap.total == 3 && snap.done == 1 && snap.failed == 1 && snap.cancelled == 1)
        val q2 = DelayQueue.of(listOf("X"))
        q2.cancel()
        val tX = q2.takeNext()
        check("测速队列：取消后正在跑的任务不受影响（X 已取消不再取）",
            tX == null && q2.phaseOf("X") == DelayQueue.Phase.CANCELLED)
        val q3 = DelayQueue.of(emptyList())
        check("测速队列：空队列直接 finished", q3.isFinished())

        // ============ 6. MemoryWatchdog ============
        check("看门狗：50+40 正常 OK",
            MemoryWatchdog.evaluate(50, 40).action == MemoryWatchdog.Action.OK)
        check("看门狗：80+40=120 超预算 WARN",
            MemoryWatchdog.evaluate(80, 40).action == MemoryWatchdog.Action.WARN)
        check("看门狗：120+60=180 严重 CRITICAL",
            MemoryWatchdog.evaluate(120, 60).action == MemoryWatchdog.Action.CRITICAL)
        check("看门狗：正好 100 不告警",
            MemoryWatchdog.evaluate(60, 40).action == MemoryWatchdog.Action.OK)
        check("看门狗：正好 150 还是 WARN",
            MemoryWatchdog.evaluate(90, 60).action == MemoryWatchdog.Action.WARN)
        check("看门狗：核心读不到、App 250 兆 WARN（不进 CRITICAL）",
            MemoryWatchdog.evaluate(250, -1).action == MemoryWatchdog.Action.WARN)
        check("看门狗：两边都读不到不误报",
            MemoryWatchdog.evaluate(-1, -1).action == MemoryWatchdog.Action.OK)
        check("看门狗：WARN 文案写清两边数字",
            MemoryWatchdog.evaluate(80, 40).message.contains("80MB") &&
                MemoryWatchdog.evaluate(80, 40).message.contains("40MB"))
        check("看门狗：CRITICAL 文案说不断流",
            MemoryWatchdog.evaluate(120, 60).message.contains("不断流"))
        check("看门狗：安全降内存动作里没有停核心/断流",
            MemoryWatchdog.SAFE_REDUCE_ACTIONS.none { it.contains("stop") || it.contains("kill") })

        // ============ 7. 出口 IP 归属多源回落 ============
        check("归属：源顺序照 FlClash（ip-api 第一）",
            ExitInfo.GEO_SOURCES[0].id == "ip-api" &&
                ExitInfo.GEO_SOURCES[1].id == "country.is" &&
                ExitInfo.GEO_SOURCES[5].id == "geojs.io")
        check("归属：一共 6 个 FlClash 源 + ipinfo 兜底",
            ExitInfo.GEO_SOURCES.size == 7)
        val ipApiJson = "{\"status\":\"success\",\"country\":\"United States\",\"countryCode\":\"US\",\"isp\":\"Cloudflare\",\"org\":\"Cloudflare, Inc.\",\"query\":\"1.2.3.4\"}"
        val r1 = ExitInfo.parseForSource("ip-api", ipApiJson)
        check("归属：ip-api 解析（国家码转中文、IP 掩码）",
            r1.ok && r1.country == "美国" && r1.maskedIp == "1.2.3.*" && r1.org.contains("Cloudflare"))
        val ipApiFail = "{\"status\":\"fail\",\"message\":\"reserved range\",\"query\":\"10.0.0.1\"}"
        check("归属：ip-api status=fail 不算数",
            !ExitInfo.parseForSource("ip-api", ipApiFail).ok)
        val countryIsJson = "{\"ip\":\"8.8.8.8\",\"country\":\"US\"}"
        val r2 = ExitInfo.parseForSource("country.is", countryIsJson)
        check("归属：country.is 解析", r2.ok && r2.country == "美国" && r2.maskedIp == "8.8.8.*")
        val ipSbJson = "{\"ip\":\"9.9.9.9\",\"country_code\":\"DE\",\"country\":\"Germany\",\"organization\":\"Quad9\"}"
        val r3 = ExitInfo.parseForSource("ip.sb", ipSbJson)
        check("归属：ip.sb 解析", r3.ok && r3.country == "德国" && r3.org == "Quad9")
        val ipapiIsJson = "{\"ip\":\"1.1.1.1\",\"location\":{\"country\":\"Australia\",\"country_code\":\"AU\"},\"asn\":{\"org\":\"Cloudflare, Inc.\"}}"
        val r4 = ExitInfo.parseForSource("ipapi.is", ipapiIsJson)
        check("归属：ipapi.is 解析（嵌套 country_code/asn.org）",
            r4.ok && r4.country == "澳大利亚" && r4.org.contains("Cloudflare"))
        val ipqueryJson = "{\"ip\":\"2.2.2.2\",\"location\":{\"country\":\"Japan\",\"country_code\":\"JP\"},\"isp\":{\"org\":\"Example ISP\"}}"
        val r5 = ExitInfo.parseForSource("ipquery.io", ipqueryJson)
        check("归属：ipquery.io 解析", r5.ok && r5.country == "日本" && r5.org == "Example ISP")
        val geojsJson = "{\"ip\":\"3.3.3.3\",\"country_code\":\"SG\",\"country\":\"Singapore\",\"organization\":\"Example Org\"}"
        val r6 = ExitInfo.parseForSource("geojs.io", geojsJson)
        check("归属：geojs.io 解析", r6.ok && r6.country == "新加坡" && r6.org == "Example Org")
        check("归属：空 JSON 解析失败", !ExitInfo.parseForSource("ip-api", "").ok)
        // fetchMulti：第一个源挂了、第二个通
        val fakeFetcher: (String, String) -> String? = { url, _ ->
            when {
                url.contains("ip-api.com") -> null
                url.contains("api.country.is") -> countryIsJson
                else -> null
            }
        }
        val rm = ExitInfo.fetchMulti(null, 0, 1000, fakeFetcher)
        check("归属：fetchMulti 回落到第二个源",
            rm.ok && rm.country == "美国" && rm.maskedIp == "8.8.8.*")
        val rmNone = ExitInfo.fetchMulti(null, 0, 1000) { _, _ -> null }
        check("归属：fetchMulti 全挂返回 ok=false", !rmNone.ok)
        check("归属：新源都在 NetGuard 白名单",
            NetGuard.isAllowed("ip-api.com") && NetGuard.isAllowed("api.country.is") &&
                NetGuard.isAllowed("api.ip.sb") && NetGuard.isAllowed("api.ipapi.is") &&
                NetGuard.isAllowed("api.ipquery.io") && NetGuard.isAllowed("get.geojs.io"))

        // ============ 10. 更新兜底文案 ============
        check("更新：CURRENT_VERSION 已升到 2.7.5",
            AppUpdate.CURRENT_VERSION == "2.7.5")
        check("更新：下好后文案是“点一下安装”且带 tag",
            AppUpdate.installReadyText("v2.3.7") == "新版 v2.3.7 已下好，点一下安装")
        check("更新：release 页链接用 tag 变量拼",
            AppUpdate.releasePageUrl("v2.3.7") ==
                "https://github.com/chendiedie95/jc-clash/releases/tag/v2.3.7")
        check("更新：装不上文案给 release 页链接",
            AppUpdate.manualDownloadText("v2.3.7").contains("releases/tag/v2.3.7") &&
                AppUpdate.manualDownloadText("v2.3.7").contains("手动下载"))
        check("更新：失败文案含原因 + 手动下载链接",
            AppUpdate.installFailedText("v2.3.7", "验签失败").contains("验签失败") &&
                AppUpdate.installFailedText("v2.3.7", "验签失败").contains("releases/tag/v2.3.7"))
        check("更新：回落链顺序没动（jsDelivr @master 优先）",
            AppUpdate.downloadSources("v2.3.7")[0].contains("cdn.jsdelivr.net") &&
                AppUpdate.downloadSources("v2.3.7")[0].contains("@master"))

        println("V237: passed=$passed failed=$failed")
        if (failed > 0) {
            System.exit(1)
        }
    }
}
