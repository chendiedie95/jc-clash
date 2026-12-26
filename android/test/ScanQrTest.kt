package com.jcclash

import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * JVM 单测：扫码导入（小火箭分享码）。
 * 覆盖：用 QrScan.roundTrip 生成测试二维码再解回来（vless / vmess /
 * trojan / ss / hy2 / 订阅链接）；ScanImport.classify 分类（订阅、
 * 单节点、base64 包裹、多行、非法内容）；节点 YAML 拼出来再经
 * SubParser.parse 读回（本地“扫码节点”订阅的文件格式）。
 */
object ScanQrTest {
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

    private val UUID = "11111111-2222-3333-4444-555555555555"

    private val VLESS = "vless://$UUID@203.0.113.10:443?encryption=none&security=tls" +
        "&sni=example.com&type=ws&path=%2Fvless#测试VLESS"
    private val VMESS_JSON = "{" +
        "\"v\":\"2\",\"ps\":\"测试VMess\",\"add\":\"203.0.113.11\",\"port\":\"443\"," +
        "\"id\":\"$UUID\",\"aid\":\"0\",\"net\":\"ws\",\"type\":\"none\"," +
        "\"host\":\"example.com\",\"path\":\"/vmess\",\"tls\":\"tls\",\"sni\":\"example.com\"}"
    private val VMESS = "vmess://" + b64(VMESS_JSON)
    private val TROJAN = "trojan://password123@203.0.113.12:443?sni=example.com#测试Trojan"
    private val SS = "ss://" + b64("aes-256-gcm:password123") + "@203.0.113.13:8388#测试SS"
    private val HY2 = "hy2://password123@203.0.113.14:443?sni=example.com#测试Hy2"
    private val SUB_URL = "https://example.com/sub.yaml"

    @JvmStatic
    fun main(args: Array<String>) {
        testQrRoundTrip()
        testClassifyNodes()
        testClassifySubscription()
        testClassifyBase64Wrapped()
        testClassifyMultiLine()
        testClassifySubScheme()
        testClassifyInvalid()
        testProxiesYamlRoundTrip()
        println("TOTAL PASSED: $passed")
    }

    /** 生成测试二维码再解回来：六种内容都要原样回来。 */
    private fun testQrRoundTrip() {
        for ((label, text) in listOf(
            "vless" to VLESS,
            "trojan" to TROJAN,
            "ss" to SS,
            "hy2" to HY2,
            "订阅链接" to SUB_URL
        )) {
            val back = QrScan.roundTrip(text)
            check(back == text, "二维码：$label 编了再解回来一字不差")
        }
        // vmess 的码最密（JSON base64 约 300 字符），单独验
        val back = QrScan.roundTrip(VMESS)
        check(back == VMESS, "二维码：vmess 长码编了再解回来一字不差")
    }

    /** 单节点码分类：六种协议都进 NODES，字段对得上。 */
    private fun testClassifyNodes() {
        val vless = ScanImport.classify(VLESS)
        check(vless.kind == ScanImport.Kind.NODES, "分类：vless 是节点")
        check(vless.proxies?.size == 1, "分类：vless 一个节点")
        check(vless.proxies!![0]["type"] == "vless", "分类：vless 类型对")
        check(vless.proxies[0]["name"] == "测试VLESS", "分类：vless 名字对")

        val vmess = ScanImport.classify(VMESS)
        check(vmess.kind == ScanImport.Kind.NODES, "分类：vmess 是节点")
        check(vmess.proxies!![0]["uuid"] == UUID, "分类：vmess uuid 对")

        val trojan = ScanImport.classify(TROJAN)
        check(trojan.kind == ScanImport.Kind.NODES, "分类：trojan 是节点")
        check(trojan.proxies!![0]["password"] == "password123", "分类：trojan 密码对")

        val ss = ScanImport.classify(SS)
        check(ss.kind == ScanImport.Kind.NODES, "分类：ss 是节点")
        check(ss.proxies!![0]["cipher"] == "aes-256-gcm", "分类：ss 加密方式对")

        val hy2 = ScanImport.classify(HY2)
        check(hy2.kind == ScanImport.Kind.NODES, "分类：hy2 是节点")
        check(hy2.proxies!![0]["type"] == "hysteria2", "分类：hy2 类型对")

        val http = ScanImport.classify("http://user:pass@203.0.113.18:8080#测试HTTP")
        check(http.kind == ScanImport.Kind.NODES, "分类：带账号密码的 http 是节点")

        // 前后空白/换行不影响
        val padded = ScanImport.classify("\n  $VLESS\n")
        check(padded.kind == ScanImport.Kind.NODES, "分类：前后空白照样认")
    }

    /** 订阅链接分类：https 进 SUBSCRIPTION。 */
    private fun testClassifySubscription() {
        val o = ScanImport.classify(SUB_URL)
        check(o.kind == ScanImport.Kind.SUBSCRIPTION, "分类：https 是订阅")
        check(o.url == SUB_URL, "分类：订阅链接原样保留")
        // http 不带账号密码：不是节点，也不是合法订阅
        val http = ScanImport.classify("http://example.com/sub.yaml")
        check(http.kind == ScanImport.Kind.INVALID, "分类：http 订阅链接不合法")
        check(http.reason?.contains("https") == true, "分类：http 链接提示要用 https")
    }

    /** 整条 URI 再包一层 base64：URL-safe、缺 padding 也认。 */
    private fun testClassifyBase64Wrapped() {
        val wrapped = b64UrlNoPad(VLESS)
        val o = ScanImport.classify(wrapped)
        check(o.kind == ScanImport.Kind.NODES, "分类：base64 包裹的 vless 认出来")
        check(o.proxies!![0]["type"] == "vless", "分类：base64 包裹的 vless 类型对")
        val wrappedStd = b64(TROJAN)
        val o2 = ScanImport.classify(wrappedStd)
        check(o2.kind == ScanImport.Kind.NODES, "分类：标准 base64 包裹也认")
    }

    /** 多行节点码：一次全导；混进一行坏的也只跳过那行。 */
    private fun testClassifyMultiLine() {
        val blob = b64(VLESS + "\n" + TROJAN)
        val o = ScanImport.classify(blob)
        check(o.kind == ScanImport.Kind.NODES, "分类：base64 多行节点码认出来")
        check(o.proxies?.size == 2, "分类：多行一次导两个")
        val plain = ScanImport.classify(VLESS + "\n" + TROJAN)
        check(plain.kind == ScanImport.Kind.NODES, "分类：明文多行也认")
        check(plain.proxies?.size == 2, "分类：明文多行一次导两个")
        val mixed = ScanImport.classify(VLESS + "\n" + "这不是节点")
        check(mixed.kind == ScanImport.Kind.NODES, "分类：多行里混一行坏的照样导好的")
        check(mixed.proxies?.size == 1, "分类：混行只导一个好的")
        check(mixed.skipped.isNotEmpty(), "分类：混行把坏的那行记下来")
        val allBad = ScanImport.classify("不是节点\n也不是节点")
        check(allBad.kind == ScanImport.Kind.INVALID, "分类：多行全坏算不合法")
    }

    /** sub://（小火箭分享订阅）：解开是订阅链接 / 单节点 / 多行节点。 */
    private fun testClassifySubScheme() {
        // 解出 https 订阅（URL-safe、无 padding 的写法）
        val sub = ScanImport.classify("sub://" + b64UrlNoPad(SUB_URL))
        check(sub.kind == ScanImport.Kind.SUBSCRIPTION, "分类：sub:// 解出 https 订阅")
        check(sub.url == SUB_URL, "分类：sub:// 订阅链接原样保留")
        // scheme 大小写不敏感
        val subUpper = ScanImport.classify("SUB://" + b64UrlNoPad(SUB_URL))
        check(subUpper.kind == ScanImport.Kind.SUBSCRIPTION, "分类：SUB:// 大写也认")
        check(subUpper.url == SUB_URL, "分类：SUB:// 订阅链接原样保留")
        // 解出单节点（标准 base64、带 padding）
        val node = ScanImport.classify("sub://" + b64(VLESS))
        check(node.kind == ScanImport.Kind.NODES, "分类：sub:// 解出单节点")
        check(node.proxies?.size == 1, "分类：sub:// 单节点一个")
        check(node.proxies!![0]["type"] == "vless", "分类：sub:// 单节点类型对")
        // 解出多行节点
        val multi = ScanImport.classify("sub://" + b64(VLESS + "\n" + TROJAN))
        check(multi.kind == ScanImport.Kind.NODES, "分类：sub:// 解出多行节点")
        check(multi.proxies?.size == 2, "分类：sub:// 多行一次导两个")
        // 坏 base64：明确报错
        val bad = ScanImport.classify("sub://!!!not-base64!!!")
        check(bad.kind == ScanImport.Kind.INVALID, "分类：sub:// 坏 base64 不合法")
        check(bad.reason?.contains("sub://") == true, "分类：sub:// 坏 base64 提示解不开")
        // 解出 http 订阅：明确拒绝（订阅只认 https）
        val http = ScanImport.classify("sub://" + b64("http://example.com/sub.yaml"))
        check(http.kind == ScanImport.Kind.INVALID, "分类：sub:// 解出 http 订阅被拒")
        check(http.reason?.contains("https") == true, "分类：sub:// 解出 http 提示要用 https")
        // 套娃两层：sub:// 包一层 base64，里面还是 base64 包裹的节点码
        val nested = ScanImport.classify("sub://" + b64(b64UrlNoPad(VLESS)))
        check(nested.kind == ScanImport.Kind.NODES, "分类：sub:// 套娃两层认出来")
        check(nested.proxies!![0]["type"] == "vless", "分类：sub:// 套娃两层类型对")
    }

    /** 非法内容：给明确提示，不静默失败。 */
    private fun testClassifyInvalid() {
        val empty = ScanImport.classify(null)
        check(empty.kind == ScanImport.Kind.INVALID, "非法：空内容不合法")
        check(empty.reason == "没扫到内容", "非法：空内容提示没扫到内容")
        val blank = ScanImport.classify("   ")
        check(blank.kind == ScanImport.Kind.INVALID, "非法：空白不合法")
        val garbage = ScanImport.classify("hello world")
        check(garbage.kind == ScanImport.Kind.INVALID, "非法：普通文字不合法")
        check(garbage.reason == "这不是节点码/订阅链接", "非法：普通文字提示这不是节点码/订阅链接")
        val ssr = ScanImport.classify("ssr://abc123")
        check(ssr.kind == ScanImport.Kind.INVALID, "非法：ssr 不合法")
        check(ssr.reason?.contains("SSR") == true, "非法：ssr 提示核心不支持 SSR")
        val badPort = ScanImport.classify(
            "vless://$UUID@203.0.113.10:99999#坏端口"
        )
        check(badPort.kind == ScanImport.Kind.INVALID, "非法：坏端口不合法")
        check(badPort.reason?.contains("端口") == true, "非法：坏端口提示端口问题")
    }

    /** 本地订阅文件格式：节点拼成 YAML，再经 SubParser 读回。 */
    private fun testProxiesYamlRoundTrip() {
        val p1 = NodeUriParser.parse(VLESS)
        val p2 = NodeUriParser.parse(TROJAN)
        val yaml = ScanImport.proxiesYaml(listOf(p1, p2))
        check(yaml.contains("proxies:"), "YAML：拼出来有 proxies")
        val parsed = SubParser.parse(yaml)
        check(parsed.proxies.size == 2, "YAML：读回两个节点")
        check(parsed.proxies[0]["name"] == "测试VLESS", "YAML：读回名字对")
        check(parsed.proxies[1]["type"] == "trojan", "YAML：读回类型对")
        check(parsed.skipped.isEmpty(), "YAML：读回没有跳过")
    }
}
