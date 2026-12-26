package com.jcclash

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * v2.3.4 追加单测：32 项新功能 + 2 并入项 + 5 视觉项，每项至少一条覆盖。
 * 用法：java -Djava.net.preferIPv4Stack=true -cp ... com.jcclash.V234PlusTest
 * （MCP/LanSync 回环真连要强制 IPv4，同 SubFetcherAuthTest 的原因。）
 */
object V234PlusTest {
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
        val dir = File("test/out/v234plus-tmp").apply { mkdirs() }
        val nodes = listOf("节点A", "节点B", "节点C")
        val proxies = listOf(
            mapOf<String, Any?>("name" to "节点A", "type" to "vless", "server" to "a.example.com", "port" to 443),
            mapOf<String, Any?>("name" to "节点B", "type" to "hysteria2", "server" to "a.example.com", "port" to 443),
            mapOf<String, Any?>("name" to "节点C", "type" to "vless", "server" to "c.example.com", "port" to 443)
        )

        // ---- ① MCP 服务 ----
        check("MCP 端口越界回落默认", McpServer.clampPort(80) == McpServer.DEFAULT_PORT)
        check("MCP 端口合法保留", McpServer.clampPort(18081) == 18081)
        check("MCP 取节点名", McpServer.extractNode("node=节点A", null) == "节点A")
        check("MCP 工具列表含查节点", McpServer.toolsListJson().contains("list_nodes"))
        val mcpCall = McpServer.routeMcpCall(
            "{\"method\":\"tools/call\",\"name\":\"get_status\"}",
            { "{\"running\":true}" }, { "[]" }, { "{}" }, { false }
        )
        check("MCP tools/call 查状态", mcpCall.second.contains("running"))
        val mcpBad = McpServer.routeMcpCall(
            "{\"method\":\"tools/list\"}",
            { "{}" }, { "[]" }, { "{}" }, { false }
        )
        check("MCP 不支持的方法报错", mcpBad.first == -32601)
        // 回环真连：起服务 GET /status
        val provider = object : McpServer.Provider {
            override fun statusJson() = "{\"running\":true,\"node\":\"节点A\"}"
            override fun nodesJson() = "[\"节点A\"]"
            override fun diagnosisJson() = "{}"
            override fun connectionsJson() = "[]"
            override fun switchNode(name: String) = name == "节点A"
        }
        val mcp = McpServer(18181, provider)
        var mcpLive = false
        var mcpPostOk = false
        if (mcp.start()) {
            try {
                Thread.sleep(200)
                val conn = URL("http://127.0.0.1:18181/status").openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                mcpLive = conn.responseCode == 200 &&
                    conn.inputStream.bufferedReader().readText().contains("节点A")
                // POST /mcp，body 里带中文节点名：Content-Length 是字节数，
                // 服务端按字符读会死等到超时——这条就是回归测试。
                val post = URL("http://127.0.0.1:18181/mcp").openConnection() as HttpURLConnection
                post.requestMethod = "POST"
                post.connectTimeout = 3000
                post.readTimeout = 3000
                post.doOutput = true
                post.setRequestProperty("Content-Type", "application/json")
                val body = "{\"method\":\"tools/call\",\"name\":\"switch_node\",\"node\":\"节点A\"}"
                    .toByteArray(Charsets.UTF_8)
                post.outputStream.use { it.write(body) }
                mcpPostOk = post.responseCode == 200
            } catch (e: Exception) {
                mcpLive = false
                mcpPostOk = false
            } finally {
                mcp.stop()
            }
        }
        check("MCP 回环真连 /status", mcpLive)
        check("MCP 中文 body POST 不超时", mcpPostOk)

        // ---- ② 智能策略组进阶 ----
        val siteRules = SmartGroups.parseSiteRules("example.com|节点A\n*.bilibili.com|节点B")
        check("网站规则解析", siteRules.size == 2)
        check("按网站选节点最长后缀", SmartGroups.nodeForDomain(siteRules, "www.example.com") == "节点A")
        check("按网站选节点无匹配为空", SmartGroups.nodeForDomain(siteRules, "other.com") == null)
        check("网站规则转配置", SmartGroups.siteRuleToConfig(siteRules[0]).contains("DOMAIN-SUFFIX"))
        check("连续 3 次慢就搬家", SmartGroups.shouldMigrateBySpeed(listOf(100L, 80L, 90L), 1000L))
        check("只慢 1 次不搬家", !SmartGroups.shouldMigrateBySpeed(listOf(5000L, 100L, 90L), 1000L))
        check("搬家挑最快节点", SmartGroups.pickMigrationTarget(
            "节点A", mapOf("节点B" to 50_000_000L, "节点C" to 10_000_000L), mapOf("节点B" to 100, "节点C" to 200)
        ) == "节点B")
        check("按站点挑最快", SmartGroups.pickFastestForSite(mapOf("节点A" to 300, "节点B" to 90)) == "节点B")
        val siteCache = mapOf(
            "example.com" to mapOf("节点A" to Pair(120, 1000L), "节点B" to Pair(90, 1000L))
        )
        check("站点缓存挑最快", SmartGroups.cachedSiteNode(siteCache, "example.com", 2000L, 5 * 60 * 1000L) == "节点B")
        check("站点缓存过期不用", SmartGroups.cachedSiteNode(siteCache, "example.com", 1000L + 10 * 60 * 1000L, 5 * 60 * 1000L) == null)

        // ---- ③ 延迟超时自动重测一次 ----
        var probeCount = 0
        val retried = DelayTester.testDelayDetailedWithRetry("节点A", "https://example.com", 1000) { _, _, _ ->
            probeCount++
            if (probeCount == 1) DelayTester.DelayResult(-1, DelayTester.Method.HTTP, DelayTester.FailReason.NODE_TIMEOUT)
            else DelayTester.DelayResult(120, DelayTester.Method.HTTP, DelayTester.FailReason.NONE)
        }
        check("超时重测一次后通", retried.ok() && retried.retried && probeCount == 2)
        val stillFail = DelayTester.testDelayDetailedWithRetry("节点A", "https://example.com", 1000) { _, _, _ ->
            DelayTester.DelayResult(-1, DelayTester.Method.HTTP, DelayTester.FailReason.NODE_TIMEOUT)
        }
        check("两次都超时才报不通", !stillFail.ok() && stillFail.retried)

        // ---- ④ 从连接记录直接建规则 ----
        check("主域名识别", ConnRuleBuilder.mainDomain("sub.example.com") == "example.com")
        check("主域名识别二级后缀", ConnRuleBuilder.mainDomain("www.example.co.uk") == "example.co.uk")
        check("IP 识别", ConnRuleBuilder.isIp("1.2.3.4"))
        val sug = ConnRuleBuilder.suggestions("sub.example.com", "节点A", "节点A")
        check("规则建议含整站", sug.any { it.rule.contains("DOMAIN-SUFFIX,example.com") })
        check("规则建议含 IP-CIDR", ConnRuleBuilder.suggestions("1.2.3.4", "节点A", "节点A")
            .any { it.rule.contains("IP-CIDR") })
        check("规则校验通过", ConnRuleBuilder.validateRule("DOMAIN-SUFFIX,example.com,节点A") == null)
        check("规则校验坏规则报错", ConnRuleBuilder.validateRule("乱写") != null)

        // ---- ⑤ 订阅分享成二维码 ----
        check("订阅链接校验通过", SubQr.validateSubUrl("https://example.com/sub?token=abc") == null)
        check("订阅链接空报错", SubQr.validateSubUrl("") != null)
        check("订阅超长报错", SubQr.validateSubUrl("https://example.com/" + "x".repeat(2000)) != null)
        check("订阅二维码可编码", QrScan.encode("https://example.com/sub", 200) != null)
        check("超大内容编不下返回空", QrScan.encode("x".repeat(3000), 200) == null)
        check("订阅 payload 就是链接本身", SubQr.payloadFor("https://example.com/sub") == "https://example.com/sub")

        // ---- ⑥ 内置带宽测试 iperf3 ----
        val clientArgs = BandwidthTest.clientArgs("1.2.3.4", 5201, 10, false, false)
        check("iperf3 客户端参数", clientArgs.contains("-c") && clientArgs.contains("-J") && clientArgs.contains("1.2.3.4"))
        val udpArgs = BandwidthTest.clientArgs("1.2.3.4", 5201, 10, true, true)
        check("iperf3 UDP 下载参数", udpArgs.contains("-u") && udpArgs.contains("-R"))
        check("iperf3 服务端参数", BandwidthTest.serverArgs(5201).contains("-s"))
        val iperfJson = "{\"end\":{\"sum_received\":{\"bits_per_second\":123456789.0,\"lost_percent\":0.5,\"jitter_ms\":1.2},\"sum_sent\":{\"bits_per_second\":98765432.0}}}"
        val bw = BandwidthTest.parseJsonResult(iperfJson, "down")
        check("iperf3 JSON 解析下行", bw.downMbps > 100 && bw.downMbps < 130)
        check("iperf3 哈希是 64 位", BandwidthTest.IPERF3_SHA256.length == 64)
        val badBin = File(dir, "bad-iperf3").apply { writeText("not a binary") }
        check("iperf3 坏文件验不过", !BandwidthTest.verifyBinary(badBin))
        check("iperf3 测速换算", BandwidthTest.computeMbps(1250000L, 1000L) == 10.0)
        check("iperf3 空结果报错", !BandwidthTest.parseJsonResult(null, "down").ok())

        // ---- ⑦ 按流量阈值自动切节点 ----
        check("阈值越界截断", TrafficThreshold.clampThresholdMb(999999L) == TrafficThreshold.MAX_THRESHOLD_MB)
        check("阈值到了就切", TrafficThreshold.shouldSwitch(600L * 1024 * 1024, 500L))
        check("阈值没到不切", !TrafficThreshold.shouldSwitch(100L * 1024 * 1024, 500L))
        check("阈值 0 是关", !TrafficThreshold.shouldSwitch(Long.MAX_VALUE, 0L))
        check("阈值切到用量最少的", TrafficThreshold.pickNext(
            "节点A", mapOf("节点A" to 900L, "节点B" to 100L, "节点C" to 200L)
        ) == "节点B")

        // ---- ⑧ 每代理单独指定 DNS ----
        val perProxy = CustomDns.parsePerProxy("节点A|DOH|https://dns.example.com/dns-query\n节点B|PLAIN|8.8.8.8")
        check("每代理 DNS 解析", perProxy["节点A"]?.kind == CustomDns.Kind.DOH)
        check("每代理 DNS 存取往返", CustomDns.parsePerProxy(CustomDns.perProxyToStored(perProxy)).size == 2)
        val globalDns = CustomDns.fromPrefs("PLAIN", "1.1.1.1")
        check("节点专属 DNS 优先于全局", CustomDns.resolveFor("节点A", perProxy, globalDns)?.kind == CustomDns.Kind.DOH)
        check("没专属就用全局", CustomDns.resolveFor("节点C", perProxy, globalDns)?.servers?.contains("1.1.1.1") == true)

        // ---- ⑨ 通知栏实时速度 ----
        check("速率格式化 B/s", SpeedMeter.formatRate(500) == "500 B/s")
        check("速率格式化 KB/s", SpeedMeter.formatRate(2048).contains("KB/s"))
        check("速率换算", SpeedMeter.rateFrom(0, 0, 0, 1000, 2000, 1000).downBps == 2000L)
        check("累计倒退不算负", SpeedMeter.rateFrom(5000, 5000, 0, 100, 200, 1000).downBps >= 0)
        val meter = SpeedMeter()
        meter.sample(0, 0, 1000)
        val rates = meter.sample(1000, 2000, 2000)
        check("速率采样平滑", rates.upBps > 0 && rates.downBps > 0)

        // ---- ⑩ 长按图标快捷方式 ----
        val dyn = AppShortcuts.buildDynamic(listOf("节点A", "节点B", "节点C", "节点D"))
        check("动态快捷方式最多 3 条", dyn.size == 3)
        check("动态快捷方式去重", AppShortcuts.buildDynamic(listOf("节点A", "节点A")).size == 1)
        check("动态快捷方式跳过自动选择", AppShortcuts.buildDynamic(listOf("自动选择")).isEmpty())
        check("静态快捷方式 id", AppShortcuts.ID_TOGGLE == "shortcut_toggle" && AppShortcuts.ID_SWITCH == "shortcut_switch")

        // ---- 追加① 泄漏/解锁健康卡 ----
        val ipPair = LeakCheck.parseIpApi("{\"status\":\"success\",\"countryCode\":\"US\",\"query\":\"1.2.3.4\"}")
        check("ip-api 解析", ipPair.first == "1.2.3.4" && ipPair.second == "US")
        check("CF trace 解析", LeakCheck.parseCfTrace("fl=1\nloc=JP\n") == "JP")
        check("Google 重定向解析", LeakCheck.parseGoogleRedirect("https://www.google.co.jp/") == "JP")
        check("YouTube 地区解析", LeakCheck.parseYoutubeCountry("{\"countryCode\":\"HK\"}") == "HK")
        check("国家名中文", LeakCheck.countryName("US") == "美国")
        val leakReport = LeakCheck.buildReport(
            "1.2.3.4", "US", "JP", false, mapOf("Google" to "US", "YouTube" to "JP")
        )
        check("IP 与 DNS 地区对不上报问题", leakReport.issues.isNotEmpty())
        val leakOk = LeakCheck.buildReport(
            "1.2.3.4", "US", "US", false, mapOf("Google" to "US")
        )
        check("地区一致没问题", leakOk.healthy())

        // ---- 追加② 稳字优先故障切换 ----
        val tracker = StableFailover.Tracker()
        check("失败 1 轮不切", !tracker.record(false, 1000L))
        check("失败 2 轮不切", !tracker.record(false, 2000L))
        check("失败 3 轮才切", tracker.record(false, 3000L))
        check("成功一次清零", !tracker.record(true, 4000L) && tracker.consecutiveFails == 0)
        check("切过去不自动切回", !StableFailover.shouldSwitchBack())

        // ---- 追加③ 按站点智能选节点（见② SmartGroups 的 cachedSiteNode） ----
        check("站点缓存最快节点", SmartGroups.cachedSiteNode(
            mapOf("bilibili.com" to mapOf("节点A" to Pair(300, 1000L), "节点B" to Pair(80, 1000L))),
            "bilibili.com", 2000L, 5 * 60 * 1000L
        ) == "节点B")

        // ---- 追加④ 场景预设 ----
        val gameCfg = ScenePresets.configFor(ScenePresets.presetFrom("game"))
        check("游戏预设开加速", gameCfg.gameBoost)
        val lockCfg = ScenePresets.configFor(ScenePresets.presetFrom("anti_block"))
        check("抗封锁预设用 DoH", lockCfg.dnsKind == "DOH")
        check("均衡预设不过分", ScenePresets.configFor(ScenePresets.presetFrom("balanced")).mode == "rule")

        // ---- 追加⑤ 链式代理 ----
        check("链校验 2 节点通过", ProxyChain.validate(listOf("节点A", "节点B"), nodes).isEmpty())
        check("链 1 节点报错", ProxyChain.validate(listOf("节点A"), nodes).isNotEmpty())
        check("链重复节点报错", ProxyChain.validate(listOf("节点A", "节点A"), nodes).isNotEmpty())
        check("链 9 节点报错", ProxyChain.validate((1..9).map { "节点$it" }, nodes).isNotEmpty())
        val overrides = ProxyChain.overrides(listOf("节点A", "节点B", "节点C"))
        check("链 dialer-proxy 覆盖", overrides["节点A"] == "节点B" && overrides["节点B"] == "节点C" && !overrides.containsKey("节点C"))
        check("链延迟估算求和", ProxyChain.estimateDelayMs(listOf("节点A", "节点B"), mapOf("节点A" to 100, "节点B" to 200)) == 300)

        // ---- 追加⑥ 时区/语言对齐出口 + WebRTC ----
        check("美国时区", ExitAlign.timezoneFor("US") == "America/New_York")
        check("日本语言", ExitAlign.languageFor("JP") == "ja-JP")
        check("TUN 下 WebRTC 风险低", ExitAlign.webrtcRisk(true).contains("低"))
        check("对齐摘要含国家", ExitAlign.alignSummary("JP", false).contains("日本"))

        // ---- 追加⑦ 规则路径可视化 ----
        val traceText = RuleTrace.displayText("www.example.com", "DOMAIN-SUFFIX,example.com,节点A", "节点A")
        check("规则路径含箭头", traceText.contains("→") && traceText.contains("example.com"))

        // ---- 追加⑧ 切换节点不断流 ----
        check("没核心时切换失败不崩", !SeamlessSwitch.trySwitch("节点A", 19090, 500))

        // ---- 追加⑨ 测速结果持久化 30 天 ----
        val now = System.currentTimeMillis()
        DelayArchive.record(dir, "节点A", 120, now)
        check("测速缓存读回", DelayArchive.cached(dir, "节点A", now) == 120)
        check("测速缓存过期读不到", DelayArchive.cached(dir, "节点A", now, 1000L) == null ||
            DelayArchive.cached(dir, "节点A", now + 2000L, 1000L) == null)
        check("测速历史有记录", DelayArchive.history(dir, "节点A", now).isNotEmpty())
        DelayArchive.record(dir, "节点B", 90, now - 31L * 24 * 3600 * 1000)
        check("31 天前的记录被清掉", DelayArchive.history(dir, "节点B", now).isEmpty())

        // ---- 追加⑩ SSID 自动开关 ----
        check("到家关代理", SsidAuto.desiredState("家里WiFi", listOf("家里WiFi"), true, true, true, 0L, 1000L) == false)
        check("出门开代理", SsidAuto.desiredState("咖啡店", listOf("家里WiFi"), true, true, false, 0L, 1000L) == true)
        check("刚手动点过不翻", SsidAuto.desiredState("家里WiFi", listOf("家里WiFi"), true, true, true, 1000L, 2000L) == null)
        check("SSID 去引号忽略大小写", SsidAuto.parseSsids("\"家里wifi\"\n") == listOf("家里wifi"))

        // ---- 追加⑪ 订阅更新差异预览 ----
        val diff = SubDiff.diff(listOf("节点A", "节点B"), listOf("节点B", "节点C"))
        check("差异新增", diff.added == listOf("节点C"))
        check("差异删除", diff.removed == listOf("节点A"))
        check("差异预览文本", diff.previewText().contains("新增") && diff.previewText().contains("节点C"))
        check("更新失败保留旧缓存", SubDiff.shouldKeepOld(false))
        check("更新成功不用保留", !SubDiff.shouldKeepOld(true))

        // ---- 追加⑫ 节点收藏/备注/搜索 ----
        var notesMap = NodeNotes.setNote(emptyMap(), "节点A", "主力")
        check("备注存取", NodeNotes.parseNotes(NodeNotes.notesToStored(notesMap))["节点A"] == "主力")
        check("备注搜索", NodeNotes.search(nodes, notesMap, "主力") == listOf("节点A"))
        check("名字搜索", NodeNotes.search(nodes, notesMap, "节点B") == listOf("节点B"))
        check("拖拽改优先级", NodeNotes.movePriority(nodes, 0, 2) == listOf("节点B", "节点C", "节点A"))

        // ---- 追加⑬ 3D 地球选节点 ----
        check("美国经纬度", GlobeMath.latLonFor("US")?.first == 39.0)
        check("未知国家没坐标", GlobeMath.latLonFor("XX") == null)
        check("本初子午线在正面", GlobeMath.project(0.0, 0.0, 0.0).front)
        check("美国在 rotY=0 时在背面", !GlobeMath.project(39.0, -98.0, 0.0).front)
        check("转 180 度后美国到正面", GlobeMath.project(39.0, -98.0, 180.0).front)
        val rotated = GlobeMath.rotateY(1.0, 0.0, 0.0, 90.0)
        check("绕 Y 轴转 90 度", Math.abs(rotated.third - (-1.0)) < 0.01)

        // ---- 追加⑭ 游戏启动提示加直连规则 ----
        check("游戏包名识别", GameRulePrompt.looksLikeGame("com.tencent.tmgp.sgame"))
        check("普通 App 不识别成游戏", !GameRulePrompt.looksLikeGame("com.example.chat"))
        check("没给 UsageStats 权限不弹", !GameRulePrompt.shouldPrompt("com.tencent.tmgp.sgame", emptySet(), emptySet(), false))
        check("游戏提示条件满足就弹", GameRulePrompt.shouldPrompt("com.tencent.tmgp.sgame", emptySet(), emptySet(), true))
        check("直连规则生成", GameRulePrompt.directRuleFor("com.tencent.tmgp.sgame") ==
            "PROCESS-NAME,com.tencent.tmgp.sgame,DIRECT")

        // ---- 再追加① 订阅合并/过滤/重写 ----
        val f = SubRewrite.Filter(setOf("vless"), emptySet(), "", emptySet())
        val filtered = SubRewrite.filter(proxies, f)
        check("按协议过滤", filtered.size == 2)
        check("按地区过滤", SubRewrite.filter(proxies, SubRewrite.Filter(emptySet(), setOf("JP"), "", emptySet())).isEmpty())
        val renamed = SubRewrite.rewriteNames(proxies, "机场-")
        check("重命名加前缀", SubRewrite.protocolOf(renamed[0]) == "vless" &&
            (renamed[0]["name"] as? String)?.startsWith("机场-") == true)
        check("重写摘要", SubRewrite.summaryText(3, 2, 2).contains("3"))

        // ---- 再追加② 协议级故障转移 ----
        check("协议优先级 Hy2 高于 VLESS", ProtocolFailover.protocolPriority("hysteria2") < ProtocolFailover.protocolPriority("vless"))
        val sameServer = ProtocolFailover.sameServerCandidates("节点A", proxies)
        check("同服务器候选", sameServer == listOf("节点B"))
        val fallback = ProtocolFailover.pickFallback(
            "节点A", proxies, listOf(
                AutoFailover.Candidate("节点B", 100),
                AutoFailover.Candidate("节点C", 200)
            )
        )
        check("协议级先换协议", fallback.first == "节点B" && fallback.second)

        // ---- 再追加③ 内存数字公开 ----
        val fakeStatus = "Name:\tcom.jcclash\nVmRSS:\t  123456 kB\n"
        check("VmRSS 解析", MemStats.parseVmRssMb(fakeStatus) == 120)
        check("内存显示文本", MemStats.displayText(MemStats.Reading(120, -1)).contains("120"))
        check("本机内存读得到", MemStats.readSelfMb() > 0)

        // ---- 再追加④ 系统代理/TUN 双模式 ----
        check("代理模式解析", ProxyMode.modeFrom("proxy") == ProxyMode.Mode.PROXY)
        check("TUN 模式解析", ProxyMode.modeFrom("tun") == ProxyMode.Mode.TUN)
        check("本机代理端口 7890", ProxyMode.LOCAL_PORT == 7890 && ProxyMode.proxyAddressText().contains("7890"))

        // ---- 再追加⑤ 本地网络卡 ----
        val routeText = "Iface\tDestination\tGateway\tFlags\nwlan0\t00000000\t0100000A\t0003\nwlan0\t0000000A\t00000000\t0001\n"
        check("网关解析", NetInfo.parseGateway(routeText) == "10.0.0.1")
        check("小端 IP 解析", NetInfo.hexLeToIp("0100000A") == "10.0.0.1")
        val prevSnap = NetInfo.Snapshot("家里WiFi", "192.168.1.2", "192.168.1.1", "8.8.8.8", "WIFI")
        val curSnap = NetInfo.Snapshot("咖啡店", "192.168.0.5", "192.168.0.1", "8.8.8.8", "WIFI")
        check("网络变化提醒", NetInfo.changeNotice(prevSnap, curSnap)?.contains("咖啡店") == true)
        check("网络没变不提醒", NetInfo.changeNotice(prevSnap, prevSnap) == null)

        // ---- 再追加⑥ 日志面板 ----
        val logFile = File(dir, "test.log").apply {
            writeText((1..10).joinToString("\n") { "2026-12-21 10:00:0$it [INFO] 第 ${it} 行" })
        }
        check("日志只取尾部 200 行", LogPanel.tailLines(logFile, 200).size == 10)
        check("日志关键词筛选", LogPanel.filter(LogPanel.tailLines(logFile, 200), "第 3 行").size == 1)
        val redacted = LogPanel.redactLine("订阅 https://example.com/sub?token=abc123 失败")
        check("日志脱敏只留域名", redacted.contains("example.com") && !redacted.contains("abc123"))
        check("日志分享截断", LogPanel.shareText(List(500) { "x".repeat(100) }).length <= LogPanel.MAX_SHARE_CHARS)

        // ---- 再追加⑦ Bento 自由拼卡片主页（数据层 + 视觉层） ----
        val bentoDefault = BentoHome.visibleCards(null)
        check("Bento 默认 6 张卡", bentoDefault.size == 6)
        check("Bento 实时速率默认宽卡", bentoDefault.first { it.id == "speed" }.wide)
        val bentoStored = BentoHome.prefsToStored(
            mapOf("switch" to true, "speed" to true),
            mapOf("switch" to 1, "speed" to 0),
            mapOf("speed" to true)
        )
        check("Bento 4 字段存取往返", BentoHome.visibleCards(bentoStored).firstOrNull()?.id == "speed")
        check("Bento 旧 3 字段照样读", BentoHome.visibleCards(
            "switch|1|0\nspeed|1|1\ntraffic_today|0|2\nnode|0|3\ndelay|0|4\nsub|0|5"
        ).size == 2)
        check("Bento 拖动换顺序", BentoHome.move(bentoDefault, 0, 1)[0].id == bentoDefault[1].id)

        // ---- 再追加⑧ 节点地图 + 拖拽规则编辑器（数据层 + 视觉层） ----
        val mapNodes = NodeMap.buildMapNodes(
            nodes, listOf(ProxyGroups.GroupDef("最快组", ProxyGroups.Type.URL_TEST, listOf("节点A")))
        )
        check("节点地图建模", mapNodes.size == 3 && mapNodes[0].group == "最快组")
        check("节点地图有坐标占比", NodeMap.locatedPct(mapNodes) >= 0)
        val ruleItem = NodeMap.parseRule("DOMAIN-SUFFIX,example.com,节点A")
        check("规则解析", ruleItem?.type == "DOMAIN-SUFFIX" && ruleItem?.target == "节点A")
        check("规则坏行解析为空", NodeMap.parseRule("乱写") == null)
        val rules = NodeMap.parseRules(listOf("DOMAIN-SUFFIX,a.com,节点A", "DOMAIN,b.com,节点B"))
        check("规则拖动换优先级", NodeMap.moveRule(rules, 0, 1)[0].match == "b.com")
        check("规则写回文本", NodeMap.rulesToText(rules).size == 2)

        // ---- 并入① 规则数据 Loyalsoldier + meta-rules-dat + lite ----
        val lite = RuleSources.liteRules()
        check("lite 规则只有 CN/JP 分类", lite.filter { it.startsWith("GEO") }
            .all { it.contains(",CN,") || it.contains(",JP,") })
        check("lite 规则含 CN 直连", lite.contains("GEOSITE,CN,DIRECT"))
        check("lite 规则含 JP 走代理", lite.contains("GEOSITE,JP,PROXY"))
        check("规则源下载地址是 GitHub", RuleSources.sourceById("meta").geositeUrl().contains("github.com"))
        check("规则源默认 meta", RuleSources.sourceById(null).id == "meta")

        // ---- 并入② 配置云同步：局域网同步（iCloud 安卓没有，不做） ----
        check("局域网同步拒 127", LanSync.validateTarget("127.0.0.1", 18082) != null)
        check("局域网同步接受内网 IP", LanSync.validateTarget("192.168.1.5", 18082) == null)
        val payload = LanSync.Payload(
            "JCGo", listOf("https://example.com/sub"), "节点A", "rule", "", System.currentTimeMillis()
        )
        val payloadJson = LanSync.toJson(payload)
        check("局域网同步 JSON 往返", LanSync.fromJson(payloadJson)?.selectedNode == "节点A")
        var received: LanSync.Payload? = null
        val lanServer = LanSync.Server("127.0.0.1", 18182) { p ->
            received = p
            "ok"
        }
        var lanLive = false
        if (lanServer.start()) {
            try {
                Thread.sleep(200)
                // 注意：push() 会拒 127.*（validateTarget），回环测试直接 POST
                // 到 /sync，测的是 Server 端的接包 + 解析；push 本身的
                // 局域网 IP 校验已由上面 validateTarget 两条覆盖。
                val conn = URL("http://127.0.0.1:18182/sync").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val body = payloadJson.toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                Thread.sleep(200)
                lanLive = code == 200 && received?.selectedNode == "节点A"
            } catch (e: Exception) {
                lanLive = false
            } finally {
                lanServer.stop()
            }
        }
        check("局域网同步回环真推", lanLive)

        // ---- 智能配置：网站规则 + 链式 + 每节点 DNS 一起生成 ----
        val smartCfg = ConfigGen.buildConfigFull(
            proxies, "rule", false, false, emptyList(), emptyList(), null,
            listOf(SmartGroups.SiteRule("example.com", "节点A")),
            emptyList(),
            ProxyChain.overrides(listOf("节点A", "节点B")),
            CustomDns.fromPrefs("DOH", "https://dns.cloudflare.com/dns-query")
        )
        check("智能配置含网站规则", smartCfg.contains("DOMAIN-SUFFIX,example.com,节点A"))
        check("智能配置含链式 dialer-proxy", smartCfg.contains("dialer-proxy"))
        check("智能配置含 DoH", smartCfg.contains("dns.cloudflare.com"))

        // ---- 视觉① 液态玻璃 ----
        check("玻璃默认轻量", GlassKit.modeFrom(null) == GlassKit.Mode.LIGHT)
        check("玻璃关", GlassKit.modeFrom("off") == GlassKit.Mode.OFF)
        check("玻璃光斑轻量有透明度", GlassKit.blobAlphas(GlassKit.Mode.LIGHT)[0] > 0f)
        check("玻璃关没光斑", GlassKit.blobAlphas(GlassKit.Mode.OFF)[0] == 0f)
        check("玻璃浅色卡片半透明", GlassKit.cardFill(false) == GlassKit.CARD_LIGHT)

        // ---- 视觉② 主题换肤 ----
        val pink = BeautyKit.skinOrDefault("pink")
        check("樱花粉主色", pink.accent == "#EC4899")
        check("樱花粉底渐变", pink.bgTop == "#FFE9F1" && pink.bgBottom == "#FFE4EE")
        val green = BeautyKit.skinOrDefault("green")
        check("墨绿主色", green.accent == "#34D399")
        val purple = BeautyKit.skinOrDefault("purple")
        check("暗夜紫主色", purple.accent == "#A78BFA")
        check("皮肤解析失败回默认蓝", BeautyKit.skinOrDefault("不存在").id == "blue")

        if (failed > 0) {
            println("V234PlusTest: $passed 通过，$failed 失败")
            kotlin.system.exitProcess(1)
        } else {
            println("V234PlusTest: 全部 $passed 项通过")
        }
    }
}
