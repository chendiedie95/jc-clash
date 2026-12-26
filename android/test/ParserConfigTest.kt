package com.jcclash

import java.io.File

/**
 * JVM 单测：SubParser + ConfigGen + DelayTester（不依赖 Android API）。
 * 订阅里的服务器、UUID、密码全是测试用的假数据（TEST-NET 地址段），
 * 与用户的任何真实订阅无关。
 * 由 ParserConfigTest.java 迁移而来：主类名、检查项不变。
 */
object ParserConfigTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun writeBytes(f: File, data: ByteArray) {
        java.io.FileOutputStream(f).use { fos ->
            fos.write(data)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val sub = "" +
            "proxies:\n" +
            "  - name: \"测试节点-香港\"\n" +
            "    type: vless\n" +
            "    server: 203.0.113.10\n" +
            "    port: 443\n" +
            "    uuid: 11111111-2222-3333-4444-555555555555\n" +
            "    tls: true\n" +
            "    network: ws\n" +
            "    ws-opts:\n" +
            "      path: /path\n" +
            "      headers:\n" +
            "        Host: example.com\n" +
            "  - name: 测试节点-日本\n" +
            "    type: vmess\n" +
            "    server: 198.51.100.20\n" +
            "    port: 8443\n" +
            "    uuid: aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee\n" +
            "    alterId: 0\n" +
            "    cipher: auto\n" +
            "    tls: true\n" +
            "  - name: 测试节点-美国\n" +
            "    type: trojan\n" +
            "    server: 192.0.2.30\n" +
            "    port: 443\n" +
            "    password: test-password\n" +
            "    sni: example.org\n" +
            "  - name: 测试节点-SS\n" +
            "    type: ss\n" +
            "    server: 203.0.113.40\n" +
            "    port: 8388\n" +
            "    cipher: aes-256-gcm\n" +
            "    password: test-password\n" +
            "  - name: 测试节点-Hy2\n" +
            "    type: hysteria2\n" +
            "    server: 203.0.113.50\n" +
            "    port: 443\n" +
            "    password: test-password\n" +
            "    sni: example.net\n" +
            "  - name: 测试节点-TUIC\n" +
            "    type: tuic\n" +
            "    server: 203.0.113.60\n" +
            "    port: 443\n" +
            "    uuid: 11111111-2222-3333-4444-555555555555\n" +
            "    password: test-password\n" +
            "  - name: 测试节点-SOCKS5\n" +
            "    type: socks5\n" +
            "    server: 203.0.113.70\n" +
            "    port: 1080\n" +
            "  - name: 测试节点-HTTP\n" +
            "    type: http\n" +
            "    server: 203.0.113.80\n" +
            "    port: 8080\n" +
            // 下面 3 个是坏节点，必须被跳过、不能拖垮导入
            "  - name: 坏节点-SS没密码\n" +
            "    type: ss\n" +
            "    server: 203.0.113.90\n" +
            "    port: 8388\n" +
            "    cipher: aes-256-gcm\n" +
            "  - name: 坏节点-未知协议\n" +
            "    type: wireguard\n" +
            "    server: 203.0.113.91\n" +
            "    port: 51820\n" +
            "  - name: 坏节点-没服务器\n" +
            "    type: vless\n" +
            "    port: 443\n" +
            "    uuid: 11111111-2222-3333-4444-555555555555\n"

        val result = SubParser.parse(sub)
        val proxies = result.proxies
        check(proxies.size == 8, "8 个好节点全部解析（vless/vmess/trojan/ss/hysteria2/tuic/socks5/http）")
        check("测试节点-香港" == proxies[0]["name"], "第一个节点名字正确")
        check(result.skipped.size == 3, "3 个坏节点被跳过")
        check(result.skipped[0].contains("坏节点-SS没密码"), "跳过原因记了 SS 没密码")
        check(result.skipped[1].contains("不支持的协议类型"), "跳过原因记了未知协议")
        check(result.skipped[2].contains("缺少服务器地址"), "跳过原因记了没服务器")

        // shadowsocks 写法自动转成 ss
        val ssAlias = "proxies:\n" +
            "  - name: 别名测试\n" +
            "    type: shadowsocks\n" +
            "    server: 203.0.113.100\n" +
            "    port: 8388\n" +
            "    cipher: aes-128-gcm\n" +
            "    password: test-password\n"
        val pAlias = SubParser.parseProxies(ssAlias)
        check("ss" == pAlias[0]["type"], "shadowsocks 自动转成 ss")

        // trusttunnel（v2.3.1）：按服务器上 TT 订阅的实际格式解析
        val ttSub = "proxies:\n" +
            "  - name: 新加坡 TrustTunnel\n" +
            "    type: trusttunnel\n" +
            "    server: tt-singapore.jian.loc.cc\n" +
            "    port: 9443\n" +
            "    username: tt-testuser\n" +
            "    password: test-password\n" +
            "    sni: tt-singapore.jian.loc.cc\n" +
            "    udp: true\n" +
            "  - name: TT没密码\n" +
            "    type: trusttunnel\n" +
            "    server: tt-singapore.jian.loc.cc\n" +
            "    port: 9443\n" +
            "    username: tt-testuser\n" +
            "  - name: TT没用户名\n" +
            "    type: trusttunnel\n" +
            "    server: tt-singapore.jian.loc.cc\n" +
            "    port: 9443\n" +
            "    password: test-password\n"
        val ttResult = SubParser.parse(ttSub)
        check(ttResult.proxies.size == 1, "TT 节点解析进来了")
        check("trusttunnel" == ttResult.proxies[0]["type"], "TT 节点类型保留 trusttunnel")
        check("tt-singapore.jian.loc.cc" == ttResult.proxies[0]["server"], "TT 节点服务器保留")
        check("tt-testuser" == ttResult.proxies[0]["username"], "TT 节点用户名保留")
        check("test-password" == ttResult.proxies[0]["password"], "TT 节点密码保留")
        check(ttResult.proxies[0]["udp"] == true, "TT 节点 udp 保留")
        check(ttResult.skipped.size == 2, "缺密码/缺用户名的 TT 节点被跳过")
        check(ttResult.skipped[0].contains("缺少密码"), "跳过原因记了 TT 没密码")
        check(ttResult.skipped[1].contains("缺少用户名"), "跳过原因记了 TT 没用户名")
        val ttCfg = ConfigGen.buildConfig(ttResult.proxies)
        check(ttCfg.contains("trusttunnel"), "生成的配置里有 trusttunnel 节点")
        check(ttCfg.contains("tt-singapore.jian.loc.cc"), "生成的配置里有 TT 服务器地址")

        // vmess（v2.3.1）：ws + tls、grpc、`id` 写 uuid 的写法都认
        val vmessSub = "proxies:\n" +
            "  - name: VMess-WS节点\n" +
            "    type: vmess\n" +
            "    server: 203.0.113.10\n" +
            "    port: 443\n" +
            "    uuid: 11111111-2222-3333-4444-555555555555\n" +
            "    alterId: 0\n" +
            "    cipher: auto\n" +
            "    tls: true\n" +
            "    servername: example.com\n" +
            "    network: ws\n" +
            "    ws-opts:\n" +
            "      path: /vmess\n" +
            "      headers:\n" +
            "        Host: example.com\n" +
            "  - name: VMess-gRPC节点\n" +
            "    type: vmess\n" +
            "    server: 203.0.113.11\n" +
            "    port: 443\n" +
            "    uuid: 22222222-3333-4444-5555-666666666666\n" +
            "    alterId: 0\n" +
            "    cipher: auto\n" +
            "    network: grpc\n" +
            "    grpc-opts:\n" +
            "      grpc-service-name: vmess-grpc\n" +
            "  - name: VMess-id写法\n" +
            "    type: vmess\n" +
            "    server: 203.0.113.12\n" +
            "    port: 443\n" +
            "    id: 33333333-4444-5555-6666-777777777777\n" +
            "    alterId: 0\n" +
            "  - name: VMess没uuid\n" +
            "    type: vmess\n" +
            "    server: 203.0.113.13\n" +
            "    port: 443\n" +
            "    alterId: 0\n"
        val vmessResult = SubParser.parse(vmessSub)
        check(vmessResult.proxies.size == 3, "VMess 三种写法都解析进来了")
        check("vmess" == vmessResult.proxies[0]["type"], "VMess 节点类型保留 vmess")
        check("ws" == vmessResult.proxies[0]["network"], "VMess ws 传输层保留")
        check(vmessResult.proxies[0]["ws-opts"] != null, "VMess ws-opts 保留")
        check("grpc" == vmessResult.proxies[1]["network"], "VMess grpc 传输层保留")
        check(vmessResult.proxies[1]["grpc-opts"] != null, "VMess grpc-opts 保留")
        check(
            "33333333-4444-5555-6666-777777777777" == vmessResult.proxies[2]["uuid"],
            "VMess 的 id 写法自动转成 uuid"
        )
        check(vmessResult.skipped.size == 1, "没 uuid 的 VMess 节点被跳过")
        check(vmessResult.skipped[0].contains("缺少 uuid"), "跳过原因记了 VMess 没 uuid")
        val vmessCfg = ConfigGen.buildConfig(vmessResult.proxies)
        check(vmessCfg.contains("vmess"), "生成的配置里有 vmess 节点")
        check(vmessCfg.contains("grpc-service-name"), "生成的配置里有 grpc 配置")

        // anytls（v2.3.1）：只做 App 端解析与配置
        val anytlsSub = "proxies:\n" +
            "  - name: AnyTLS节点\n" +
            "    type: anytls\n" +
            "    server: 203.0.113.20\n" +
            "    port: 443\n" +
            "    password: anytls-password\n" +
            "    sni: example.com\n" +
            "  - name: AnyTLS没密码\n" +
            "    type: anytls\n" +
            "    server: 203.0.113.21\n" +
            "    port: 443\n"
        val anytlsResult = SubParser.parse(anytlsSub)
        check(anytlsResult.proxies.size == 1, "AnyTLS 节点解析进来了")
        check("anytls" == anytlsResult.proxies[0]["type"], "AnyTLS 节点类型保留 anytls")
        check("anytls-password" == anytlsResult.proxies[0]["password"], "AnyTLS 节点密码保留")
        check(anytlsResult.skipped.size == 1, "没密码的 AnyTLS 节点被跳过")
        check(anytlsResult.skipped[0].contains("缺少密码"), "跳过原因记了 AnyTLS 没密码")
        val anytlsCfg = ConfigGen.buildConfig(anytlsResult.proxies)
        check(anytlsCfg.contains("anytls"), "生成的配置里有 anytls 节点")

        // 全坏的订阅：parseProxies 抛异常
        val allBad = "proxies:\n" +
            "  - name: 全坏\n" +
            "    type: wireguard\n" +
            "    server: 203.0.113.101\n" +
            "    port: 51820\n"
        var threw = false
        try {
            SubParser.parseProxies(allBad)
        } catch (e: Exception) {
            threw = true
        }
        check(threw, "全是坏节点时 parseProxies 抛异常")

        // ---- ConfigGen：策略组与模式 ----
        val cfg = ConfigGen.buildConfig(proxies)
        check(cfg.contains("mixed-port: 7890"), "config 有 mixed-port")
        check(cfg.contains("MATCH,PROXY"), "config 有 MATCH 规则")
        check(cfg.contains("fake-ip-range: 198.18.0.1/16"), "config 有 fake-ip DNS")
        check(!cfg.contains("tun:"), "config 里没有 tun 段")
        check(cfg.contains("external-controller: 127.0.0.1:9090"), "config 开了外部控制端口（测延迟用）")
        check(cfg.contains("name: " + ConfigGen.AUTO_GROUP_NAME), "config 有自动选择组")
        check(cfg.contains("type: url-test"), "自动选择组是 url-test 类型")
        check(cfg.contains("name: " + ConfigGen.GLOBAL_GROUP_NAME), "config 有 GLOBAL 组")
        check(cfg.contains("测试节点-Hy2"), "Hy2 节点写进了 config")
        check(cfg.contains("测试节点-TUIC"), "TUIC 节点写进了 config")
        check(cfg.contains("mode: rule"), "默认是 rule 模式")
        // v2.1：不传 geoReady 时默认保底规则（fail-safe，数据库缺了核心也能起）
        check(!cfg.contains("GEOSITE"), "默认配置（geo 未就绪）不含 GEOSITE 规则")
        check(!cfg.contains("GEOIP"), "默认配置（geo 未就绪）不含 GEOIP 规则")

        val cfgGlobal = ConfigGen.buildConfig(proxies, ConfigGen.MODE_GLOBAL)
        check(cfgGlobal.contains("mode: global"), "global 模式写进 config")
        val cfgDirect = ConfigGen.buildConfig(proxies, ConfigGen.MODE_DIRECT)
        check(cfgDirect.contains("mode: direct"), "direct 模式写进 config")
        val cfgBadMode = ConfigGen.buildConfig(proxies, "bogus")
        check(cfgBadMode.contains("mode: rule"), "非法模式回落到 rule")

        // ---- v2.1 分流规则 ----
        val cfgFull = ConfigGen.buildConfig(proxies, ConfigGen.MODE_RULE, true)
        val iPrivate = cfgFull.indexOf("GEOSITE,PRIVATE,DIRECT")
        val iAds = cfgFull.indexOf("GEOSITE,CATEGORY-ADS-ALL,REJECT")
        val iCn = cfgFull.indexOf("GEOSITE,CN,DIRECT")
        val iGeoIp = cfgFull.indexOf("GEOIP,CN,DIRECT,no-resolve")
        val iMatch = cfgFull.indexOf("MATCH,PROXY")
        check(iPrivate >= 0, "完整规则有 GEOSITE,PRIVATE,DIRECT")
        check(iAds >= 0, "完整规则有 GEOSITE,CATEGORY-ADS-ALL,REJECT")
        check(iCn >= 0, "完整规则有 GEOSITE,CN,DIRECT")
        check(iGeoIp >= 0, "完整规则有 GEOIP,CN,DIRECT,no-resolve")
        check(iMatch >= 0, "完整规则最后有 MATCH,PROXY")
        check(
            iPrivate < iAds && iAds < iCn && iCn < iGeoIp && iGeoIp < iMatch,
            "规则顺序：PRIVATE → 广告拦截 → CN → GEOIP,CN → MATCH（广告放 CN 前面才拦得住国内广告域名）"
        )
        check(cfgFull.contains("mode: rule"), "完整规则仍是 rule 模式")

        val cfgFallback = ConfigGen.buildConfig(proxies, ConfigGen.MODE_RULE, false)
        check(cfgFallback.contains("MATCH,PROXY"), "保底规则有 MATCH,PROXY")
        check(!cfgFallback.contains("GEOSITE"), "保底规则不含 GEOSITE")
        check(!cfgFallback.contains("GEOIP"), "保底规则不含 GEOIP")

        // global / direct 模式不受 geoReady 影响（v2 原样不动）
        val cfgGlobalGeo = ConfigGen.buildConfig(proxies, ConfigGen.MODE_GLOBAL, true)
        check(!cfgGlobalGeo.contains("GEOSITE"), "global 模式即使 geo 就绪也不加分流规则")
        check(cfgGlobalGeo.contains("MATCH,PROXY"), "global 模式仍只有 MATCH,PROXY")
        val cfgDirectGeo = ConfigGen.buildConfig(proxies, ConfigGen.MODE_DIRECT, true)
        check(!cfgDirectGeo.contains("GEOSITE"), "direct 模式即使 geo 就绪也不加分流规则")

        // ---- v2.1 GeoData ----
        val tmpDir = File(
            System.getProperty("java.io.tmpdir"), "jcclash-geo-test-" + System.nanoTime()
        )
        tmpDir.mkdirs()
        val fakeDat = ByteArray(200 * 1024) // 200KB，超过 MIN_SIZE
        java.util.Arrays.fill(fakeDat, 7.toByte())
        val dest = File(tmpDir, GeoData.GEOSITE_FILE)
        check(!GeoData.isValid(dest), "不存在的文件 isValid 为 false")
        val small = File(tmpDir, "small.dat")
        writeBytes(small, ByteArray(10))
        check(!GeoData.isValid(small), "太小的文件（截断）isValid 为 false")
        check(
            GeoData.copyIfNeeded(
                java.io.ByteArrayInputStream(fakeDat), dest
            ), "缺文件时 copyIfNeeded 拷一份返回 true"
        )
        check(GeoData.isValid(dest), "拷完的文件 isValid 为 true")
        check(dest.length() == fakeDat.size.toLong(), "拷完的文件大小正确")
        check(
            GeoData.copyIfNeeded(
                java.io.ByteArrayInputStream(ByteArray(10)), dest
            ),
            "文件已有效时 copyIfNeeded 直接返回 true，不覆盖"
        )
        check(dest.length() == fakeDat.size.toLong(), "已有效的文件不会被小数据覆盖")
        check(
            !GeoData.copyIfNeeded(null, File(tmpDir, "x.dat")),
            "输入流为 null 时 copyIfNeeded 返回 false"
        )
        val home = File(tmpDir, "home")
        home.mkdirs()
        check(
            GeoData.ensureFiles(
                java.io.ByteArrayInputStream(fakeDat),
                java.io.ByteArrayInputStream(fakeDat), home
            ),
            "两个文件都拷好时 ensureFiles 返回 true"
        )
        check(File(home, GeoData.GEOSITE_FILE).exists(), "ensureFiles 拷好了 geosite.dat")
        check(File(home, GeoData.GEOIP_FILE).exists(), "ensureFiles 拷好了 geoip.metadb")
        check(
            !GeoData.ensureFiles(null, null, File(tmpDir, "home2")),
            "两个流都为 null 时 ensureFiles 返回 false"
        )

        val sel = ConfigGen.selectedMapJson("测试节点-香港")
        check(sel.contains("\"PROXY\":\"测试节点-香港\""), "selected-map 有 PROXY")
        check(sel.contains("\"GLOBAL\":\"测试节点-香港\""), "selected-map 有 GLOBAL")
        val selAuto = ConfigGen.selectedMapJson(ConfigGen.AUTO_GROUP_NAME)
        check(selAuto.contains(ConfigGen.AUTO_GROUP_NAME), "selected-map 能选自动选择")

        // ---- DelayTester：URL 拼接与 JSON 解析 ----
        val delayUrl = DelayTester.delayUrl(
            "测试节点-香港",
            DelayTester.DEFAULT_TEST_URL, 5000
        )
        check(delayUrl.startsWith("http://127.0.0.1:9090/proxies/"), "测延迟走本机 9090 端口")
        check(delayUrl.contains("timeout=5000"), "测延迟 URL 带超时参数")
        check(delayUrl.contains("generate_204"), "测延迟 URL 是 generate_204")
        check(DelayTester.parseDelayJson("{\"delay\": 123}") == 123, "delay JSON 解析出 123ms")
        check(DelayTester.parseDelayJson("{\"delay\": 0}") == -1, "delay 为 0 视为失败")
        check(DelayTester.parseDelayJson("not json") == -1, "非法 JSON 返回 -1")
        check(DelayTester.parseDelayJson(null) == -1, "空 JSON 返回 -1")

        // ---- tailscale（v2.4.2）：没有 server / port，靠 auth-key 注册 ----
        // auth-key 是测试用的假密钥（tskey-auth- + 占位字符），只测解析与
        // 配置生成，不会拿它连任何服务器。
        val tsSub = "proxies:\n" +
            "  - name: Tailscale-家里\n" +
            "    type: tailscale\n" +
            "    auth-key: tskey-auth-TESTTESTTESTTESTTEST\n" +
            "    hostname: jc-phone\n" +
            "    control-url: https://controlplane.tailscale.com\n" +
            "    udp: true\n" +
            "  - name: Tailscale-公司\n" +
            "    type: tailscale\n" +
            "    auth-key: tskey-auth-TESTTESTTESTTESTTEST2\n" +
            "    state-dir: ./my-ts-state\n" +
            "  - name: TS没密钥\n" +
            "    type: tailscale\n" +
            "  - name: TS控制面写错\n" +
            "    type: tailscale\n" +
            "    auth-key: tskey-auth-TESTTESTTESTTESTTEST3\n" +
            "    control-url: controlplane.tailscale.com\n"
        val tsResult = SubParser.parse(tsSub)
        check(tsResult.proxies.size == 2, "Tailscale 节点解析进来了（没 server/port 也能进）")
        check("tailscale" == tsResult.proxies[0]["type"], "Tailscale 节点类型保留 tailscale")
        check(
            "tskey-auth-TESTTESTTESTTESTTEST" == tsResult.proxies[0]["auth-key"],
            "Tailscale 节点 auth-key 保留"
        )
        check("jc-phone" == tsResult.proxies[0]["hostname"], "Tailscale 节点 hostname 保留")
        check(
            "https://controlplane.tailscale.com" == tsResult.proxies[0]["control-url"],
            "Tailscale 节点 control-url 保留"
        )
        check(tsResult.proxies[0]["udp"] == true, "Tailscale 节点 udp 保留")
        check(tsResult.skipped.size == 2, "缺 auth-key / control-url 写错的 TS 节点被跳过")
        check(tsResult.skipped[0].contains("缺少 auth-key"), "跳过原因记了 TS 没 auth-key")
        check(tsResult.skipped[1].contains("control-url"), "跳过原因记了 TS control-url 写错")
        val tsCfg = ConfigGen.buildConfig(tsResult.proxies)
        check(tsCfg.contains("tailscale"), "生成的配置里有 tailscale 节点")
        check(tsCfg.contains("tskey-auth-TESTTESTTESTTESTTEST"), "生成的配置里有 TS auth-key")
        check(tsCfg.contains("state-dir: tailscale"), "没写 state-dir 的 TS 节点补了默认 tailscale")
        check(tsCfg.contains("state-dir: tailscale-2") == false, "只有一个缺 state-dir 的节点时不编 tailscale-2")
        check(tsCfg.contains("./my-ts-state"), "自己写了 state-dir 的 TS 节点保持原样")
        check("Tailscale" == ProtocolFilter.labelFor("tailscale"), "Tailscale 徽章文案正确")
        // 两个缺 state-dir 的节点：第二个补 tailscale-2，不共用一个目录
        val tsTwo = SubParser.parseProxies(
            "proxies:\n" +
                "  - name: TS甲\n" +
                "    type: tailscale\n" +
                "    auth-key: tskey-auth-TESTTESTTESTTESTTEST\n" +
                "  - name: TS乙\n" +
                "    type: tailscale\n" +
                "    auth-key: tskey-auth-TESTTESTTESTTESTTEST2\n"
        )
        val tsTwoCfg = ConfigGen.buildConfig(tsTwo)
        check(tsTwoCfg.contains("state-dir: tailscale"), "第一个缺 state-dir 的 TS 节点补 tailscale")
        check(tsTwoCfg.contains("state-dir: tailscale-2"), "第二个缺 state-dir 的 TS 节点补 tailscale-2")

        // base64 订阅
        val b64 = java.util.Base64.getEncoder()
            .encodeToString(sub.toByteArray(Charsets.UTF_8))
        val p2 = SubParser.parse(b64)
        check(p2.proxies.size == 8, "base64 订阅解析出 8 个节点")
        check(p2.skipped.size == 3, "base64 订阅同样跳过 3 个坏节点")

        println("ALL PARSER/CONFIG TESTS PASSED ($passed checks)")
    }
}
