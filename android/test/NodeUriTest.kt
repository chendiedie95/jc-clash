package com.jcclash

import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * JVM 单测：单节点分享 URI 解析（小火箭分享码）。
 * 覆盖：vless（tcp/ws/grpc/reality）、vmess JSON、trojan、ss 三种写法
 * 与插件参数、hy2、tuic、anytls、socks5、http，以及 ssr 拒绝与
 * 各类非法输入。名字、服务器、端口、密码、传输层字段都要对上。
 */
object NodeUriTest {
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

    @JvmStatic
    fun main(args: Array<String>) {
        testVless()
        testVmess()
        testTrojan()
        testSs()
        testHy2()
        testTuic()
        testAnyTls()
        testSocksHttp()
        testReject()
        println("TOTAL PASSED: $passed")
    }

    private fun testVless() {
        val uuid = "11111111-2222-3333-4444-555555555555"
        val p = NodeUriParser.parse(
            "vless://$uuid@203.0.113.10:443#测试VLESS"
        )
        check(p["type"] == "vless", "vless：协议")
        check(p["server"] == "203.0.113.10", "vless：服务器")
        check(p["port"] == 443, "vless：端口")
        check(p["uuid"] == uuid, "vless：uuid")
        check(p["name"] == "测试VLESS", "vless：名字取 # 后面")
        val w = NodeUriParser.parse(
            "vless://$uuid@203.0.113.10:443?encryption=none&security=tls&sni=example.com" +
                "&fp=chrome&type=ws&path=%2Fvless&host=example.com#WS节点"
        )
        check(w["tls"] == true, "vless：security=tls 开 TLS")
        check(w["servername"] == "example.com", "vless：sni 进 servername")
        check(w["fingerprint"] == "chrome", "vless：fp 进 fingerprint")
        check(w["network"] == "ws", "vless：type=ws 进 network")
        @Suppress("UNCHECKED_CAST")
        val ws = w["ws-opts"] as Map<String, Any?>
        check(ws["path"] == "/vless", "vless：ws path")
        @Suppress("UNCHECKED_CAST")
        val headers = ws["headers"] as Map<String, Any?>
        check(headers["Host"] == "example.com", "vless：ws Host")
        val r = NodeUriParser.parse(
            "vless://$uuid@203.0.113.10:443?encryption=none&security=reality" +
                "&sni=example.com&fp=chrome&pbk=PUBLICKEY&sid=abcd&type=tcp#Reality节点"
        )
        check(r["tls"] == true, "vless：reality 也开 TLS")
        @Suppress("UNCHECKED_CAST")
        val reality = r["reality-opts"] as Map<String, Any?>
        check(reality["public-key"] == "PUBLICKEY", "vless：reality public-key")
        check(reality["short-id"] == "abcd", "vless：reality short-id")
        val g = NodeUriParser.parse(
            "vless://$uuid@203.0.113.10:443?encryption=none&security=tls" +
                "&sni=example.com&type=grpc&serviceName=grpcsvc#GRPC节点"
        )
        check(g["network"] == "grpc", "vless：type=grpc")
        @Suppress("UNCHECKED_CAST")
        val grpc = g["grpc-opts"] as Map<String, Any?>
        check(grpc["grpc-service-name"] == "grpcsvc", "vless：grpc service 名")
        val noname = NodeUriParser.parse("vless://$uuid@203.0.113.10:443")
        check(noname["name"] == "203.0.113.10:443", "vless：没名字就用 host:port")
        val v6 = NodeUriParser.parse("vless://$uuid@[2001:db8::1]:443#IPv6节点")
        check(v6["server"] == "2001:db8::1", "vless：IPv6 地址")
    }

    private fun testVmess() {
        val uuid = "11111111-2222-3333-4444-555555555555"
        val json = "{" +
            "\"v\":\"2\",\"ps\":\"测试VMess\",\"add\":\"203.0.113.11\",\"port\":\"443\"," +
            "\"id\":\"$uuid\",\"aid\":\"0\",\"net\":\"ws\",\"type\":\"none\"," +
            "\"host\":\"example.com\",\"path\":\"/vmess\",\"tls\":\"tls\"," +
            "\"sni\":\"example.com\",\"scy\":\"auto\"}"
        val p = NodeUriParser.parse("vmess://" + b64(json))
        check(p["type"] == "vmess", "vmess：协议")
        check(p["server"] == "203.0.113.11", "vmess：服务器")
        check(p["port"] == 443, "vmess：端口（字符串也认）")
        check(p["uuid"] == uuid, "vmess：id 进 uuid")
        check(p["name"] == "测试VMess", "vmess：ps 进名字")
        check(p["network"] == "ws", "vmess：net 进 network")
        check(p["tls"] == true, "vmess：tls 开")
        check(p["servername"] == "example.com", "vmess：sni")
        @Suppress("UNCHECKED_CAST")
        val ws = p["ws-opts"] as Map<String, Any?>
        check(ws["path"] == "/vmess", "vmess：ws path")
        // URL-safe、缺 padding 的 base64 也认
        val p2 = NodeUriParser.parse("vmess://" + b64UrlNoPad(json))
        check(p2["uuid"] == uuid, "vmess：URL-safe 缺 padding 也认")
        // tcp + 不开 tls
        val jsonTcp = json.replace("\"net\":\"ws\"", "\"net\":\"tcp\"")
            .replace(",\"tls\":\"tls\"", "")
        val p3 = NodeUriParser.parse("vmess://" + b64(jsonTcp))
        check(p3["network"] == "tcp", "vmess：tcp 不写 ws-opts")
        check(p3["tls"] == null, "vmess：没 tls 就不开")
    }

    private fun testTrojan() {
        val p = NodeUriParser.parse(
            "trojan://password123@203.0.113.12:443?sni=example.com&alpn=h2%2Chttp%2F1.1#测试Trojan"
        )
        check(p["type"] == "trojan", "trojan：协议")
        check(p["password"] == "password123", "trojan：密码")
        check(p["sni"] == "example.com", "trojan：sni")
        @Suppress("UNCHECKED_CAST")
        val alpn = p["alpn"] as List<*>
        check(alpn.size == 2 && alpn[0] == "h2", "trojan：alpn 拆成列表")
        val w = NodeUriParser.parse(
            "trojan://password123@203.0.113.12:443?type=ws&path=%2Ftrojan&host=example.com#TrojanWS"
        )
        check(w["network"] == "ws", "trojan：ws 传输")
    }

    private fun testSs() {
        // 第 1 种：ss://base64(方式:密码)@host:port
        val p1 = NodeUriParser.parse(
            "ss://" + b64("aes-256-gcm:password123") + "@203.0.113.13:8388#测试SS"
        )
        check(p1["type"] == "ss", "ss：协议")
        check(p1["cipher"] == "aes-256-gcm", "ss：加密方式")
        check(p1["password"] == "password123", "ss：密码")
        check(p1["server"] == "203.0.113.13", "ss：服务器")
        check(p1["port"] == 8388, "ss：端口")
        // 第 2 种：ss://base64(方式:密码@host:port)
        val p2 = NodeUriParser.parse(
            "ss://" + b64("aes-256-gcm:password123@203.0.113.13:8388") + "#测试SS2"
        )
        check(p2["cipher"] == "aes-256-gcm", "ss：第 2 种写法认加密方式")
        check(p2["server"] == "203.0.113.13", "ss：第 2 种写法认服务器")
        // 第 3 种：明文 ss://方式:密码@host:port
        val p3 = NodeUriParser.parse(
            "ss://aes-256-gcm:password123@203.0.113.13:8388#测试SS3"
        )
        check(p3["cipher"] == "aes-256-gcm", "ss：明文写法认加密方式")
        // 插件参数
        val p4 = NodeUriParser.parse(
            "ss://" + b64("aes-256-gcm:password123") +
                "@203.0.113.13:8388?plugin=obfs-local%3Bobfs%3Dhttp%3Bobfs-host%3Dexample.com#测试SS插件"
        )
        check(p4["plugin"] == "obfs-local", "ss：插件名")
        @Suppress("UNCHECKED_CAST")
        val opts = p4["plugin-opts"] as Map<String, Any?>
        check(opts["obfs"] == "http", "ss：插件参数 obfs")
        check(opts["obfs-host"] == "example.com", "ss：插件参数 obfs-host")
        // 密码里带冒号：只按第一个冒号切
        val p5 = NodeUriParser.parse(
            "ss://" + b64("aes-256-gcm:pass:word:123") + "@203.0.113.13:8388#测试SS冒号"
        )
        check(p5["password"] == "pass:word:123", "ss：密码里的冒号不切断")
    }

    private fun testHy2() {
        val p = NodeUriParser.parse(
            "hy2://password123@203.0.113.14:443?sni=example.com#测试Hy2"
        )
        check(p["type"] == "hysteria2", "hy2：协议进 hysteria2")
        check(p["password"] == "password123", "hy2：密码")
        check(p["sni"] == "example.com", "hy2：sni")
        val p2 = NodeUriParser.parse(
            "hysteria2://password123@203.0.113.14:443?sni=example.com#测试Hy2全名"
        )
        check(p2["type"] == "hysteria2", "hy2：hysteria2 全名也认")
        check(p2["name"] == "测试Hy2全名", "hy2：名字")
    }

    private fun testTuic() {
        val uuid = "11111111-2222-3333-4444-555555555555"
        val p = NodeUriParser.parse(
            "tuic://$uuid:password123@203.0.113.15:443?sni=example.com#测试TUIC"
        )
        check(p["type"] == "tuic", "tuic：协议")
        check(p["uuid"] == uuid, "tuic：uuid")
        check(p["password"] == "password123", "tuic：密码")
        check(p["sni"] == "example.com", "tuic：sni")
    }

    private fun testAnyTls() {
        val p = NodeUriParser.parse(
            "anytls://password123@203.0.113.16:443?sni=example.com#测试AnyTLS"
        )
        check(p["type"] == "anytls", "anytls：协议")
        check(p["password"] == "password123", "anytls：密码")
        check(p["sni"] == "example.com", "anytls：sni")
    }

    private fun testSocksHttp() {
        val s = NodeUriParser.parse("socks5://user:pass@203.0.113.17:1080#测试SOCKS5")
        check(s["type"] == "socks5", "socks5：协议")
        check(s["username"] == "user", "socks5：用户名")
        check(s["password"] == "pass", "socks5：密码")
        val s2 = NodeUriParser.parse("socks5://203.0.113.17:1080#无账号SOCKS5")
        check(s2["username"] == null, "socks5：没账号密码也行")
        val h = NodeUriParser.parse("http://user:pass@203.0.113.18:8080#测试HTTP")
        check(h["type"] == "http", "http：带账号密码是代理节点")
        check(h["username"] == "user", "http：用户名")
    }

    private fun testReject() {
        // ssr：核心不支持，明确报错
        try {
            NodeUriParser.parse("ssr://203.0.113.19:8388:origin:aes-256-cfb:plain:xxx/?obfsparam=xxx")
            check(false, "拒绝：ssr 应该抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("SSR") == true, "拒绝：ssr 报错里写清 SSR 不支持")
        }
        // vless 缺 uuid
        try {
            NodeUriParser.parse("vless://@203.0.113.10:443#缺uuid")
            check(false, "拒绝：vless 缺 uuid 应该抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("uuid") == true, "拒绝：vless 缺 uuid 报原因")
        }
        // 端口不是数字
        try {
            NodeUriParser.parse("vless://11111111-2222-3333-4444-555555555555@203.0.113.10:abc#坏端口")
            check(false, "拒绝：坏端口应该抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("端口") == true, "拒绝：坏端口报原因")
        }
        // 没 scheme
        try {
            NodeUriParser.parse("hello world")
            check(false, "拒绝：没 scheme 应该抛异常")
        } catch (e: Exception) {
            check(true, "拒绝：没 scheme 抛异常")
        }
        // https 不是节点码
        try {
            NodeUriParser.parse("https://example.com/sub.yaml")
            check(false, "拒绝：https 应该抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("订阅") == true, "拒绝：https 提示这是订阅")
        }
        // 不认识的协议
        try {
            NodeUriParser.parse("wireguard://abc@203.0.113.20:51820#WG")
            check(false, "拒绝：不认识的协议应该抛异常")
        } catch (e: Exception) {
            check(e.message?.contains("不支持的协议") == true, "拒绝：不认识的协议报原因")
        }
        // vmess 的 base64 解不开
        try {
            NodeUriParser.parse("vmess://!!!not-base64!!!")
            check(false, "拒绝：vmess 坏 base64 应该抛异常")
        } catch (e: Exception) {
            check(true, "拒绝：vmess 坏 base64 抛异常")
        }
    }
}
