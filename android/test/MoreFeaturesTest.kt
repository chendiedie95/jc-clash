package com.jcclash

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * JVM 单测：v2.1 新功能（地区识别、流量统计、出口信息、诊断、
 * 订阅合并、真活检测）。不依赖 Android API。
 * 订阅里的服务器、UUID 全是测试用的假数据（TEST-NET 地址段），
 * 与用户的任何真实订阅无关。
 * 由 MoreFeaturesTest.java 迁移而来：主类名、检查项不变。
 */
object MoreFeaturesTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testRegionUtil()
        testTrafficStats()
        testTrafficSplit()
        testExitInfo()
        testDiagnosisRunner()
        testSubMerge()
        testLiveness()
        testCoreVerify()
        testNetGuard()
        testSubFetcher()
        testJson()
        testConnectionsClient()
        testTrafficAlert()
        testFavoriteNodes()
        testClipboardHelper()
        testScheduleManager()
        testToggleLogic()
        testQrScan()
        testCoreUpdate()
        println("TOTAL PASSED: $passed")
    }

    // ---- 地区识别 ----

    private fun testRegionUtil() {
        check("US" == RegionUtil.codeFor("美国 01 · 洛杉矶"), "地区：美国中文名")
        check("HK" == RegionUtil.codeFor("香港 HK 03"), "地区：香港中文+码")
        check("JP" == RegionUtil.codeFor("日本-东京"), "地区：日本")
        check("SG" == RegionUtil.codeFor("新加坡 SG"), "地区：新加坡")
        check("GB" == RegionUtil.codeFor("英国伦敦"), "地区：英国伦敦")
        check("AE" == RegionUtil.codeFor("迪拜专线"), "地区：迪拜→阿联酋")
        check("TW" == RegionUtil.codeFor("台湾 02"), "地区：台湾")
        check("DE" == RegionUtil.codeFor("德国法兰克福"), "地区：德国")
        check("🇹🇼" == RegionUtil.flagFor("台湾 02"), "地区：台湾国旗")
        check("🇺🇸" == RegionUtil.flagFor("US-West-01"), "地区：US 码识别")
        check(RegionUtil.detect("MUSIC 节点") == null, "地区：MUSIC 不误判成 US")
        check(RegionUtil.detect("随便起的名字") == null, "地区：认不出来返回 null")
        check(RegionUtil.detect(null) == null, "地区：null 返回 null")
        check("" == RegionUtil.flagFor("随便起的名字"), "地区：认不出来无国旗")
    }

    // ---- 流量统计 ----

    private fun testTrafficStats() {
        val dir = File(
            System.getProperty("java.io.tmpdir"),
            "jc-traffic-test-" + System.currentTimeMillis()
        )
        dir.mkdirs()
        val now = System.currentTimeMillis()

        TrafficStats.record(dir, 1000, 2000, now)
        var t = TrafficStats.today(dir, now)
        check(t[0] == 1000L && t[1] == 2000L, "流量：首次记录进今天")
        TrafficStats.record(dir, 1500, 2600, now)
        t = TrafficStats.today(dir, now)
        check(t[0] == 1500L && t[1] == 2600L, "流量：增量累加")
        // 核心重启，累计清零：当前值直接当新增量
        TrafficStats.record(dir, 100, 200, now)
        t = TrafficStats.today(dir, now)
        check(t[0] == 1600L && t[1] == 2800L, "流量：核心重启不丢数")
        val m = TrafficStats.month(dir, now)
        check(m[0] == 1600L && m[1] == 2800L, "流量：本月等于今天（同一月）")
        check("500 B" == TrafficStats.formatBytes(500), "流量：500 B 格式化")
        check("2.0 KB" == TrafficStats.formatBytes(2048), "流量：2.0 KB 格式化")
        check("3.0 MB" == TrafficStats.formatBytes(3L * 1024 * 1024), "流量：3.0 MB 格式化")
        check(
            "2.50 GB" == TrafficStats.formatBytes((2.5 * 1024 * 1024 * 1024).toLong()),
            "流量：2.50 GB 格式化"
        )
        check(
            "↑ 1.0 KB ↓ 2.0 KB" == TrafficStats.formatTotal(1024, 2048),
            "流量：上下行合计格式化"
        )

        // 历史超过 90 天要裁掉最老的
        val dir2 = File(
            System.getProperty("java.io.tmpdir"),
            "jc-traffic-test2-" + System.currentTimeMillis()
        )
        dir2.mkdirs()
        val sb = StringBuilder()
        val cal = java.util.Calendar.getInstance()
        cal.set(2020, 0, 1)
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        for (i in 0 until 95) {
            sb.append(sdf.format(cal.time)).append(",1,1\n")
            cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
        }
        writeFile(File(dir2, TrafficStats.DAYS_FILE), sb.toString())
        TrafficStats.record(dir2, 10, 10, now)
        val lines = countLines(File(dir2, TrafficStats.DAYS_FILE))
        check(lines == 90, "流量：历史只保留 90 天（实测 $lines 行）")
        val content = readFile(File(dir2, TrafficStats.DAYS_FILE))
        check(!content.contains("2020-01-01"), "流量：最老的一天被裁掉")
    }

    // ---- 出口信息 ----

    private fun testExitInfo() {
        val r = ExitInfo.parse(
            "{\"ip\":\"1.2.3.4\",\"country\":\"US\",\"org\":\"AS12345 Example\"}"
        )
        check(r.ok && "1.2.3.*" == r.maskedIp, "出口：IPv4 掩码")
        check("美国" == r.country, "出口：国家码转中文")
        check("AS12345 Example" == r.org, "出口：运营商原样")
        val r6 = ExitInfo.parse("{\"ip\":\"2001:db8::1\",\"country\":\"JP\"}")
        check(r6.ok && "2001:db8:****" == r6.maskedIp, "出口：IPv6 掩码")
        check("日本" == r6.country, "出口：JP 转中文")
        check(!ExitInfo.parse("{\"error\":\"x\"}").ok, "出口：无 IP 算查不到")
        check(!ExitInfo.parse(null).ok, "出口：null 算查不到")
        check("8.8.8.*" == ExitInfo.maskIp("8.8.8.8"), "出口：掩码 8.8.8.8")
        check("" == ExitInfo.maskIp(""), "出口：空 IP 掩码为空")
        check("XX" == ExitInfo.countryName("XX"), "出口：不认识的国家码原样返回")
    }

    // ---- 一键诊断 ----
    // 沙箱里 Java 连本机回环会被拦截（curl 不受影响），所以这里不用本地
    // 服务器测活路；活路验证放 e2e（curl 走测试代理）。JVM 上测状态
    // 映射（纯函数）与连不上时的“测不到”，以及 runAll 的结构。

    private fun testDiagnosisRunner() {
        check("通" == DiagnosisRunner.mapSiteResult("本地", 200, 123).status, "诊断：200 算通")
        check("通" == DiagnosisRunner.mapSiteResult("本地", 204, 5).status, "诊断：204 算通")
        check("不通" == DiagnosisRunner.mapSiteResult("本地", 404, 10).status, "诊断：404 算不通")
        check("不通" == DiagnosisRunner.mapSiteResult("本地", 500, 10).status, "诊断：500 算不通")
        check(
            "可能已解锁" == DiagnosisRunner.mapStreamingResult("本地", 200).status,
            "诊断：流媒体 200 可能已解锁"
        )
        check(
            "被屏蔽" == DiagnosisRunner.mapStreamingResult("本地", 403).status,
            "诊断：流媒体 403 被屏蔽"
        )
        check(
            "测不到" == DiagnosisRunner.mapStreamingResult("本地", 302).status,
            "诊断：流媒体 302 测不到"
        )
        check(
            "测不到" == DiagnosisRunner.mapStreamingResult("本地", 404).status,
            "诊断：流媒体 404 测不到"
        )
        // 连不上的地址一律“测不到”，不抛异常
        val c1 = DiagnosisRunner.checkSite(
            null, "unreachable", "http://127.0.0.1:1/"
        )
        check("测不到" == c1.status, "诊断：连不上算测不到")
        val c2 = DiagnosisRunner.checkStreaming(
            null, "unreachable", "http://127.0.0.1:1/"
        )
        check("测不到" == c2.status, "诊断：流媒体连不上算测不到")
        val c3 = DiagnosisRunner.checkDownloadSpeed(
            null, "http://127.0.0.1:1/big"
        )
        check("测不到" == c3.status, "诊断：下载连不上算测不到")
        val all = DiagnosisRunner.runAll(
            null, 0,
            arrayOf(arrayOf("unreachable", "http://127.0.0.1:1/")),
            arrayOf(arrayOf("unreachable", "http://127.0.0.1:1/")),
            "http://127.0.0.1:1/big"
        )
        check(all.size == 3, "诊断：runAll 返回 3 项")
        check(all[0].line().contains("网站·"), "诊断：结果行格式")
    }

    // ---- 订阅合并 ----

    private fun testSubMerge() {
        val s1 = ArrayList<Map<String, Any?>>()
        s1.add(proxy("节点A"))
        s1.add(proxy("节点B"))
        val s2 = ArrayList<Map<String, Any?>>()
        s2.add(proxy("节点B"))
        s2.add(proxy("节点C"))
        val all = ArrayList<List<Map<String, Any?>>>()
        all.add(s1)
        all.add(s2)
        val m = SubMerge.merge(all)
        check(m.proxies.size == 3, "合并：3 个节点去重后剩 3 个")
        check(m.dupCount == 1, "合并：去重 1 个同名节点")
        check(
            "节点A" == m.proxies[0]["name"] &&
                "节点B" == m.proxies[1]["name"] &&
                "节点C" == m.proxies[2]["name"],
            "合并：先出现的保留，顺序不变"
        )
        check(SubMerge.merge(null).proxies.isEmpty(), "合并：null 输入返回空")
    }

    private fun proxy(name: String): Map<String, Any?> {
        val m = HashMap<String, Any?>()
        m["name"] = name
        m["type"] = "vless"
        return m
    }

    // ---- 真活检测 ----

    private fun testLiveness() {
        val l1 = DelayTester.computeLiveness(intArrayOf(100, 120))
        check(l1.avgMs == 110 && l1.jitterMs == 20 && l1.fails == 0, "真活：两次采样平均+抖动")
        check(l1.alive() && !l1.shaky(), "真活：稳的节点不标抖动")
        val l2 = DelayTester.computeLiveness(intArrayOf(100, 400))
        check(l2.avgMs == 250 && l2.jitterMs == 300 && l2.shaky(), "真活：抖动超 150ms 标出来")
        val l3 = DelayTester.computeLiveness(intArrayOf(100, -1))
        check(l3.avgMs == 100 && l3.fails == 1 && l3.shaky(), "真活：丢一次标丢包")
        val l4 = DelayTester.computeLiveness(intArrayOf(-1, -1))
        check(l4.avgMs == -1 && l4.fails == 2 && !l4.alive(), "真活：全失败算不通")
        val l5 = DelayTester.computeLiveness(intArrayOf(200))
        check(l5.avgMs == 200 && l5.jitterMs == 0 && l5.fails == 0, "真活：一次采样抖动为 0")
        val l6 = DelayTester.computeLiveness(intArrayOf())
        check(l6.avgMs == -1, "真活：空采样算不通")
    }

    // ---- 流量分开算 ----

    private fun testTrafficSplit() {
        val dir = File(
            System.getProperty("java.io.tmpdir"),
            "jc-split-test-" + System.currentTimeMillis()
        )
        dir.mkdirs()
        val now = System.currentTimeMillis()
        // 第一次：核心 1000/2000，UID 2000/3000 → 自身 = 全量差
        TrafficStats.recordSplit(dir, 1000, 2000, 2000, 3000, now)
        var own = TrafficStats.todayOwn(dir, now)
        check(own[0] == 1000L && own[1] == 1000L, "分流：首次自身 = UID − 核心")
        var core = TrafficStats.today(dir, now)
        check(core[0] == 1000L && core[1] == 2000L, "分流：首次核心全量")
        // 第二次：核心 +500/+600，UID +600/+600 → 自身 +100/+0
        TrafficStats.recordSplit(dir, 1500, 2600, 2600, 3600, now)
        own = TrafficStats.todayOwn(dir, now)
        check(own[0] == 1100L && own[1] == 1000L, "分流：自身增量 = UID 增量 − 核心增量")
        core = TrafficStats.today(dir, now)
        check(core[0] == 1500L && core[1] == 2600L, "分流：核心增量累加")
        // UID 计数小于核心增量时自身按 0 算（包头误差不倒贴）
        TrafficStats.recordSplit(dir, 2000, 3000, 2800, 3700, now)
        own = TrafficStats.todayOwn(dir, now)
        check(own[0] == 1100L && own[1] == 1000L, "分流：UID 增量小于核心时自身不增加")
        // 系统取不到 UID（-1）时只记核心，不影响自身
        TrafficStats.recordSplit(dir, 2500, 3400, -1, -1, now)
        core = TrafficStats.today(dir, now)
        check(core[0] == 2500L && core[1] == 3400L, "分流：UID 取不到时核心照常记")
        own = TrafficStats.todayOwn(dir, now)
        check(own[0] == 1100L && own[1] == 1000L, "分流：UID 取不到时自身不动")
        // UID 重置（手机重启）：当前值就是新增量
        TrafficStats.recordSplit(dir, 3000, 3800, 100, 100, now)
        own = TrafficStats.todayOwn(dir, now)
        check(own[0] == 1100L && own[1] == 1000L, "分流：UID 重置后自身不暴涨")
        val mOwn = TrafficStats.monthOwn(dir, now)
        check(mOwn[0] == own[0] && mOwn[1] == own[1], "分流：本月自身等于今天自身")
    }

    // ---- 核心验真 ----

    private fun testCoreVerify() {
        val dir = File(
            System.getProperty("java.io.tmpdir"),
            "jc-core-test-" + System.currentTimeMillis()
        )
        dir.mkdirs()
        val f = File(dir, "abc.bin")
        writeFile(f, "abc")
        check(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad" ==
                CoreVerify.sha256Hex(f),
            "验真：SHA256 已知向量 abc"
        )
        check(
            CoreVerify.verify(
                f,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            ),
            "验真：哈希一致通过"
        )
        check(
            !CoreVerify.verify(
                f,
                "0000000000000000000000000000000000000000000000000000000000000000"
            ),
            "验真：哈希不一致拒绝"
        )
        check(
            !CoreVerify.verify(
                File(dir, "nope.bin"),
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            ),
            "验真：文件缺失拒绝"
        )
        check(!CoreVerify.verify(f, null), "验真：官方哈希为空拒绝")
        check(
            CoreVerify.sha256Hex(File(dir, "nope.bin")) == null,
            "验真：缺失文件哈希为 null"
        )
        val expected = CoreVerify.readExpected(
            java.io.ByteArrayInputStream(
                ("3381aeca3c683b7527e3e05c14fdc80d61b1f3ba5d364c58a6e371b025b1fa96" +
                    "  libclash.so (arm64-v8a)\n").toByteArray(Charsets.UTF_8)
            )
        )
        check(
            "3381aeca3c683b7527e3e05c14fdc80d61b1f3ba5d364c58a6e371b025b1fa96" ==
                expected,
            "验真：从校验文件里读出哈希"
        )
        check(
            CoreVerify.readExpected(
                java.io.ByteArrayInputStream("".toByteArray(Charsets.UTF_8))
            ) == null,
            "验真：空校验文件读不到哈希"
        )
    }

    // ---- 联网守卫 ----

    private fun testNetGuard() {
        check(NetGuard.isAllowed("ipinfo.io"), "守卫：ipinfo.io 在白名单")
        check(NetGuard.isAllowed("127.0.0.1"), "守卫：127.0.0.1 在白名单")
        check(NetGuard.isAllowed("www.google.com"), "守卫：诊断网站在白名单")
        check(!NetGuard.isAllowed("evil.example.com"), "守卫：陌生地址不在白名单")
        check(!NetGuard.isAllowed(null), "守卫：null 不在白名单")
        check(!NetGuard.isAllowed(""), "守卫：空 host 不在白名单")
        NetGuard.setSubscriptionHost("sub.example.com")
        check(NetGuard.isAllowed("sub.example.com"), "守卫：登记的订阅 host 放行")
        check(!NetGuard.isAllowed("other.example.com"), "守卫：别的订阅 host 不放行")
        try {
            NetGuard.check("evil.example.com")
            check(false, "守卫：check 陌生地址应抛异常")
        } catch (e: NetGuard.BlockedException) {
            check(true, "守卫：check 陌生地址抛 BlockedException")
        }
        NetGuard.setSubscriptionHost(null)
        val dir = File(
            System.getProperty("java.io.tmpdir"),
            "jc-netguard-test-" + System.currentTimeMillis()
        )
        dir.mkdirs()
        NetGuard.record(dir, "订阅更新", "sub.example.com", "成功")
        NetGuard.recordBlocked(dir, "订阅更新", "evil.example.com")
        val recent = NetGuard.readRecent(dir, 10)
        check(recent.size == 2, "守卫：记录两条")
        check(recent[0].contains("订阅更新") && recent[0].contains("成功"), "守卫：记录含类别与结果")
        check(NetGuard.countBlocked(dir) == 1, "守卫：拦截计数 1")
        check(NetGuard.whitelistText().contains("ipinfo.io"), "守卫：白名单说明含 ipinfo.io")
        // 超过 200 条只留最新的 200 条
        for (i in 0 until 210) {
            NetGuard.record(dir, "测延迟", "127.0.0.1:9090", "第" + i + "次")
        }
        check(NetGuard.readRecent(dir, 500).size == 200, "守卫：记录最多保留 200 条")
    }

    // ---- 订阅只走 HTTPS ----

    private fun testSubFetcher() {
        check(SubFetcher.isHttpsUrl("https://example.com/sub.yaml"), "订阅：https 通过")
        check(SubFetcher.isHttpsUrl("HTTPS://example.com/sub.yaml"), "订阅：大写 HTTPS 通过")
        check(!SubFetcher.isHttpsUrl("http://example.com/sub.yaml"), "订阅：http 拒绝")
        check(!SubFetcher.isHttpsUrl("ftp://example.com/sub.yaml"), "订阅：ftp 拒绝")
        check(!SubFetcher.isHttpsUrl(null), "订阅：null 拒绝")
        check(!SubFetcher.isHttpsUrl("example.com/sub.yaml"), "订阅：没协议拒绝")
        try {
            SubFetcher.download("http://example.com/sub.yaml")
            check(false, "订阅：下载 http 应抛异常")
        } catch (e: Exception) {
            check((e.message ?: "").contains("https"), "订阅：下载 http 报错提示 https")
        }
        try {
            SubFetcher.download("https://127.0.0.1:1/sub.yaml")
            check(false, "订阅：https 连不上应抛异常")
        } catch (e: Exception) {
            check(!(e.message ?: "").contains("只支持 https"), "订阅：https 地址会去尝试连接")
        }
        val cur = java.net.URL("https://sub.example.com/a.yaml")
        check(
            SubFetcher.isSafeRedirect(
                cur,
                java.net.URL("https://sub.example.com/b.yaml")
            ),
            "订阅：同站 https 跳转安全"
        )
        check(
            !SubFetcher.isSafeRedirect(
                cur,
                java.net.URL("https://evil.example.com/b.yaml")
            ),
            "订阅：跨站跳转不安全"
        )
        check(
            !SubFetcher.isSafeRedirect(
                cur,
                java.net.URL("http://sub.example.com/b.yaml")
            ),
            "订阅：跳到 http 不安全"
        )
        check(!SubFetcher.isSafeRedirect(cur, null), "订阅：跳转目标 null 不安全")
    }

    // ---- 迷你 JSON ----

    private fun testJson() {
        val v = Json.parse("{\"a\": 1, \"b\": [true, null, \"x\\n\\u4e2d\"], \"c\": {\"d\": 1.5}}")
        val m = Json.obj(v)
        check(m != null && Json.num(m, "a", 0) == 1L, "JSON：对象数字")
        val b = Json.arr(m?.get("b"))
        check(
            b != null && b.size == 3 && java.lang.Boolean.TRUE == b[0] && b[1] == null,
            "JSON：数组 true/null"
        )
        check("x\n中" == b?.get(2), "JSON：字符串转义与 \\u")
        check(Json.num(Json.obj(m?.get("c")), "d", 0) == 1L, "JSON：嵌套对象小数取整")
        check(Json.parse("[]") is List<*>, "JSON：空数组")
        check(Json.parse("\"hi\"") == "hi", "JSON：顶层字符串")
        check(Json.parse("42") == 42L, "JSON：顶层整数")
        try {
            Json.parse("{bad}")
            check(false, "JSON：坏输入应抛异常")
        } catch (e: Exception) {
            check(true, "JSON：坏输入抛异常")
        }
        try {
            Json.parse("")
            check(false, "JSON：空输入应抛异常")
        } catch (e: Exception) {
            check(true, "JSON：空输入抛异常")
        }
    }

    // ---- 连接记录解析 ----

    private fun testConnectionsClient() {
        check(
            "TWFu" == ConnectionsClient.base64("Man".toByteArray(Charsets.UTF_8)),
            "连接：base64 已知向量 Man"
        )
        check(
            "YWJj" == ConnectionsClient.base64("abc".toByteArray(Charsets.UTF_8)),
            "连接：base64 已知向量 abc"
        )
        val req = ConnectionsClient.handshakeRequest("127.0.0.1", 9090, "dGhlIHNhbXBsZSBub25jZQ==")
        check(
            req.contains("GET /connections HTTP/1.1") &&
                req.contains("Upgrade: websocket") &&
                req.contains("Sec-WebSocket-Version: 13"),
            "连接：握手请求含必要头"
        )
        val t = ConnectionsClient.parseStartMs("2026-12-21T10:00:00.123456789Z")
        check(t == 1797847200000L, "连接：start 时间解析（纳秒小数）")
        check(ConnectionsClient.parseStartMs("") == 0L, "连接：空 start 返回 0")
        check(ConnectionsClient.parseStartMs("not-a-date") == 0L, "连接：坏 start 返回 0")

        val snap1 = "{\"connections\": [" +
            "{\"id\": \"c1\", \"metadata\": {\"network\": \"tcp\", \"type\": \"HTTP\", " +
            "\"sourceIP\": \"172.19.0.2\", \"destinationIP\": \"93.184.216.34\", " +
            "\"sourcePort\": \"12345\", \"destinationPort\": \"443\", \"host\": \"example.com\"}, " +
            "\"upload\": 1000, \"download\": 2000, " +
            "\"start\": \"2026-12-21T10:00:00Z\", " +
            "\"chains\": [\"美国 01\"], \"rule\": \"GEOSITE\", \"rulePayload\": \"CN\"}, " +
            "{\"id\": \"c2\", \"metadata\": {\"network\": \"tcp\", " +
            "\"sourceIP\": \"1.2.3.4\", \"destinationIP\": \"1.2.3.4\", " +
            "\"sourcePort\": \"1\", \"destinationPort\": \"80\", \"host\": \"\"}, " +
            "\"upload\": 500, \"download\": 500, " +
            "\"start\": \"2026-12-21T10:00:00Z\", " +
            "\"chains\": [\"DIRECT\"], \"rule\": \"GEOIP\", \"rulePayload\": \"CN\"}]}"
        val conns = ConnectionsClient.parseSnapshot(snap1)
        check(conns.size == 2, "连接：快照解析出 2 条")
        val c1 = conns[0]
        check("example.com" == c1.host, "连接：域名取 host")
        check("93.184.216.34:443" == c1.dest, "连接：目标 IP:端口")
        check("GEOSITE,CN" == c1.rule, "连接：规则+负载")
        check("美国 01" == c1.node, "连接：出口节点取 chains 最后")
        check(c1.upload == 1000L && c1.download == 2000L, "连接：上下行累计")
        val c2 = conns[1]
        check("1.2.3.4:80" == c2.host, "连接：没域名时显示目标地址")
        check("DIRECT" == c2.node, "连接：直连节点显示 DIRECT")

        // chainsOut：一次解析同时拿完整 chains（MihomoCore 原来为此
        // 把整份 JSON 解析第二遍）；不传时老行为不变。
        val chainsOut = HashMap<String, List<String>>()
        val connsWithChains = ConnectionsClient.parseSnapshot(snap1, chainsOut)
        check(connsWithChains.size == 2, "连接：chainsOut 版也解析出 2 条")
        check(chainsOut["c1"] == listOf("美国 01"), "连接：chainsOut 拿到 c1 全链")
        check(chainsOut["c2"] == listOf("DIRECT"), "连接：chainsOut 拿到 c2 全链")
        check(ConnectionsClient.parseSnapshot(snap1).size == 2, "连接：不传 chainsOut 老行为不变")

        // 跟踪器：两次快照算速度
        val tr = ConnectionsClient.Tracker()
        val t0 = 1797847200000L
        val first = tr.update(snap1, t0)
        check(first[0].upSpeed == 0L, "连接：第一次快照速度为 0")
        val snap2 = snap1.replace("\"upload\": 1000", "\"upload\": 3000")
            .replace("\"download\": 2000", "\"download\": 6000")
        val second = tr.update(snap2, t0 + 1000)
        check(second[0].upSpeed == 2000L && second[0].downSpeed == 4000L, "连接：两次快照算出速度")
        check(second[0].durationMs(t0 + 1000) == 1000L, "连接：持续时间")
        // 消失的连接不再出现
        val snap3 = "{\"connections\": []}"
        check(tr.update(snap3, t0 + 2000).isEmpty(), "连接：空快照清零")

        // 帧解析：小文本帧 / 126 长度帧 / 掩码帧
        val small = buildFrame(0x81, "hi".toByteArray(Charsets.UTF_8), false)
        val f1 = ConnectionsClient.readFrame(java.io.ByteArrayInputStream(small))
        check(
            f1 != null && f1.opcode == 1 && f1.fin &&
                "hi" == String(f1.payload, Charsets.UTF_8),
            "连接：小文本帧解析"
        )
        val bigPayload = ByteArray(300)
        java.util.Arrays.fill(bigPayload, 'a'.code.toByte())
        val big = buildFrame(0x81, bigPayload, false)
        val f2 = ConnectionsClient.readFrame(java.io.ByteArrayInputStream(big))
        check(f2 != null && f2.payload.size == 300, "连接：126 长度帧解析")
        val masked = buildFrame(0x81, "hi".toByteArray(Charsets.UTF_8), true)
        val f3 = ConnectionsClient.readFrame(java.io.ByteArrayInputStream(masked))
        check(
            f3 != null && "hi" == String(f3.payload, Charsets.UTF_8),
            "连接：掩码帧解码"
        )
        val ping = buildFrame(0x89, "p".toByteArray(Charsets.UTF_8), false)
        val f4 = ConnectionsClient.readFrame(java.io.ByteArrayInputStream(ping))
        check(f4 != null && f4.opcode == 9, "连接：ping 帧识别")
        check(
            ConnectionsClient.readFrame(
                java.io.ByteArrayInputStream(ByteArray(0))
            ) == null,
            "连接：空流返回 null"
        )
    }

    /** 拼一个 WebSocket 帧（测试用；masked 时用固定掩码）。 */
    private fun buildFrame(b0: Int, payload: ByteArray, masked: Boolean): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(b0)
        if (payload.size < 126) {
            out.write((if (masked) 0x80 else 0) or payload.size)
        } else {
            out.write((if (masked) 0x80 else 0) or 126)
            out.write((payload.size shr 8) and 0xff)
            out.write(payload.size and 0xff)
        }
        val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        if (masked) out.write(mask)
        for (i in payload.indices) {
            out.write(if (masked) payload[i].toInt() xor mask[i % 4].toInt() else payload[i].toInt())
        }
        return out.toByteArray()
    }

    // ---- 流量提醒（9 功能之 1） ----

    private fun testTrafficAlert() {
        val gb = 1024L * 1024 * 1024
        check(TrafficAlert.gbToBytes(1.0) == gb, "提醒：1 GB 换算")
        check(TrafficAlert.percentUsed(50 * gb, 100 * gb) == 50, "提醒：用到一半是 50%")
        check(TrafficAlert.percentUsed(0, 100 * gb) == 0, "提醒：没用是 0%")
        check(TrafficAlert.percentUsed(150 * gb, 100 * gb) == 150, "提醒：超上限照算")
        check(TrafficAlert.percentUsed(50 * gb, 0) == -1, "提醒：没设上限返回 -1")
        check(TrafficAlert.monthKey(1797847200000L) == "2026-12", "提醒：月份键")
        check(
            !TrafficAlert.shouldAlert(79 * gb, 100 * gb, 80, null, "2026-12"),
            "提醒：79% 不到阈值不提醒"
        )
        check(
            TrafficAlert.shouldAlert(80 * gb, 100 * gb, 80, null, "2026-12"),
            "提醒：80% 到阈值提醒"
        )
        check(
            !TrafficAlert.shouldAlert(90 * gb, 100 * gb, 80, "2026-12", "2026-12"),
            "提醒：本月已提醒过不再提醒"
        )
        check(
            TrafficAlert.shouldAlert(90 * gb, 100 * gb, 80, "2026-11", "2026-12"),
            "提醒：新月份重新提醒"
        )
        check(
            !TrafficAlert.shouldAlert(90 * gb, 0, 80, null, "2026-12"),
            "提醒：没设上限不提醒"
        )
    }

    // ---- 收藏节点（9 功能之 7） ----

    private fun testFavoriteNodes() {
        val entries = listOf(
            FavoriteNodes.Entry("节点A", false, true, 300),
            FavoriteNodes.Entry("节点B", false, false, 100),
            FavoriteNodes.Entry("节点C", false, true, 50),
            FavoriteNodes.Entry("自动选择", true, false, null)
        )
        val noSort = FavoriteNodes.sort(entries, false)
        check(
            noSort.map { it.name } == listOf("自动选择", "节点A", "节点C", "节点B"),
            "收藏：不排序时自动选择第一、收藏置顶、其余原顺序"
        )
        val sorted = FavoriteNodes.sort(entries, true)
        check(
            sorted.map { it.name } == listOf("自动选择", "节点C", "节点A", "节点B"),
            "收藏：按延迟排时收藏组内也按延迟"
        )
        check(
            FavoriteNodes.toggle(emptySet(), "节点A") == setOf("节点A"),
            "收藏：空集合里加上"
        )
        check(
            FavoriteNodes.toggle(setOf("节点A"), "节点A").isEmpty(),
            "收藏：已收藏的再按一次取消"
        )
        check(
            FavoriteNodes.toggle(setOf("节点A"), "节点B") == setOf("节点A", "节点B"),
            "收藏：加上第二个"
        )
    }

    // ---- 剪贴板识别订阅（9 功能之 5） ----

    private fun testClipboardHelper() {
        check(
            ClipboardHelper.extractSubscription("https://example.com/sub.yaml") ==
                "https://example.com/sub.yaml",
            "剪贴板：整条就是链接"
        )
        check(
            ClipboardHelper.extractSubscription("订阅链接：https://example.com/sub.yaml 快导入") ==
                "https://example.com/sub.yaml",
            "剪贴板：文字里嵌着链接"
        )
        check(
            ClipboardHelper.extractSubscription("https://example.com/sub.yaml)") ==
                "https://example.com/sub.yaml",
            "剪贴板：末尾右括号去掉"
        )
        check(
            ClipboardHelper.extractSubscription("http://example.com/sub.yaml") == null,
            "剪贴板：http 不是订阅链接"
        )
        check(
            ClipboardHelper.extractSubscription("随便一段文字") == null,
            "剪贴板：没链接返回 null"
        )
        check(
            ClipboardHelper.extractSubscription(null) == null,
            "剪贴板：null 返回 null"
        )
        check(
            ClipboardHelper.extractSubscription("") == null,
            "剪贴板：空返回 null"
        )
        check(
            ClipboardHelper.extractSubscription("https://") == null,
            "剪贴板：只有协议头不算链接"
        )
    }

    // ---- 定时开关（9 功能之 2） ----

    private fun testScheduleManager() {
        // 白天时段 08:00–23:00
        check(ScheduleLogic.shouldBeOn(8 * 60, 8 * 60, 23 * 60), "定时：08:00 整在时段内")
        check(ScheduleLogic.shouldBeOn(12 * 60, 8 * 60, 23 * 60), "定时：中午在时段内")
        check(!ScheduleLogic.shouldBeOn(23 * 60, 8 * 60, 23 * 60), "定时：23:00 整已出时段")
        check(!ScheduleLogic.shouldBeOn(2 * 60, 8 * 60, 23 * 60), "定时：凌晨不在时段内")
        // 跨夜时段 22:00–07:00
        check(ScheduleLogic.shouldBeOn(23 * 60, 22 * 60, 7 * 60), "定时：跨夜 23 点在时段内")
        check(ScheduleLogic.shouldBeOn(3 * 60, 22 * 60, 7 * 60), "定时：跨夜凌晨 3 点在时段内")
        check(!ScheduleLogic.shouldBeOn(12 * 60, 22 * 60, 7 * 60), "定时：跨夜中午不在时段内")
        check(ScheduleLogic.shouldBeOn(12 * 60, 8 * 60, 8 * 60), "定时：开=关视为全天开")
        // 下一次事件
        val (on1, d1) = ScheduleLogic.nextEventAfter(7 * 60, 8 * 60, 23 * 60)
        check(on1 && d1 == 60L, "定时：07:00 下次是 1 小时后开")
        val (on2, d2) = ScheduleLogic.nextEventAfter(12 * 60, 8 * 60, 23 * 60)
        check(!on2 && d2 == 11 * 60L, "定时：12:00 下次是 11 小时后关")
        val (on3, d3) = ScheduleLogic.nextEventAfter(23 * 60 + 30, 8 * 60, 23 * 60)
        check(on3 && d3 == 8 * 60 + 30L, "定时：23:30 下次是 8.5 小时后开")
        val (on4, d4) = ScheduleLogic.nextEventAfter(3 * 60, 22 * 60, 7 * 60)
        check(!on4 && d4 == 4 * 60L, "定时：跨夜凌晨 3 点下次是 4 小时后关")
        val (on5, d5) = ScheduleLogic.nextEventAfter(8 * 60, 8 * 60, 23 * 60)
        check(!on5 && d5 == 15 * 60L, "定时：正好在开启点上下次是关（不立刻重触发）")
    }

    // ---- 快捷开关（9 功能之 4） ----

    private fun testToggleLogic() {
        check(
            ToggleLogic.nextAction(true) == ToggleLogic.ACTION_STOP,
            "快捷开关：在跑就停"
        )
        check(
            ToggleLogic.nextAction(false) == ToggleLogic.ACTION_START,
            "快捷开关：没跑就开"
        )
    }

    // ---- 扫码（QrScan） ----

    private fun testQrScan() {
        val url = "https://example.com/sub.yaml"
        check(QrScan.roundTrip(url) == url, "扫码：二维码编解码往返还原链接")
        check(QrScan.roundTrip("hello jc clash") == "hello jc clash", "扫码：纯文本二维码往返")
        check(QrScan.decode(ByteArray(0), 10, 10) == null, "扫码：空帧解不到")
        check(QrScan.decode(ByteArray(100 * 100) { 0xFF.toByte() }, 100, 100) == null, "扫码：全白帧解不到")
        check(QrScan.decode(ByteArray(50 * 50) { 0 }, 50, 50) == null, "扫码：全黑帧解不到")
    }

    // ---- 核心自动更新（CoreUpdate） ----

    private fun testCoreUpdate() {
        // 版本比较
        check(CoreUpdate.isNewer("v0.3.23", "v0.3.22"), "核心更新：v0.3.23 比 v0.3.22 新")
        check(!CoreUpdate.isNewer("v0.3.22", "v0.3.22"), "核心更新：同版不算新")
        check(!CoreUpdate.isNewer("v0.3.21", "v0.3.22"), "核心更新：旧版不算新")
        check(CoreUpdate.isNewer("v1.0.0", "v0.3.22"), "核心更新：大版本算新")
        check(CoreUpdate.isNewer("v0.3.23-rc.1", "v0.3.22"), "核心更新：新号预发布算新")
        check(!CoreUpdate.isNewer("v0.3.22-rc.1", "v0.3.22"), "核心更新：同号预发布不算新")
        check(!CoreUpdate.isNewer("vX.Y.Z", "v0.3.22"), "核心更新：非法版本号不算新")
        // 跳转地址取 tag
        check(
            CoreUpdate.tagFromLatestLocation(
                "https://github.com/oviron/libmihomo-android/releases/tag/v0.3.23"
            ) == "v0.3.23",
            "核心更新：从 /releases/latest 跳转取 tag"
        )
        check(CoreUpdate.tagFromLatestLocation(null) == null, "核心更新：跳转为空返回 null")
        check(
            CoreUpdate.tagFromLatestLocation("https://example.com/x") == null,
            "核心更新：非 release 跳转返回 null"
        )
        // metadata 解析（用官方 v0.3.22 的真实内容）
        val metaJson = "{\n" +
            "  \"wrapper\": \"v0.3.22\",\n" +
            "  \"core\": {\"name\": \"mihomo\", \"version\": \"v1.19.35\"},\n" +
            "  \"bridgeABI\": 4,\n" +
            "  \"abis\": [\"arm64-v8a\", \"armeabi-v7a\", \"x86_64\"],\n" +
            "  \"aar\": \"libmihomo-android-v0.3.22.aar\",\n" +
            "  \"sha256\": \"f283d6e79a329a53e65f3cfafe78df6cf52129e0e366689b8a194e18ed2f627c\"\n" +
            "}"
        val meta = CoreUpdate.parseMetadata(metaJson)
        check(meta != null, "核心更新：官方 metadata 能解析")
        check(meta?.wrapper == "v0.3.22", "核心更新：metadata 的 wrapper")
        check(meta?.coreVersion == "v1.19.35", "核心更新：metadata 的 mihomo 版本")
        check(meta?.bridgeABI == 4, "核心更新：metadata 的 bridgeABI")
        check(
            meta?.sha256 == "f283d6e79a329a53e65f3cfafe78df6cf52129e0e366689b8a194e18ed2f627c",
            "核心更新：metadata 的 AAR 哈希"
        )
        check(CoreUpdate.parseMetadata("{}") == null, "核心更新：缺字段的 metadata 返回 null")
        check(CoreUpdate.parseMetadata("not json") == null, "核心更新：非法 JSON 返回 null")
        // 地址拼装
        check(
            CoreUpdate.aarUrl("v0.3.23") ==
                "https://github.com/oviron/libmihomo-android/releases/download/v0.3.23/libmihomo-android-v0.3.23.aar",
            "核心更新：AAR 下载地址"
        )
        // AAR 解压 + 版本记录 + 校验（用假 AAR）
        val tmp = File("test/out/core-update-test")
        tmp.deleteRecursively()
        tmp.mkdirs()
        val fakeAar = File(tmp, "fake.aar")
        ZipOutputStream(FileOutputStream(fakeAar)).use { z ->
            z.putNextEntry(ZipEntry("jni/arm64-v8a/libclash.so"))
            z.write("fake-clash-so".toByteArray(StandardCharsets.UTF_8))
            z.closeEntry()
            z.putNextEntry(ZipEntry("jni/arm64-v8a/libmihomo-jni.so"))
            z.write("fake-jni-so".toByteArray(StandardCharsets.UTF_8))
            z.closeEntry()
            z.putNextEntry(ZipEntry("classes.jar"))
            z.write("x".toByteArray(StandardCharsets.UTF_8))
            z.closeEntry()
        }
        val outDir = File(tmp, "extracted")
        check(CoreUpdate.extractSos(fakeAar, outDir), "核心更新：假 AAR 解出两个 .so")
        check(File(outDir, "libclash.so").exists(), "核心更新：解出 libclash.so")
        check(File(outDir, "libmihomo-jni.so").exists(), "核心更新：解出 libmihomo-jni.so")
        val clashSha = CoreVerify.sha256Hex(File(outDir, "libclash.so"))
        val jniSha = CoreVerify.sha256Hex(File(outDir, "libmihomo-jni.so"))
        check(clashSha != null && jniSha != null, "核心更新：解出的 .so 能算哈希")
        CoreUpdate.writeVersion(outDir, CoreUpdate.VersionInfo("v0.3.23", clashSha!!, jniSha!!))
        val ver = CoreUpdate.readVersion(outDir)
        check(ver?.tag == "v0.3.23", "核心更新：version.txt 读回 tag")
        check(
            CoreUpdate.verifyInstalled(outDir, clashSha, jniSha),
            "核心更新：哈希一致时校验通过"
        )
        File(outDir, "libclash.so").appendText("tamper")
        check(
            !CoreUpdate.verifyInstalled(outDir, clashSha, jniSha),
            "核心更新：.so 被改后校验失败"
        )
        // 缺一个 .so 的 AAR 解压失败
        val badAar = File(tmp, "bad.aar")
        ZipOutputStream(FileOutputStream(badAar)).use { z ->
            z.putNextEntry(ZipEntry("jni/arm64-v8a/libclash.so"))
            z.write("only-one".toByteArray(StandardCharsets.UTF_8))
            z.closeEntry()
        }
        check(
            !CoreUpdate.extractSos(badAar, File(tmp, "bad-out")),
            "核心更新：缺 jni .so 的 AAR 解压失败"
        )
        tmp.deleteRecursively()
    }

    // ---- 小工具 ----

    private fun writeFile(f: File, content: String) {
        FileOutputStream(f).use { fos ->
            fos.write(content.toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun readFile(f: File): String {
        BufferedReader(InputStreamReader(FileInputStream(f), StandardCharsets.UTF_8)).use { br ->
            val sb = StringBuilder()
            var line: String?
            while (br.readLine().also { line = it } != null) sb.append(line).append("\n")
            return sb.toString()
        }
    }

    private fun countLines(f: File): Int {
        var n = 0
        BufferedReader(InputStreamReader(FileInputStream(f), StandardCharsets.UTF_8)).use { br ->
            while (br.readLine() != null) n++
        }
        return n
    }
}
