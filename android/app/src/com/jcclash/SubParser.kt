package com.jcclash

import org.yaml.snakeyaml.Yaml
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * 解析 Clash 订阅 YAML，取出 proxies 列表。
 * 纯 Kotlin（不依赖 Android API），可在 JVM 上单测。
 *
 * 有些订阅返回的是 base64 编码的 YAML：先按明文解析，拿不到 proxies
 * 就尝试 base64 解码后再解析。
 *
 * v2：支持 mihomo 的主流协议（vless / vmess / trojan / ss / hysteria2 /
 * tuic / socks5 / http），按协议校验必填字段；解析不到的节点跳过并
 * 记录原因（不让一个坏节点拖垮整个导入）。
 *
 * v2.3.1：加 trusttunnel（TT 协议；mihomo 从 v1.19.20 起支持，核心
 * v1.19.35 本来就带，之前是解析器不认识才把 TT 节点跳过）。TT 节点
 * 的 YAML 格式按咱们服务器上的实际订阅来：server / port /
 * username / password / sni / udp，缺用户名或密码就跳过。
 * 同版加 anytls（AnyTLS 协议；只做 App 端解析与配置，服务器上装
 * 不装另定）：server / port / password，缺密码就跳过。
 * vmess 早就在支持列表里（uuid 必填）；这版再认 `id` 写 uuid 的
 * 写法（有些订阅把 uuid 写成 id），以及 ws / grpc 等传输层字段
 * 原样透传进配置（alterId、cipher、network、ws-opts、grpc-opts、
 * tls、servername 这些不校验、直接进配置，核心自己认）。
 *
 * v2.4.2：加 tailscale（mihomo 自带的 Tailscale 出站；核心
 * v1.19.36 本来就有，但官方发布的 libmihomo-android AAR 编译时
 * 带了 no_tailscale，要用就得用咱们自己重编的 AAR）。
 * Tailscale 节点没有 server / port：它是个组网客户端，靠 auth-key
 * 向控制面（Tailscale 官方或自建 Headscale）注册；auth-key
 * 在 mihomo 文档里是可选（不填时核心在日志里打印交互登录链接），
 * 但手机上没法点那个链接，所以这里要求必须填。control-url /
 * hostname / ephemeral / exit-node / udp 等字段不校验、直接进配置。
 *
 * 由 SubParser.java 迁移而来：类名、包名、公开接口不变。
 */
class SubParser private constructor() {

    /** 解析结果：可用节点 + 被跳过的节点（名字 + 原因）。 */
    class ParseResult {
        @JvmField
        val proxies: MutableList<Map<String, Any?>> = ArrayList()

        /** 每条形如 "节点名：原因"。 */
        @JvmField
        val skipped: MutableList<String> = ArrayList()

        /**
         * v2.3.7：订阅顶层被忽略的键（ConfigCompat 的说明，诊断里显示；
         * 核心不认识的键显式忽略并留一句话，不静默丢掉、不报错）。
         */
        @JvmField
        val ignoredKeys: MutableList<ConfigCompat.IgnoredKey> = ArrayList()
    }

    companion object {
        /** mihomo 支持的主流协议。订阅里写 shadowsocks 的按 ss 处理。 */
        @JvmField
        val SUPPORTED_TYPES: Set<String> = setOf(
            "vless", "vmess", "trojan", "ss", "hysteria2", "tuic", "socks5", "http",
            "trusttunnel", "anytls", "tailscale"
        )

        /** 解析订阅文本，返回可用节点与跳过记录。 */
        @JvmStatic
        @Throws(Exception::class)
        @Suppress("UNCHECKED_CAST")
        fun parse(text: String?): ParseResult {
            if (text == null) throw Exception("订阅内容为空")
            var root = tryParseYaml(text)
            if (root == null || !root.containsKey("proxies")) {
                val decoded = tryBase64Decode(text)
                if (decoded != null) root = tryParseYaml(decoded)
            }
            if (root == null) throw Exception("订阅不是有效的 YAML")
            val proxiesObj = root["proxies"]
            if (proxiesObj !is List<*>) throw Exception("订阅里没有 proxies 列表")
            val result = ParseResult()
            // v2.3.7：顶层未知键记下来（ConfigCompat），诊断里能看到。
            result.ignoredKeys.addAll(ConfigCompat.check(text).ignored)
            for (item in proxiesObj) {
                if (item !is Map<*, *>) {
                    result.skipped.add("未知节点：不是一个节点对象")
                    continue
                }
                val proxy = LinkedHashMap<String, Any?>(item as Map<String, Any?>)
                val problem = validate(proxy)
                if (problem != null) {
                    val name = proxy["name"]
                    result.skipped.add(
                        (if (name == null) "未命名节点" else name.toString()) + "：" + problem
                    )
                    continue
                }
                result.proxies.add(proxy)
            }
            return result
        }

        /** 兼容 v1 的入口：只返回可用节点；一个可用节点都没有就抛异常。 */
        @JvmStatic
        @Throws(Exception::class)
        fun parseProxies(text: String?): List<Map<String, Any?>> {
            val result = parse(text)
            if (result.proxies.isEmpty()) throw Exception("订阅里没有可用节点")
            return result.proxies
        }

        /**
         * 按协议校验一个节点。返回 null 表示可用，否则返回跳过原因。
         * 校验失败的字段会顺手补正：type 写 shadowsocks 的改成 ss。
         */
        @JvmStatic
        fun validate(proxy: MutableMap<String, Any?>): String? {
            val name = proxy["name"]
            if (name == null || name.toString().isEmpty()) return "缺少名字"
            val typeObj = proxy["type"]
            if (typeObj == null) return "缺少协议类型"
            var type = typeObj.toString().lowercase()
            if (type == "shadowsocks") {
                type = "ss"
                proxy["type"] = "ss"
            }
            if (type == "vmess" && isEmpty(proxy["uuid"]) && !isEmpty(proxy["id"])) {
                // 有些订阅把 vmess 的 uuid 写成 id，认过来（核心只认 uuid）
                proxy["uuid"] = proxy["id"].toString()
            }
            if (!SUPPORTED_TYPES.contains(type)) return "不支持的协议类型：$type"
            if (type == "tailscale") {
                // Tailscale 出站没有 server / port：它是个组网客户端，
                // 靠 auth-key 向控制面注册；hostname / control-url /
                // ephemeral / exit-node / udp 等字段不校验、直接进配置。
                if (isEmpty(proxy["auth-key"])) return "缺少 auth-key（Tailscale 登录密钥，在 Tailscale 后台生成）"
                val controlUrl = proxy["control-url"]?.toString()?.trim()
                if (!controlUrl.isNullOrEmpty() &&
                    !controlUrl.startsWith("http://") && !controlUrl.startsWith("https://")
                ) return "control-url 须以 http:// 或 https:// 开头"
                return null
            }
            if (proxy["server"] == null || proxy["server"].toString().isEmpty()) return "缺少服务器地址"
            val port = proxy["port"]
            if (port == null) return "缺少端口"
            try {
                val p = port.toString().toInt()
                if (p < 1 || p > 65535) return "端口超出范围：$port"
            } catch (e: NumberFormatException) {
                return "端口不是数字：$port"
            }
            when (type) {
                "vless", "vmess" -> {
                    if (isEmpty(proxy["uuid"])) return "缺少 uuid"
                }
                "trojan" -> {
                    if (isEmpty(proxy["password"])) return "缺少密码"
                }
                "ss" -> {
                    if (isEmpty(proxy["cipher"])) return "缺少加密方式"
                    if (isEmpty(proxy["password"])) return "缺少密码"
                }
                "hysteria2" -> {
                    if (isEmpty(proxy["password"])) return "缺少密码"
                }
                "trusttunnel" -> {
                    // TT 节点：用户名 + 密码都是服务端的登录凭证，缺一不可；
                    // sni / udp 有没有都行（没有就走核心默认）。
                    if (isEmpty(proxy["username"])) return "缺少用户名"
                    if (isEmpty(proxy["password"])) return "缺少密码"
                }
                "anytls" -> {
                    // AnyTLS 节点：密码是服务端的登录凭证；sni / udp /
                    // skip-cert-verify 有没有都行（没有就走核心默认）。
                    if (isEmpty(proxy["password"])) return "缺少密码"
                }
                "tuic" -> {
                    if (isEmpty(proxy["uuid"])) return "缺少 uuid"
                    if (isEmpty(proxy["password"])) return "缺少密码"
                }
                "socks5", "http" -> {
                    // 用户名密码可选，不校验
                }
            }
            return null
        }

        private fun isEmpty(v: Any?): Boolean {
            return v == null || v.toString().isEmpty()
        }

        /** 取出节点名列表（保持订阅顺序）。 */
        @JvmStatic
        fun names(proxies: List<Map<String, Any?>>): List<String> {
            val names = ArrayList<String>()
            for (p in proxies) {
                names.add(p["name"].toString())
            }
            return names
        }

        @Suppress("UNCHECKED_CAST")
        private fun tryParseYaml(text: String): Map<String, Any?>? {
            try {
                val loaded = Yaml().load<Any>(text)
                if (loaded is Map<*, *>) return loaded as Map<String, Any?>
            } catch (ignored: Exception) {
                // 不是有效 YAML，交给上层处理
            }
            return null
        }

        private fun tryBase64Decode(text: String): String? {
            try {
                val t = text.trim().replace("\\s+".toRegex(), "")
                val bytes = Base64.getDecoder().decode(t)
                val decoded = String(bytes, StandardCharsets.UTF_8)
                if (decoded.contains("proxies:")) return decoded
            } catch (ignored: Throwable) {
                // 不是 base64（低版本 Android 上 Base64 类本身也可能不存在），忽略
            }
            return null
        }
    }
}
