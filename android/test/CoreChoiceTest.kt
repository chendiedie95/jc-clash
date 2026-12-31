package com.jcclash

/**
 * 核心选择判定单测（2b 步骤③ + G-9 同名节点）。
 * 纯 JVM，不依赖 Android API；节点地址/密钥一律用占位值。
 */
object CoreChoiceTest {

    private var checks = 0

    private fun check(cond: Boolean, label: String) {
        checks++
        if (!cond) throw AssertionError("CoreChoiceTest 失败：" + label)
    }

    private fun realityNode(
        type: String = "vless",
        tls: Boolean = true,
        publicKey: String = "PLACEHOLDER_KEY",
        shortId: String = "PLACEHOLDER_ID",
        flow: String = "xtls-r-vision",
        network: String = "tcp",
        name: String = "测试节点-A",
        uuid: String = "PLACEHOLDER_UUID",
        alterId: Int = 0
    ): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["name"] = name
        m["type"] = type
        m["server"] = "10.0.0.1"
        m["port"] = 443
        m["uuid"] = uuid
        m["alterId"] = alterId
        m["tls"] = tls
        m["flow"] = flow
        m["network"] = network
        m["reality-opts"] = mapOf(
            "public-key" to publicKey,
            "short-id" to shortId
        )
        return m
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // ---- 判定：通过的组合 ----
        check(CoreChoice.isEligible(realityNode()), "vless+tls+reality+vision+tcp 应适用")
        check(
            CoreChoice.isEligible(realityNode(flow = "", network = "")),
            "flow/network 为空应适用（空算默认）"
        )
        check(
            CoreChoice.isEligible(realityNode(flow = "xtls-rprx-vision")),
            "xtls-rprx-vision 应适用"
        )
        // 2.5d 起自研核已会 VMess（uuid + alterId 0 + tcp 才适用）
        check(CoreChoice.isEligible(realityNode(type = "vmess")), "vmess（uuid + alterId 0 + tcp）应适用")
        // ---- 判定：不通过的组合 ----
        check(!CoreChoice.isEligible(realityNode(publicKey = "")), "缺 Reality 公钥不应适用")
        check(!CoreChoice.isEligible(realityNode(shortId = "")), "缺 Reality short-id 不应适用")
        check(!CoreChoice.isEligible(realityNode(tls = false)), "没开 TLS 不应适用")
        check(!CoreChoice.isEligible(realityNode(type = "vmess", uuid = "")), "vmess 没 uuid 不应适用")
        check(!CoreChoice.isEligible(realityNode(type = "vmess", alterId = 1)), "vmess alterId 非 0 不应适用")
        check(!CoreChoice.isEligible(realityNode(type = "vmess", network = "ws")), "vmess 走 ws 不应适用")
        check(!CoreChoice.isEligible(realityNode(type = "tailscale")), "tailscale 走 mihomo，不进自研核")
        check(!CoreChoice.isEligible(realityNode(type = "trojan")), "trojan 不应适用")
        check(!CoreChoice.isEligible(realityNode(type = "ss")), "ss 不应适用")
        check(!CoreChoice.isEligible(realityNode(type = "hysteria2")), "hysteria2 不应适用")
        check(!CoreChoice.isEligible(realityNode(type = "tuic")), "tuic 不应适用")
        check(!CoreChoice.isEligible(realityNode(flow = "xtls-r-vision-udp")), "坏 flow 不应适用")
        check(!CoreChoice.isEligible(realityNode(network = "ws")), "ws 传输不应适用")
        check(!CoreChoice.isEligible(realityNode(network = "grpc")), "grpc 传输不应适用")
        check(!CoreChoice.isEligible(emptyMap()), "空 map 不应适用")
        check(!CoreChoice.isEligible(mapOf("name" to "")), "空名不应适用")

        // ---- 原因文案：非空且含关键词 ----
        check(
            CoreChoice.explainIneligible(realityNode(type = "vmess", uuid = "")).contains("UUID"),
            "没 uuid 的 vmess 原因应提到 UUID"
        )
        check(
            CoreChoice.explainIneligible(realityNode(tls = false)).contains("TLS"),
            "没开 TLS 的原因应提到 TLS"
        )
        check(
            CoreChoice.explainIneligible(realityNode(publicKey = "")).contains("公钥"),
            "缺公钥的原因应提到公钥"
        )
        check(
            CoreChoice.explainIneligible(realityNode(shortId = "")).contains("short-id"),
            "缺 short-id 的原因应提到 short-id"
        )
        check(
            CoreChoice.explainIneligible(realityNode(flow = "bad")).contains("flow"),
            "坏 flow 的原因应提到 flow"
        )
        check(
            CoreChoice.explainIneligible(realityNode(network = "ws")).contains("传输层"),
            "ws 的原因应提到传输层"
        )
        check(CoreChoice.explainIneligible(realityNode()).isEmpty(), "适用节点的原因应为空")

        // ---- 选择解析：默认是 mihomo（2027-01-01 改回：默认 mihomo，
        // 只有明确选 "jc-core" 才走自研核，不稳时自动回落 mihomo） ----
        check(CoreChoice.parseChoice(null) == CoreChoice.CHOICE_MIHOMO, "null 应解析为默认核心 mihomo")
        check(CoreChoice.parseChoice("") == CoreChoice.CHOICE_MIHOMO, "空应解析为默认核心 mihomo")
        check(
            CoreChoice.parseChoice("something-else") == CoreChoice.CHOICE_MIHOMO,
            "未知值应解析为默认核心 mihomo"
        )
        check(
            CoreChoice.parseChoice(CoreChoice.CHOICE_MIHOMO) == CoreChoice.CHOICE_MIHOMO,
            "mihomo 应解析为默认核心"
        )
        check(
            CoreChoice.parseChoice(CoreChoice.CHOICE_JC_CORE) == CoreChoice.CHOICE_JC_CORE,
            "jc-core 应解析为自研核"
        )
        check(!CoreChoice.isJcCoreChoice(null), "null 不是自研核（默认 mihomo）")
        check(CoreChoice.isJcCoreChoice(CoreChoice.CHOICE_JC_CORE), "jc-core 是自研核")
        check(!CoreChoice.isJcCoreChoice(CoreChoice.CHOICE_MIHOMO), "mihomo 不是自研核")

        // ---- 批量统计 ----
        val mixed = listOf(
            realityNode(name = "节点-1"),
            realityNode(type = "vmess", name = "节点-2"),
            realityNode(network = "ws", name = "节点-3")
        )
        check(CoreChoice.countEligible(mixed) == 2, "3 个里只有 2 个适用（vless + vmess，ws 的不适用）")
        check(CoreChoice.eligibleNodes(mixed).size == 2, "eligibleNodes 应只留 2 个")

        // ---- G-9：同一订阅里两个同名节点（占位名“测试节点-A”） ----
        val yaml = "proxies:\n" +
            "  - name: 测试节点-A\n" +
            "    type: vless\n" +
            "    server: 10.0.0.1\n" +
            "    port: 443\n" +
            "    uuid: PLACEHOLDER_UUID\n" +
            "    tls: true\n" +
            "    reality-opts:\n" +
            "      public-key: PLACEHOLDER_KEY\n" +
            "      short-id: PLACEHOLDER_ID\n" +
            "  - name: 测试节点-A\n" +
            "    type: socks5\n" +
            "    server: 10.0.0.2\n" +
            "    port: 1080\n"
        val parsed = SubParser.parse(yaml)
        check(parsed.proxies.size == 2, "SubParser 应保留 2 个同名节点，实际 " + parsed.proxies.size)
        val cfg = ConfigGen.buildConfig(parsed.proxies)
        // 注意：名字还会在 PROXY / GLOBAL / 自动选择三个策略组的成员列表
        // 里各出现 2 次（"- 测试节点-A"），所以只数 proxies 段的条目
        //（"- name: 测试节点-A"）——应为 2 条。
        val occurrences = cfg.split("- name: 测试节点-A").size - 1
        check(occurrences == 2, "生成的 config 的 proxies 段里同名应出现 2 次，实际 " + occurrences)
        // 聚合去重是另一层（SubMerge）：先到者胜，dupCount=1
        val merged = SubMerge.merge(listOf(listOf(parsed.proxies[0]), listOf(parsed.proxies[1])))
        check(merged.proxies.size == 1, "SubMerge 合并后应只留 1 个")
        check(merged.dupCount == 1, "SubMerge dupCount 应为 1")
        check(
            merged.proxies[0]["server"] == "10.0.0.1",
            "SubMerge 应留先到者（10.0.0.1）"
        )

        println("CoreChoiceTest OK（$checks 项）")
    }
}
