package com.jcclash

import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * 生成 e2e 测试用的 config.yaml：一个指向本地 xray VLESS 服务器的节点。
 * 用法：GenTestConfig <uuid> <输出文件> [rule|global|direct] [geo|nogeo] [noads]
 * 第 4 个参数 geo 表示 Geo 数据库就绪（生成完整分流规则），默认 nogeo
 * （保底规则，保证没有数据库时核心也能起来）。
 * 第 5 个参数 noads 表示广告拦截关掉（生成无拦截规则）；默认广告开。
 * UUID 由调用方随机生成，与用户的任何真实订阅无关。
 * 由 GenTestConfig.java 迁移而来：主类名、用法不变。
 */
object GenTestConfig {
    @JvmStatic
    fun main(args: Array<String>) {
        val uuid = args[0]
        val out = args[1]
        val mode = if (args.size > 2) args[2] else ConfigGen.MODE_RULE
        val geoReady = args.size > 3 && "geo" == args[3]
        val adBlock = !(args.size > 4 && "noads" == args[4])
        val proxy = LinkedHashMap<String, Any?>()
        proxy["name"] = "本地测试-VLESS"
        proxy["type"] = "vless"
        proxy["server"] = "127.0.0.1"
        proxy["port"] = 10086
        proxy["uuid"] = uuid
        proxy["udp"] = true
        val proxies = ArrayList<Map<String, Any?>>()
        proxies.add(proxy)
        // VMess 节点：本地 xray 的 VMess 入站（10087），e2e 测连通性用
        val vmess = LinkedHashMap<String, Any?>()
        vmess["name"] = "本地测试-VMess"
        vmess["type"] = "vmess"
        vmess["server"] = "127.0.0.1"
        vmess["port"] = 10087
        vmess["uuid"] = uuid
        vmess["alterId"] = 0
        vmess["cipher"] = "auto"
        proxies.add(vmess)
        // AnyTLS 节点：这次只有 App 端解析 + 配置（没有真实服务器），
        // e2e 只验证核心能带着它启动、/proxies 里能看到它，不测连通
        val anytls = LinkedHashMap<String, Any?>()
        anytls["name"] = "本地测试-AnyTLS"
        anytls["type"] = "anytls"
        anytls["server"] = "127.0.0.1"
        anytls["port"] = 10443
        anytls["password"] = "test-anytls-pass"
        anytls["sni"] = "example.com"
        proxies.add(anytls)
        val cfg = if (args.size > 5 && "groups" == args[5]) {
            // v2.3.4：自建策略组（fallback 备用组）+ 自定义 DoH DNS
            ConfigGen.buildConfigWithGroups(
                proxies, mode, geoReady, adBlock, emptyList(),
                listOf(
                    ProxyGroups.GroupDef(
                        "备用组", ProxyGroups.Type.FALLBACK,
                        listOf("本地测试-VLESS", "本地测试-VMess")
                    )
                ),
                CustomDns.DnsSetting(
                    CustomDns.Kind.DOH,
                    listOf("https://dns.example.com/dns-query")
                )
            )
        } else if (args.size > 5 && "smart" == args[5]) {
            // v2.3.4 追加：智能配置——网站规则（example.com 走 VLESS）+
            // 链式代理（VLESS 经 VMess 出站，dialer-proxy）+
            // 当前节点专属 DoH（Cloudflare）
            ConfigGen.buildConfigFull(
                proxies, mode, geoReady, adBlock, emptyList(), emptyList(), null,
                listOf(SmartGroups.SiteRule("example.com", "本地测试-VLESS")),
                emptyList(),
                ProxyChain.overrides(listOf("本地测试-VLESS", "本地测试-VMess")),
                CustomDns.DnsSetting(
                    CustomDns.Kind.DOH,
                    listOf("https://dns.cloudflare.com/dns-query")
                )
            )
        } else {
            ConfigGen.buildConfig(proxies, mode, geoReady, adBlock)
        }
        FileOutputStream(out).use { fos ->
            fos.write(cfg.toByteArray(StandardCharsets.UTF_8))
        }
        println(cfg)
        println("selected-map=" + ConfigGen.selectedMapJson("本地测试-VLESS"))
    }
}
