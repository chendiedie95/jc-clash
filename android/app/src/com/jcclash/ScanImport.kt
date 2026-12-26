package com.jcclash

import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.DumperOptions
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * 扫码导入的内容分类（小火箭 Shadowrocket 分享码）：
 * 订阅链接（https://…）与单节点分享码（vless://、vmess://、
 * trojan://、ss://、hy2://、tuic://、anytls://、socks5://、
 * http:// 带账号密码时）都要能扫；扫出来的内容不对就给明确
 * 提示，不静默失败。
 *
 * 小火箭分享码的常见写法都认：
 * - 明文 URI；整条 URI 再包一层 base64（无 :// 前缀时先解开）
 * - vmess 的 JSON base64（标准 / URL-safe、缺 padding 都认）
 * - ss 的三种写法与 ?plugin= 插件参数
 * - 多行节点码（base64 解开后多行，或直接多行）一次全导
 * - sub://：小火箭分享订阅，base64 解开后是订阅链接或节点码
 * - ssr://：核心不支持，明确报错
 *
 * 单节点导进来后存在本地“扫码节点”订阅（SubStore 里一条 url 为空
 * 的订阅），与正常订阅同一套列表、选择、测速、启动逻辑。
 *
 * 纯 Kotlin（不依赖 Android API），可在 JVM 上单测。
 */
class ScanImport private constructor() {

    enum class Kind { SUBSCRIPTION, NODES, INVALID }

    /** 分类结果：订阅链接 / 节点列表 / 不合法（带原因）。 */
    class Outcome(
        @JvmField val kind: Kind,
        /** 订阅链接（SUBSCRIPTION 时才有）。 */
        @JvmField val url: String?,
        /** 节点列表（NODES 时才有）。 */
        @JvmField val proxies: List<Map<String, Any?>>?,
        /** 不合法的原因（INVALID 时才有），直接给用户看。 */
        @JvmField val reason: String?,
        /** 多行导入时被跳过的行（原因列表），成功时也可能非空。 */
        @JvmField val skipped: List<String>
    )

    companion object {
        /** 扫码节点存的本地订阅名。 */
        const val SCANNED_SUB_NAME = "扫码节点"

        /** 分类一段扫码内容。 */
        @JvmStatic
        fun classify(raw: String?): Outcome {
            return classifyDepth(raw, 0)
        }

        private fun classifyDepth(raw: String?, depth: Int): Outcome {
            if (raw.isNullOrBlank()) return invalid("没扫到内容")
            val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) return invalid("没扫到内容")
            if (lines.size == 1) return classifySingle(lines[0], depth)
            // 多行：逐行分类，能导的都导，导不了的记原因
            val nodes = ArrayList<Map<String, Any?>>()
            val skipped = ArrayList<String>()
            for (line in lines) {
                val o = classifySingle(line, depth)
                when (o.kind) {
                    Kind.NODES -> nodes.addAll(o.proxies!!)
                    Kind.SUBSCRIPTION -> skipped.add("订阅链接不能和节点码混在一起")
                    Kind.INVALID -> skipped.add(o.reason ?: "解析失败")
                }
            }
            if (nodes.isEmpty()) {
                return invalid(skipped.firstOrNull() ?: "这不是节点码/订阅链接")
            }
            return Outcome(Kind.NODES, null, nodes, null, skipped)
        }

        private fun classifySingle(line: String, depth: Int): Outcome {
            val t = line.trim()
            if (t.startsWith("https://")) {
                return Outcome(Kind.SUBSCRIPTION, t, null, null, emptyList())
            }
            if (t.startsWith("http://")) {
                // 带账号密码的 http:// 是 HTTP 代理节点；
                // 不带的是订阅链接，但订阅只认 https
                val after = t.substring(7)
                val slash = after.indexOf("/")
                val authority = if (slash >= 0) after.substring(0, slash) else after
                if (authority.contains("@")) return tryParseNode(t)
                return invalid("扫到的不是 https 订阅链接，已拒绝导入")
            }
            if (t.startsWith("sub://", ignoreCase = true)) {
                // 小火箭分享订阅：sub://<base64>，解开就是订阅链接或节点码。
                // scheme 大小写不敏感（SUB:// 也认）；解开后递归走正常分类，
                // 订阅只认 https、base64 套娃最多两层（depth 机制，不绕过）。
                if (depth >= 2) return invalid("这不是节点码/订阅链接")
                val payload = t.substring(6).trim()
                val decoded = decodeBase64Loose(payload)
                if (decoded != null) return classifyDepth(decoded, depth + 1)
                // 解不开：把剩下的当原始 URL 再试一次（比如明文订阅链接）
                val raw = classifyDepth(payload, depth + 1)
                if (raw.kind != Kind.INVALID) return raw
                return invalid("sub:// 分享码解不开，请确认二维码内容完整")
            }
            if (t.contains("://")) return tryParseNode(t)
            // 没有 ://：可能是整条包了一层 base64 的分享码
            if (depth >= 2) return invalid("这不是节点码/订阅链接")
            val decoded = decodeBase64Loose(t) ?: return invalid("这不是节点码/订阅链接")
            return classifyDepth(decoded, depth + 1)
        }

        private fun tryParseNode(t: String): Outcome {
            return try {
                val proxy = NodeUriParser.parse(t)
                Outcome(Kind.NODES, null, listOf(proxy), null, emptyList())
            } catch (e: Exception) {
                invalid(e.message ?: "节点码解析失败")
            }
        }

        private fun invalid(reason: String): Outcome {
            return Outcome(Kind.INVALID, null, null, reason, emptyList())
        }

        /**
         * 宽松 base64 解码：标准与 URL-safe 通吃，缺 padding 自动补；
         * 解不开返回 null。只认长度够、字符集像 base64 的输入，
         * 避免把普通文字误当 base64 解。
         */
        @JvmStatic
        fun decodeBase64Loose(s: String): String? {
            val t = s.trim().replace("\\s+".toRegex(), "")
            if (t.length < 8) return null
            if (!t.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '-' || it == '_' || it == '=' }) {
                return null
            }
            return try {
                val norm = t.replace('-', '+').replace('_', '/')
                val padded = norm + "=".repeat((4 - norm.length % 4) % 4)
                String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
            } catch (e: Exception) {
                null
            }
        }

        /** 把节点列表拼成本地订阅文件用的 YAML（proxies: 列表）。 */
        @JvmStatic
        fun proxiesYaml(proxies: List<Map<String, Any?>>): String {
            val root = LinkedHashMap<String, Any?>()
            root["proxies"] = ArrayList(proxies)
            val opts = DumperOptions()
            opts.defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            opts.setAllowUnicode(true)
            return Yaml(opts).dump(root)
        }
    }
}
