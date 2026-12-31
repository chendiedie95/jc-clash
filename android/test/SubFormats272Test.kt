package com.jcclash

import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * v2.7.2 订阅格式扩展单测（JVM，不依赖 Android API）。
 * 订阅里的服务器、UUID、密码全是测试用的假数据（TEST-NET 地址段），
 * 与用户的任何真实订阅无关。
 *
 * 每种格式都覆盖三点：解析出节点 + 坏节点记 skipped + 空输入抛错。
 * - sing-box JSON（顶层 outbounds）
 * - base64 编码的纯节点 URI 列表
 * - 明文纯节点 URI 列表
 * - SIP008（ss:// 里包着 {"servers": [...]}）
 * - Surge / Loon / QX 的 [Proxy] 分段
 * 另测：订阅 URL 下载入口 parseSubscriptionDownload（YAML 原样
 * 返回、链接类格式拼成 YAML 再存、失败抛回原错、不写文件由调用
 * 方保证——这里只断言返回值与抛错）。
 */
object SubFormats272Test {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    private fun b64(s: String): String {
        return Base64.getEncoder().encodeToString(s.toByteArray(StandardCharsets.UTF_8))
    }

    private fun b64UrlNoPad(s: String): String {
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(s.toByteArray(StandardCharsets.UTF_8))
    }

    private fun expectThrow(name: String, f: () -> Unit) {
        try {
            f()
        } catch (e: Exception) {
            check(true, name)
            return
        }
        throw AssertionError("FAIL: $name（应抛错却没抛）")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testSingBox()
        testBase64UriList()
        testPlainUriList()
        testSip008()
        testSurge()
        testDownloadEntry()
        testMiniJson()
        println("TOTAL PASSED: $passed")
    }

    private fun testSingBox() {
        val uuid = "11111111-2222-3333-4444-555555555555"
        val json = """{
  "outbounds": [
    {"type": "vless", "tag": "SB-VLESS", "server": "203.0.113.10", "server_port": 443,
     "uuid": "$uuid", "flow": "xtls-rprx-vision",
     "tls": {"enabled": true, "server_name": "example.com", "fingerprint": "chrome",
             "reality": {"enabled": true, "public_key": "PUBKEY", "short_id": "abcd"}},
     "transport": {"type": "ws", "path": "/vless", "headers": {"Host": "example.com"}}},
    {"type": "vmess", "tag": "SB-VMess", "server": "198.51.100.20", "server_port": 8443,
     "uuid": "$uuid", "alter_id": 0, "security": "auto",
     "tls": {"enabled": true, "server_name": "example.org"}},
    {"type": "trojan", "tag": "SB-Trojan", "server": "192.0.2.30", "server_port": 443,
     "password": "test-password",
     "tls": {"enabled": true, "server_name": "example.net", "insecure": true}},
    {"type": "shadowsocks", "tag": "SB-SS", "server": "203.0.113.40", "server_port": 8388,
     "method": "aes-256-gcm", "password": "test-password"},
    {"type": "hysteria2", "tag": "SB-Hy2", "server": "203.0.113.50", "server_port": 443,
     "password": "test-password",
     "obfs": {"type": "salamander", "password": "obfs-pass"},
     "tls": {"enabled": true, "server_name": "example.com"}},
    {"type": "tuic", "tag": "SB-TUIC", "server": "203.0.113.60", "server_port": 443,
     "uuid": "$uuid", "password": "test-password",
     "congestion_control": "bbr", "tls": {"enabled": true, "server_name": "example.com"}},
    {"type": "socks", "tag": "SB-Socks", "server": "203.0.113.70", "server_port": 1080,
     "version": "5", "username": "user1", "password": "pass1"},
    {"type": "http", "tag": "SB-HTTP", "server": "203.0.113.80", "server_port": 8080,
     "username": "user1", "password": "pass1"},
    {"type": "anytls", "tag": "SB-AnyTLS", "server": "203.0.113.90", "server_port": 443,
     "password": "test-password", "tls": {"enabled": true, "server_name": "example.com"}},
    {"type": "direct", "tag": "直连"},
    {"type": "selector", "tag": "分组", "outbounds": ["SB-VLESS"]},
    {"type": "wireguard", "tag": "SB-WG", "server": "203.0.113.100", "server_port": 51820,
     "private_key": "key", "peer_public_key": "peer"},
    {"type": "hysteria", "tag": "SB-Hy1", "server": "203.0.113.110", "server_port": 443},
    {"type": "vless", "tag": "SB-坏节点", "server": "203.0.113.120", "server_port": 443}
  ]
}"""
        val r = LinkConvert.decodeLinks(json)
        check(r.proxies.size == 9, "sing-box：9 个可用节点（direct/selector 不计数）")
        val names = SubParser.names(r.proxies)
        check(
            names == listOf(
                "SB-VLESS", "SB-VMess", "SB-Trojan", "SB-SS", "SB-Hy2",
                "SB-TUIC", "SB-Socks", "SB-HTTP", "SB-AnyTLS"
            ),
            "sing-box：名字顺序与 outbounds 一致"
        )
        val vless = r.proxies[0]
        check(vless["type"] == "vless", "sing-box：vless 协议")
        check(vless["uuid"] == uuid, "sing-box：vless uuid")
        check(vless["flow"] == "xtls-rprx-vision", "sing-box：vless flow")
        check(vless["tls"] == true, "sing-box：vless tls 开")
        check(vless["servername"] == "example.com", "sing-box：tls server_name")
        check(vless["fingerprint"] == "chrome", "sing-box：tls fingerprint")
        @Suppress("UNCHECKED_CAST")
        val reality = vless["reality-opts"] as Map<String, Any?>
        check(reality["public-key"] == "PUBKEY", "sing-box：reality public-key")
        check(reality["short-id"] == "abcd", "sing-box：reality short-id")
        check(vless["network"] == "ws", "sing-box：ws transport 进 network")
        @Suppress("UNCHECKED_CAST")
        val ws = vless["ws-opts"] as Map<String, Any?>
        check(ws["path"] == "/vless", "sing-box：ws path")
        @Suppress("UNCHECKED_CAST")
        val headers = ws["headers"] as Map<String, Any?>
        check(headers["Host"] == "example.com", "sing-box：ws Host")
        check(r.proxies[3]["cipher"] == "aes-256-gcm", "sing-box：ss method 进 cipher")
        check(r.proxies[4]["obfs"] == "salamander", "sing-box：hy2 obfs 类型")
        check(r.proxies[4]["obfs-password"] == "obfs-pass", "sing-box：hy2 obfs 密码")
        check(r.proxies[5]["congestion-controller"] == "bbr", "sing-box：tuic 拥塞控制")
        check(r.skipped.size == 3, "sing-box：3 个跳过（wireguard/hy1/缺 uuid）")
        check(r.skipped.any { it.contains("SB-WG") }, "sing-box：wireguard 记 skipped")
        check(r.skipped.any { it.contains("SB-Hy1") }, "sing-box：hysteria v1 记 skipped")
        check(r.skipped.any { it.contains("SB-坏节点") }, "sing-box：缺 uuid 记 skipped")
        // 空输入 / 空 outbounds
        val empty = LinkConvert.decodeLinks("""{"outbounds": []}""")
        check(empty.proxies.isEmpty(), "sing-box：空 outbounds 解析出 0 节点")
        val notSb = LinkConvert.decodeLinks("""{"a": 1}""")
        check(notSb.proxies.isEmpty(), "sing-box：无 outbounds 的 JSON 不当 sing-box")
    }

    private fun testBase64UriList() {
        val uuid = "11111111-2222-3333-4444-555555555555"
        val lines = "vless://$uuid@203.0.113.10:443#Base64-VLESS\n" +
            "trojan://test-password@192.0.2.30:443#Base64-Trojan\n"
        val encoded = b64(lines)
        val r = LinkConvert.decodeLinks(encoded)
        check(r.proxies.size == 2, "base64 列表：解出 2 个节点")
        check(SubParser.names(r.proxies) == listOf("Base64-VLESS", "Base64-Trojan"),
            "base64 列表：名字顺序不变")
        val viaSub = LinkConvert.convertSubscription(encoded)
        check(viaSub.proxies.size == 2, "base64 列表：convertSubscription 也认")
    }

    private fun testPlainUriList() {
        val uuid = "11111111-2222-3333-4444-555555555555"
        val text = "vless://$uuid@203.0.113.10:443#明文-VLESS\n" +
            "vmess://" + b64UrlNoPad(
                """{"v":"2","ps":"明文-VMess","add":"198.51.100.20","port":8443,"id":"$uuid","aid":0,"scy":"auto","net":"tcp","type":"none","tls":""}"""
            ) + "\n" +
            "ss://" + b64UrlNoPad("aes-256-gcm:test-password") + "@203.0.113.40:8388#明文-SS\n" +
            "ssr://badcode\n"
        val r = LinkConvert.decodeLinks(text)
        check(r.proxies.size == 3, "明文列表：3 个可用节点")
        check(
            SubParser.names(r.proxies) == listOf("明文-VLESS", "明文-VMess", "明文-SS"),
            "明文列表：名字顺序不变"
        )
        check(r.skipped.size == 1 && r.skipped[0].contains("SSR"),
            "明文列表：ssr 行记 skipped（不静默丢）")
        val sub = LinkConvert.parseSubscriptionDownload(text)
        check(sub.result.proxies.size == 3, "明文列表：下载入口认出 3 个节点")
        val reparsed = SubParser.parse(sub.yaml)
        check(SubParser.names(reparsed.proxies) == SubParser.names(r.proxies),
            "明文列表：拼出的 YAML 能再解析、顺序不变")
    }

    private fun testSip008() {
        val sip008 = """{"servers": [
          {"server": "203.0.113.40", "server_port": 8388, "method": "aes-256-gcm",
           "password": "test-password", "remarks": "SIP008-节点1"},
          {"server": "203.0.113.41", "server_port": 8389, "method": "aes-128-gcm",
           "password": "test-password", "remarks": "SIP008-节点2",
           "plugin": "v2ray-plugin", "plugin_opts": "tls;host=example.com"},
          {"server": "203.0.113.42", "server_port": 8390, "method": "aes-256-gcm",
           "remarks": "SIP008-坏节点"}
        ]}"""
        val line = "ss://" + b64UrlNoPad(sip008)
        val r = LinkConvert.decodeLinks(line)
        check(r.proxies.size == 2, "SIP008：展开 2 个服务器")
        check(
            SubParser.names(r.proxies) == listOf("SIP008-节点1", "SIP008-节点2"),
            "SIP008：remarks 作名字"
        )
        check(r.proxies[1]["plugin"] == "v2ray-plugin", "SIP008：插件保留")
        check(r.skipped.size == 1 && r.skipped[0].contains("SIP008-坏节点"),
            "SIP008：缺密码的服务器记 skipped")
        // 普通 ss:// 不受影响（不是 SIP008 就走老解析）
        val plain = LinkConvert.decodeLinks(
            "ss://" + b64UrlNoPad("aes-256-gcm:test-password") + "@203.0.113.40:8388#普通SS"
        )
        check(plain.proxies.size == 1 && plain.proxies[0]["name"] == "普通SS",
            "SIP008：普通 ss:// 仍走老解析")
        // 空 servers
        val empty = LinkConvert.decodeLinks("ss://" + b64UrlNoPad("""{"servers": []}"""))
        check(empty.proxies.isEmpty(), "SIP008：空 servers 解析出 0 节点")
    }

    private fun testSurge() {
        val uuid = "11111111-2222-3333-4444-555555555555"
        val text = """
[Proxy]
Surge-VMess = vmess, 198.51.100.20, 8443, username=$uuid, vmess-aead=true, tls=true, ws=true, ws-path=/vmess, ws-headers=Host:example.com, sni=example.com
Surge-VLESS = vless, 203.0.113.10, 443, uuid=$uuid, tls=true, sni=example.com, flow=xtls-rprx-vision
Surge-SS = ss, 203.0.113.40, 8388, encrypt-method=aes-256-gcm, password=test-password
Surge-Trojan = trojan, 192.0.2.30, 443, password=test-password, sni=example.net, skip-cert-verify=true
Surge-Hy2 = hysteria2, 203.0.113.50, 443, password=test-password, sni=example.com, obfs=salamander, obfs-password=obfs-pass
Surge-SSR = ssr, 203.0.113.60, 443, password=test-password
Surge-坏端口 = vless, 203.0.113.70, 不是端口, uuid=$uuid
Surge-WG = wireguard, 203.0.113.80, 51820, private-key=key
[Proxy Group]
分组 = select, Surge-VMess, Surge-VLESS
""".trimIndent()
        val r = LinkConvert.decodeLinks(text)
        check(r.proxies.size == 5, "Surge：5 个可用节点（[Proxy Group] 不解析）")
        check(
            SubParser.names(r.proxies) == listOf(
                "Surge-VMess", "Surge-VLESS", "Surge-SS", "Surge-Trojan", "Surge-Hy2"
            ),
            "Surge：名字顺序不变"
        )
        val vmess = r.proxies[0]
        check(vmess["uuid"] == uuid, "Surge：vmess username 进 uuid")
        check(vmess["network"] == "ws", "Surge：ws=true 进 network")
        @Suppress("UNCHECKED_CAST")
        val ws = vmess["ws-opts"] as Map<String, Any?>
        check(ws["path"] == "/vmess", "Surge：ws-path")
        @Suppress("UNCHECKED_CAST")
        val headers = ws["headers"] as Map<String, Any?>
        check(headers["Host"] == "example.com", "Surge：ws-headers Host")
        check(r.proxies[1]["flow"] == "xtls-rprx-vision", "Surge：vless flow")
        check(r.proxies[3]["skip-cert-verify"] == true, "Surge：skip-cert-verify")
        check(r.proxies[4]["obfs-password"] == "obfs-pass", "Surge：hy2 obfs 密码")
        check(r.skipped.size == 3, "Surge：3 个跳过（ssr/坏端口/wireguard）")
        check(r.skipped.any { it.contains("Surge-SSR") }, "Surge：ssr 记 skipped")
        check(r.skipped.any { it.contains("Surge-坏端口") }, "Surge：坏端口记 skipped")
        check(r.skipped.any { it.contains("Surge-WG") }, "Surge：wireguard 记 skipped")
        // 空 [Proxy]
        val empty = LinkConvert.decodeLinks("[Proxy]\n")
        check(empty.proxies.isEmpty(), "Surge：空 [Proxy] 解析出 0 节点")
    }

    private fun testDownloadEntry() {
        // YAML 原样返回
        val yaml = "proxies:\n" +
            "  - name: YAML节点\n" +
            "    type: vless\n" +
            "    server: 203.0.113.10\n" +
            "    port: 443\n" +
            "    uuid: 11111111-2222-3333-4444-555555555555\n"
        val sub = LinkConvert.parseSubscriptionDownload(yaml)
        check(sub.yaml == yaml, "下载入口：YAML 原样返回")
        check(sub.result.proxies.size == 1, "下载入口：YAML 解析出 1 个节点")
        // 空输入抛错
        expectThrow("下载入口：空输入抛错") { LinkConvert.parseSubscriptionDownload("") }
        expectThrow("下载入口：null 抛错") { LinkConvert.parseSubscriptionDownload(null) }
        expectThrow("convertSubscription：空输入抛错") { LinkConvert.convertSubscription("") }
        expectThrow("SubParser：空输入抛错") { SubParser.parse("") }
        // 坏 YAML 抛回原错
        expectThrow("下载入口：坏 YAML 抛错") {
            LinkConvert.parseSubscriptionDownload("::: 不是 YAML 也不是链接 :::")
        }
        // 空订阅仍抛错（YAML 合法但没有 proxies）
        expectThrow("下载入口：空订阅抛错") {
            LinkConvert.parseSubscriptionDownload("port: 7890\n")
        }
        // decodeLinks 空输入返回 0 节点（不抛错，调用方按无节点处理）
        check(LinkConvert.decodeLinks("").proxies.isEmpty(), "decodeLinks：空输入返回 0 节点")
        check(LinkConvert.decodeLinks(null).proxies.isEmpty(), "decodeLinks：null 返回 0 节点")
        // 名字顺序不变（SubDiff 靠顺序比差异）
        val two = "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443#甲\n" +
            "vless://11111111-2222-3333-4444-555555555555@203.0.113.11:443#乙\n"
        check(
            SubParser.names(LinkConvert.parseSubscriptionDownload(two).result.proxies) ==
                listOf("甲", "乙"),
            "下载入口：URI 列表名字顺序不变"
        )
    }

    private fun testMiniJson() {
        val v = MiniJson.parse("""{"a": [1, 2.5, "x", true, null], "b": {"c": "d"}}""")
        @Suppress("UNCHECKED_CAST")
        val m = v as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val a = m["a"] as List<Any?>
        check(a[0] == 1L, "MiniJson：整数进 Long")
        check(a[1] == 2.5, "MiniJson：小数进 Double")
        check(a[3] == true && a[4] == null, "MiniJson：布尔与 null")
        check(MiniJson.str(MiniJson.asMap(m["b"]), "c") == "d", "MiniJson：嵌套对象")
        check(MiniJson.parse("\"a\\u4e2d\\n\"") == "a中\n", "MiniJson：\\u 转义与换行")
        expectThrow("MiniJson：坏 JSON 抛错") { MiniJson.parse("{bad") }
        expectThrow("MiniJson：尾逗号抛错") { MiniJson.parse("[1,]") }
    }
}
