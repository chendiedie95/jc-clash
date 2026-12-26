package com.jcclash

/**
 * JVM 单测：节点协议徽章文案（v2.3.1 胶囊撤掉后只剩徽章用）。
 * 覆盖：type → 徽章文案、从代理 map 里取 type。
 * （胶囊筛选的 presentProtocols / matches 单测已随胶囊一起删掉。）
 */
object ProtocolFilterTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testLabelFor()
        println("TOTAL PASSED: $passed")
    }

    private fun testLabelFor() {
        check(ProtocolFilter.labelFor("vless") == "VLESS", "协议徽章：vless → VLESS")
        check(ProtocolFilter.labelFor("hysteria2") == "Hy2", "协议徽章：hysteria2 → Hy2")
        check(ProtocolFilter.labelFor("trusttunnel") == "TT", "协议徽章：trusttunnel → TT")
        check(ProtocolFilter.labelFor("vmess") == "VMess", "协议徽章：vmess → VMess")
        check(ProtocolFilter.labelFor("anytls") == "AnyTLS", "协议徽章：anytls → AnyTLS")
        check(ProtocolFilter.labelFor("wireguard") == "其他", "协议徽章：未知协议归到其他")
        check(ProtocolFilter.labelFor("ss") == "SS", "协议徽章：ss → SS")
        check(ProtocolFilter.labelFor("shadowsocks") == "SS", "协议徽章：shadowsocks 也认 SS")
        check(ProtocolFilter.labelFor("trojan") == "Trojan", "协议徽章：trojan → Trojan")
        check(ProtocolFilter.labelFor("tuic") == "TUIC", "协议徽章：tuic → TUIC")
        check(ProtocolFilter.labelFor("socks5") == "SOCKS5", "协议徽章：socks5 → SOCKS5")
        check(ProtocolFilter.labelFor("socks") == "SOCKS5", "协议徽章：socks 也认 SOCKS5")
        check(ProtocolFilter.labelFor("http") == "HTTP", "协议徽章：http → HTTP")
        check(ProtocolFilter.labelFor("vmess") == "VMess", "协议徽章：vmess → VMess")
        check(ProtocolFilter.labelFor(null) == "其他", "协议徽章：type 为空归到其他")
        check(ProtocolFilter.labelFor("VLESS") == "VLESS", "协议徽章：大写 type 也认")
        check(
            ProtocolFilter.typeOf(mapOf("type" to "hysteria2")) == "hysteria2",
            "协议徽章：从代理 map 里取 type"
        )
        check(
            ProtocolFilter.typeOf(mapOf("name" to "x")) == "",
            "协议徽章：没有 type 返回空"
        )
    }
}
