package com.jcclash

import java.io.File

/**
 * v2.3.4 单测：37 项每项至少一条覆盖。
 * 用法：java -cp ... com.jcclash.V234Test
 */
object V234Test {
    private var passed = 0
    private var failed = 0

    private fun check(name: String, cond: Boolean) {
        if (cond) { passed++; println("PASS: $name") }
        else { failed++; println("FAIL: $name") }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File("test/out/v234-tmp").apply { mkdirs() }
        val nodes = listOf("节点A", "节点B", "节点C")

        // ---- 功能 1：策略组 ----
        val g = ProxyGroups.GroupDef("最快组", ProxyGroups.Type.URL_TEST, nodes)
        check("策略组校验通过", ProxyGroups.validate(g, nodes).isEmpty())
        check("策略组空成员报错", ProxyGroups.validate(
            ProxyGroups.GroupDef("空组", ProxyGroups.Type.SELECT, emptyList()), nodes).isNotEmpty())
        check("策略组与内置组重名报错", ProxyGroups.validate(
            ProxyGroups.GroupDef("PROXY", ProxyGroups.Type.SELECT, nodes), nodes).isNotEmpty())
        val gm = ProxyGroups.toYamlMap(ProxyGroups.GroupDef(
            "均衡组", ProxyGroups.Type.LOAD_BALANCE, nodes, strategy = "round-robin"))
        check("负载均衡组转 YAML", gm["type"] == "load-balance" && gm["strategy"] == "round-robin")
        check("策略组类型解析", ProxyGroups.typeFrom("fallback") == ProxyGroups.Type.FALLBACK)
        val stored = ProxyGroups.toStored(listOf(g))
        check("策略组存取往返", ProxyGroups.parseStored(stored, nodes).size == 1 &&
            ProxyGroups.parseStored(stored, nodes)[0].name == "最快组")
        check("策略组坏行跳过", ProxyGroups.parseStored(
            "坏行\n最快组|url-test|节点A", nodes).size == 1)
        check("自定义 DNS prefs 读回", CustomDns.fromPrefs(
            "DOH", "https://dns.example.com/dns-query")?.kind == CustomDns.Kind.DOH)
        check("自定义 DNS prefs 空返回空", CustomDns.fromPrefs(null, null) == null)
        val cfgGroups = ConfigGen.buildConfigWithGroups(
            listOf(mapOf<String, Any?>("name" to "节点A", "type" to "vless")),
            "rule", false, true, emptyList(),
            listOf(ProxyGroups.GroupDef("最快组", ProxyGroups.Type.URL_TEST, listOf("节点A"))), null)
        check("配置含自建策略组", cfgGroups.contains("最快组") && cfgGroups.contains("type: url-test"))
        check("配置默认 DNS 不变", cfgGroups.contains("1.1.1.1"))

        // ---- 功能 2：定时自动测速 ----
        check("定时测速首次应跑", AutoOps.shouldSpeedTest(true, true, true, 0L, 1000L, 1))
        check("定时测速非 Wi-Fi 不跑", !AutoOps.shouldSpeedTest(true, true, false, 0L, 1000L, 1))
        check("定时测速未到间隔不跑", !AutoOps.shouldSpeedTest(true, false, true, 1000L, 1000L + 30L * 60 * 1000, 1))
        check("定时测速挑最快", AutoOps.pickFastest(mapOf("A" to 120, "B" to -1, "C" to 300)) == "A")
        check("定时测速全不通返回空", AutoOps.pickFastest(mapOf("A" to -1)) == null)

        // ---- 功能 3：延迟走势图 ----
        HistoryReports.recordDelay(dir, "节点A", 120, 1700000000000L)
        HistoryReports.recordDelay(dir, "节点A", 180, 1700000000000L)
        val series = HistoryReports.dailyAvg(dir, "节点A", 1700000000000L)
        check("延迟走势 7 天", series.size == 7)
        check("延迟走势当天均值 150", series.last().second == 150)
        check("走势字符", HistoryReports.sparkline(listOf(100, 200, null, 300)).length == 4)

        // ---- 功能 4：规则订阅自动更新 ----
        check("规则更新 24 小时后应查", SyncShare.shouldCheckGeo(0L, 1000L))
        check("规则更新未到 24 小时不查", !SyncShare.shouldCheckGeo(1000L, 1000L + 3600 * 1000))
        check("规则有新版才更新", SyncShare.geoNeedsUpdate("20261220", "20261221"))
        check("规则同版不更新", !SyncShare.geoNeedsUpdate("20261221", "20261221"))
        check("规则下载地址", SyncShare.geoReleaseUrl("20261221", "geosite.dat")
            .contains("meta-rules-dat"))

        // ---- 功能 5：WebDAV 云同步 ----
        check("WebDAV 校验 http 报错", SyncShare.validateWebdav(
            "http://x.example.com", "u", "p").isNotEmpty())
        check("WebDAV 校验 https 通过", SyncShare.validateWebdav(
            "https://dav.example.com", "u", "p").isEmpty())
        check("WebDAV 地址拼文件名", SyncShare.syncUrl("https://dav.example.com/") ==
            "https://dav.example.com/jcgo-sync.json")
        val enc = SyncShare.encryptPayload("{\"subs\":[],\"settings\":{}}", "pw123456")
        check("WebDAV 同步内容加解密往返",
            SyncShare.decryptPayload(enc, "pw123456") == "{\"subs\":[],\"settings\":{}}")
        check("WebDAV 同步 JSON 结构校验",
            SyncShare.looksLikeSyncJson("{\"subs\":[],\"settings\":{}}"))

        // ---- 功能 6：按时间段自动换节点 ----
        val slots = listOf(
            AutoOps.TimeSlot(480, 1080, "节点A"),
            AutoOps.TimeSlot(1320, 120, "节点B") // 跨夜 22:00–02:00
        )
        check("时间段白天换节点", AutoOps.nodeForMinute(slots, 600) == "节点A")
        check("时间段跨夜换节点", AutoOps.nodeForMinute(slots, 60) == "节点B")
        check("时间段无匹配返回空", AutoOps.nodeForMinute(slots, 200) == null)
        check("时间段重叠判定", AutoOps.slotsOverlap(
            AutoOps.TimeSlot(100, 200, "A"), AutoOps.TimeSlot(150, 250, "B")))
        check("时间段不重叠", !AutoOps.slotsOverlap(
            AutoOps.TimeSlot(100, 200, "A"), AutoOps.TimeSlot(300, 400, "B")))

        // ---- 功能 7：诊断包 ----
        check("诊断包条目 5 项", SyncShare.DIAG_ENTRIES.size == 5)
        check("诊断包脱敏 UUID", !SyncShare.redact(
            "uuid 353f644d-de84-4402-a4e5-b761aaef3a25").contains("353f644d"))
        check("诊断包脱敏密码", !SyncShare.redact("password: secret123").contains("secret123"))
        check("诊断包脱敏订阅账号", !SyncShare.redact(
            "https://user:pass@example.com/sub").contains("user:pass"))
        check("诊断包清单含版本", SyncShare.diagManifest("2.3.4", 5).contains("2.3.4"))

        // ---- 功能 8：每周体检报告 ----
        check("体检评分满分附近", HistoryReports.score(100, 200) == 100)
        check("体检评分延迟扣分", HistoryReports.score(100, 1500) == 70)
        check("体检等级优秀", HistoryReports.grade(95) == "优秀")
        check("体检等级较差", HistoryReports.grade(30) == "较差")
        check("体检建议掉线", HistoryReports.advice(50, 60, 200).contains("掉线"))
        val row = HistoryReports.buildRow("节点A", 95, 150)
        check("体检报告行", row.node == "节点A" && row.grade == "优秀")

        // ---- 功能 9：桌面小组件 ----
        check("小组件点一下换下一个节点",
            AdaptiveKit.nextNode(nodes, "节点A") == "节点B")
        check("小组件循环回第一个", AdaptiveKit.nextNode(nodes, "节点C") == "节点A")
        check("小组件上一个节点", AdaptiveKit.prevNode(nodes, "节点A") == "节点C")
        check("小组件开关动作", AdaptiveKit.widgetAction("widget_root") == "toggle")
        check("锁屏小组件安卓 12 不支持", !AdaptiveKit.lockscreenWidgetSupported(31))
        check("锁屏小组件安卓 16 支持", AdaptiveKit.lockscreenWidgetSupported(36))

        // ---- 功能 10：分应用流量排行 ----
        val ranked = HistoryReports.rankApps(
            mapOf("com.a" to 500L, "com.b" to 900L, "com.c" to 0L), 10)
        check("应用流量排行按大小排", ranked[0].first == "com.b" && ranked.size == 2)
        check("应用流量排行文案", HistoryReports.rankText(ranked).contains("com.b"))

        // ---- 功能 11：扫码分享单个节点 ----
        val vless = mapOf<String, Any?>(
            "name" to "节点A", "type" to "vless", "server" to "1.2.3.4",
            "port" to 443, "uuid" to "353f644d-de84-4402-a4e5-b761aaef3a25")
        val uri = SyncShare.nodeShareUri(vless)
        check("分享 vless URI", uri != null && uri.startsWith("vless://") && uri.contains("#"))
        check("分享 URI 能再解析回来",
            uri != null && NodeUriParser.parse(uri)["type"] == "vless")
        val ssUri = SyncShare.nodeShareUri(mapOf<String, Any?>(
            "name" to "S", "type" to "ss", "server" to "1.2.3.4", "port" to 8388,
            "cipher" to "aes-128-gcm", "password" to "pw"))
        check("分享 ss URI", ssUri != null && ssUri.startsWith("ss://"))
        val hy2Uri = SyncShare.nodeShareUri(mapOf<String, Any?>(
            "name" to "H", "type" to "hysteria2", "server" to "1.2.3.4",
            "port" to 443, "password" to "pw"))
        check("分享 hy2 暂不支持", hy2Uri == null)

        // ---- 功能 12：自定义 DNS ----
        check("DoH 校验通过", CustomDns.validate(
            CustomDns.DnsSetting(CustomDns.Kind.DOH, listOf("https://dns.example.com/dns-query"))).isEmpty())
        check("DoH 非 https 报错", CustomDns.validateServer(
            CustomDns.Kind.DOH, "1.1.1.1") != null)
        check("DoT 补 tls 前缀", CustomDns.nameservers(
            CustomDns.DnsSetting(CustomDns.Kind.DOT, listOf("1.1.1.1")))[0] == "tls://1.1.1.1")
        check("明文 DNS 校验", CustomDns.validateServer(
            CustomDns.Kind.PLAIN, "223.5.5.5") == null)
        val cfgDns = ConfigGen.buildConfigWithGroups(
            listOf(mapOf<String, Any?>("name" to "节点A", "type" to "vless")),
            "rule", false, true, emptyList(), emptyList(),
            CustomDns.DnsSetting(CustomDns.Kind.DOH, listOf("https://dns.example.com/dns-query")))
        check("配置含自定义 DoH", cfgDns.contains("https://dns.example.com/dns-query"))

        // ---- 功能 13：延迟超标提醒 ----
        check("延迟超标应提醒", AutoOps.shouldAlertLatency(900, 800, 0L, 1000L))
        check("延迟未超标不提醒", !AutoOps.shouldAlertLatency(100, 800, 0L, 1000L))
        check("延迟提醒冷却内不重复", !AutoOps.shouldAlertLatency(
            900, 800, 1000L, 1000L + 10L * 60 * 1000))
        check("延迟提醒文案", AutoOps.latencyAlertText("节点A", 900, 800).contains("900ms"))

        // ---- 功能 14：流量月报 ----
        val days = mapOf(
            "2026-12-01" to longArrayOf(100L, 200L),
            "2026-12-02" to longArrayOf(500L, 500L),
            "2026-11-30" to longArrayOf(9999L, 9999L))
        val (total, busy) = HistoryReports.monthSummary(days, "2026-12")
        check("月报只算本月", total == 1300L)
        check("月报最忙一天", busy == "2026-12-02")
        check("月报文案", HistoryReports.monthlyText(
            "2026-12", 1300L, "2026-12-02", 1000L, "节点A").contains("2026-12"))

        // ---- 优化 1：内存 ----
        check("内存基线 147MB", PerfKit.BASELINE_TOTAL_MB == 147)
        check("内存 100MB 内达标", PerfKit.withinBudget(60, 40))
        check("内存超了要省", PerfKit.toSaveMb(83, 64) == 47)
        check("地理库按需常驻", PerfKit.geoShouldStayLoaded(true, true))
        check("地理库不用就放掉", !PerfKit.geoShouldStayLoaded(false, true))

        // ---- 优化 2：启动 ----
        val stages = listOf(PerfKit.Stage("界面", 120), PerfKit.Stage("配置", 80))
        check("启动总耗时求和", PerfKit.startupTotal(stages) == 200L)
        check("启动慢阶段定位", PerfKit.slowStages(stages, 100) == listOf("界面"))
        check("启动重活延后", PerfKit.DEFERRED_AT_STARTUP.contains("订阅自动更新"))

        // ---- 优化 3：安装包 ----
        check("安装包比基线小算省", PerfKit.apkSavedBytes(20000000L) == 791788L)
        check("安装包节省比例", PerfKit.apkSavedPct(20000000L) > 0)

        // ---- 优化 4：省电 ----
        check("后台任务合并节拍", AutoOps.mergeTicks(listOf(5, 15, 60)) == listOf(1, 3, 12))
        check("省电低电量推迟", AutoOps.shouldDeferBackground(false, true, false))
        check("省电充电不推迟", !AutoOps.shouldDeferBackground(false, true, true))
        check("省电紧急不推迟", !AutoOps.shouldDeferBackground(true, true, false))

        // ---- 优化 5：后台保活 ----
        check("保活心跳 60 秒", PerfKit.KEEPALIVE_HEARTBEAT_SEC == 60)
        check("保活电池引导", PerfKit.shouldShowBatteryGuide(false, true))
        check("保活已忽略不弹", !PerfKit.shouldShowBatteryGuide(true, true))

        // ---- 优化 6：虚拟列表 ----
        val win = PerfKit.window(100, 800, 100, 500, 5)
        check("虚拟列表窗口", win.first == 0 && win.second == 18)
        check("虚拟列表可见数", PerfKit.visibleCount(100, 800, 100) == 10)
        check("虚拟列表空表", PerfKit.window(0, 800, 100, 0, 5) == Pair(0, -1))

        // ---- 优化 7：订阅重试 ----
        check("重试退避翻倍", AutoOps.retryDelayMs(3) == 4000L)
        check("重试退避封顶", AutoOps.retryDelayMs(20) == AutoOps.MAX_RETRY_MS)
        check("重试最多 5 次", AutoOps.canRetry(4) && !AutoOps.canRetry(5))

        // ---- 优化 8：测速缓存 ----
        val cache = PerfKit.DelayCache()
        cache.put("节点A", 120, 1000L)
        check("测速缓存命中", cache.get("节点A", 1000L + 60 * 1000) == 120)
        check("测速缓存过期", cache.get("节点A", 1000L + 6L * 60 * 1000) == null)

        // ---- 优化 9：日志清理 ----
        check("日志超 1MB 轮转", PerfKit.shouldRotateLog(2L * 1024 * 1024, 1))
        check("日志超 7 天轮转", PerfKit.shouldRotateLog(100L, 8))
        check("日志正常不轮转", !PerfKit.shouldRotateLog(100L, 1))

        // ---- 优化 10：首次启动引导 ----
        check("引导第一步", PerfKit.nextOnboardStep(emptySet()) == 0)
        check("引导下一步", PerfKit.nextOnboardStep(setOf(0, 1)) == 2)
        check("引导做完", PerfKit.onboardDone(setOf(0, 1, 2, 3, 4)))
        check("引导共 5 步", PerfKit.ONBOARD_STEPS.size == 5)

        // ---- 美化 1：主题换肤 ----
        check("换肤樱花粉", BeautyKit.skinById("pink")?.label == "樱花粉")
        check("换肤墨绿", BeautyKit.skinById("green")?.primary == "#3E7C5B")
        check("换肤暗夜紫", BeautyKit.skinById("purple") != null)
        check("换肤共 4 套", BeautyKit.SKINS.size == 4)

        // ---- 美化 2：自定义图标 ----
        check("图标默认蓝色猫娘", BeautyKit.iconById("blue")?.label?.contains("蓝色") == true)
        check("图标共 4 个表情", BeautyKit.ICONS.size == 4)

        // ---- 美化 3：毛玻璃 ----
        check("毛玻璃轻量默认", BeautyKit.glassParams(false).alpha == 0.55f)
        check("毛玻璃老机器强制轻量", BeautyKit.glassEffective(true, 2048).blurPx == 12)

        // ---- 美化 4：流量数字滚动 ----
        val frames = BeautyKit.rollingFrames(0L, 1000L, 5)
        check("滚动动画 5 帧到终点", frames.size == 5 && frames.last() == 1000L)
        check("滚动动画单调递增", frames == frames.sorted())

        // ---- 美化 5：空状态 ----
        check("空状态没订阅", BeautyKit.emptyState("no_subs").title.contains("订阅"))
        check("空状态没节点", BeautyKit.emptyState("no_nodes").art == "art_empty_nodes")

        // ---- 美化 6：开关动画 ----
        check("开关动画水波纹", BeautyKit.toggleAnimLabel("ripple") == "水波纹")
        check("开关动画非法拒绝", !BeautyKit.validToggleAnim("xxx"))

        // ---- 美化 7：深色跟日出日落 ----
        check("深夜切深色", BeautyKit.shouldBeDark(23 * 60, 360, 1110))
        check("白天不切深色", !BeautyKit.shouldBeDark(12 * 60, 360, 1110))
        val (sr, ss) = BeautyKit.approxSunTimes(30.0)
        check("日出日落粗算", sr == 360 && ss == 1110)

        // ---- 美化 8：字体大小 ----
        check("字体大档 1.15", BeautyKit.fontScale("large") == 1.15f)
        check("字体默认 1.0", BeautyKit.fontScale(null) == 1.0f)

        // ---- 美化 9：横屏/平板 ----
        check("平板 2 列", BeautyKit.nodeColumns(BeautyKit.layoutBucket(800, 600)) == 2)
        check("手机 1 列", BeautyKit.nodeColumns(BeautyKit.layoutBucket(400, 800)) == 1)
        check("横屏 2 列", BeautyKit.layoutBucket(800, 400) == BeautyKit.LayoutBucket.LANDSCAPE)

        // ---- 美化 10：测速并发自适应 ----
        check("网好 8 线程", AdaptiveKit.threadsFor(AdaptiveKit.NetQuality.GOOD) == 8)
        check("网差 2 线程", AdaptiveKit.threadsFor(AdaptiveKit.NetQuality.POOR) == 2)
        check("网差超时放宽", AdaptiveKit.timeoutFor(AdaptiveKit.NetQuality.POOR) == 8000)
        check("网况判定", AdaptiveKit.quality(100, 0) == AdaptiveKit.NetQuality.GOOD)

        // ---- 美化 11：大订阅解析加速 ----
        check("大订阅判定", AdaptiveKit.isBigSub(3000))
        check("大订阅分块数", AdaptiveKit.chunkCount(1200) == 3)
        check("单行 base64 走快速路径",
            AdaptiveKit.fastPathBase64("aGVsbG8td29ybGQtdGVzdC1zdHJpbmct" + "aGVsbG8td29ybGQtdGVzdC1zdHJpbmct" +
                "aGVsbG8td29ybGQtdGVzdC1zdHJpbmct" + "aGVsbG8td29ybGQtdGVzdC1zdHJpbmct"))

        // ---- 美化 12：无障碍 ----
        check("读屏文案含节点与延迟",
            BeautyKit.nodeContentDesc("节点A", "120ms", true).contains("已选中"))
        check("触摸目标 48dp", BeautyKit.touchOk(48) && !BeautyKit.touchOk(32))
        check("大字体要换行", BeautyKit.largeFontNeedsWrap(1.3f))

        // ---- iOS 27 液态玻璃 ----
        check("液态玻璃默认轻量", AdaptiveKit.glassStyleFrom(null) == AdaptiveKit.GlassStyle.LIGHT)
        check("液态玻璃可关", AdaptiveKit.glassStyleFrom("off") == AdaptiveKit.GlassStyle.OFF)
        check("液态玻璃老机器降级", AdaptiveKit.glassEffective(
            AdaptiveKit.GlassStyle.FULL, 2048, 31) == AdaptiveKit.GlassStyle.LIGHT)
        check("液态玻璃完整版参数", AdaptiveKit.glassParams(
            AdaptiveKit.GlassStyle.FULL).animMs == 300)
        check("液态玻璃关闭无动画", AdaptiveKit.glassParams(
            AdaptiveKit.GlassStyle.OFF).animMs == 0)

        // 清理
        dir.deleteRecursively()
        println("TOTAL PASSED: $passed")
        println("TOTAL FAILED: $failed")
        if (failed > 0) throw RuntimeException("V234Test 有 $failed 项失败")
    }
}
