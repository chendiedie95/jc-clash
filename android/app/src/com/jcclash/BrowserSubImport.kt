package com.jcclash

import java.net.URL

/**
 * 浏览器导入订阅（过 Cloudflare 验证）的纯逻辑：页面分类、Cookie 头
 * 解析/组装、过期判断、订阅正文归一化成 YAML。
 *
 * 背景：有些面板订阅（如赔钱.com）前面挡了一层 Cloudflare JS 验证
 * （Cf-Mitigated: challenge），换什么 UA 都拿 403，SubFetcher 的纯
 * HTTP 拉取永远只能拿到验证页；只有真浏览器（WebView，Chromium
 * 引擎）能让用户自己过验证。验证通过后页面正文就是订阅文本，取
 * document.body.innerText 拿到，再走现有的解析/入库流程。
 *
 * 安全边界（与 SubFetcher 的防后门硬规矩一致）：
 * - 只认 https 订阅地址（校验在调用方，见 MainActivity）；
 * - Cookie 只发给订阅自己的 host：SubFetcher 的跳转只许同站，所以
 *   Cookie 头永远只发给同一个 host，不会漏给陌生站（与 Authorization
 *   头同一条规矩）；
 * - 不接任何第三方打码/绕验证服务，验证页由用户自己在 WebView 里过；
 * - 订阅 URL 本身不落盘、不进日志（调用方只传内存里的串）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * Cookie 的加密存放见 CfCookieStore（AndroidKeyStore + 私有
 * SharedPreferences）；这里只定义接口与一个内存实现（单测用）。
 */
class BrowserSubImport private constructor() {

    /** WebView 里当前页面的内容属于哪一类。 */
    enum class PageKind {
        /** 正文能解析出节点（YAML / base64 YAML / 多行节点链接）。 */
        SUBSCRIPTION,
        /** 还在 Cloudflare 验证页上（或别的 JS 验证页）。 */
        CHALLENGE,
        /** 既不是订阅也不是验证页（错页、报错页等）。 */
        OTHER
    }

    /** Cookie 存取接口：按 host 存一条 Cookie 请求头。 */
    interface CookieStore {
        fun get(host: String): String?
        fun put(host: String, cookieHeader: String)
        fun remove(host: String)
        fun has(host: String): Boolean {
            return get(host) != null
        }
    }

    /** 内存实现（单测用；真机上用 CfCookieStore 加密存）。 */
    class InMemoryCookieStore : CookieStore {
        private val map = HashMap<String, String>()
        override fun get(host: String): String? = map[host]
        override fun put(host: String, cookieHeader: String) {
            map[host] = cookieHeader
        }

        override fun remove(host: String) {
            map.remove(host)
        }
    }

    companion object {
        /** 验证页正文里的特征词（小写匹配）。 */
        private val CHALLENGE_MARKERS = listOf(
            "just a moment",
            "checking your browser",
            "attention required",
            "cf-challenge",
            "cf-error",
            "enable javascript and cookies",
            "verify you are human",
            "are you a robot",
            "ddos protection"
        )

        /**
         * Cookie 属性名：CookieManager.getCookie 返回的串一般只有
         * `k=v; k2=v2`，但有的站会混进属性；组装请求头时丢掉这些，
         * 只留真正的 cookie 对（属性发回去没有意义，还可能被当成
         * 名字空的 cookie 对干扰服务端解析）。
         */
        private val COOKIE_ATTRIBUTES = setOf(
            "path", "expires", "max-age", "domain", "secure",
            "httponly", "samesite", "partitioned"
        )

        /** 取 URL 的 host（小写）；取不到返回 null。 */
        @JvmStatic
        fun hostOf(url: String?): String? {
            if (url.isNullOrBlank()) return null
            return try {
                val h = URL(url).host
                if (h.isNullOrEmpty()) null else h.lowercase(java.util.Locale.US)
            } catch (e: Exception) {
                null
            }
        }

        /** 页面正文里能解析出几个节点（0 表示不是订阅文本）。 */
        @JvmStatic
        fun countProxies(text: String?): Int {
            if (text.isNullOrBlank()) return 0
            try {
                val parsed = SubParser.parse(text)
                if (parsed.proxies.isNotEmpty()) return parsed.proxies.size
            } catch (ignored: Exception) {
            }
            return try {
                LinkConvert.decodeLinks(text).proxies.size
            } catch (ignored: Exception) {
                0
            }
        }

        /**
         * 给一段 WebView 里取到的页面正文分类：先看能不能解析出节点
         * （订阅优先，验证页正文里不会有节点），再看有没有验证页
         * 特征词，都没有就是 OTHER。
         */
        @JvmStatic
        fun classifyPageText(text: String?): PageKind {
            if (text.isNullOrBlank()) return PageKind.OTHER
            if (countProxies(text) > 0) return PageKind.SUBSCRIPTION
            val lower = text.lowercase(java.util.Locale.US)
            for (m in CHALLENGE_MARKERS) {
                if (lower.contains(m)) return PageKind.CHALLENGE
            }
            return PageKind.OTHER
        }

        /**
         * 把 WebView 取到的订阅正文归一化成能直接存 sub_<i>.yaml 的
         * YAML：本身就是 YAML（或 base64 YAML）就原样返回；是多行
         * 节点链接就解析成节点再拼成 `proxies:` YAML（SubStore 只认
         * YAML，直接存链接行下次读不出来）；都不是就抛异常。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun normalizeToYaml(text: String?): String {
            if (text.isNullOrBlank()) throw Exception("订阅内容为空")
            try {
                val parsed = SubParser.parse(text)
                if (parsed.proxies.isNotEmpty()) return text
            } catch (ignored: Exception) {
            }
            val links = try {
                LinkConvert.decodeLinks(text)
            } catch (e: Exception) {
                throw Exception("订阅里没有可用节点")
            }
            if (links.proxies.isEmpty()) throw Exception("订阅里没有可用节点")
            return ScanImport.proxiesYaml(links.proxies)
        }

        /**
         * 解析一条 Cookie 头（`k=v; k2=v2`，可能混进 Path/HttpOnly
         * 之类的属性）→ 只要真正的 cookie 对。没有 `=` 的段丢掉。
         */
        @JvmStatic
        fun parseCookieHeader(header: String?): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            if (header.isNullOrBlank()) return out
            for (part in header.split(';')) {
                val seg = part.trim()
                if (seg.isEmpty()) continue
                val eq = seg.indexOf('=')
                if (eq <= 0) continue
                val name = seg.substring(0, eq).trim()
                if (name.isEmpty()) continue
                if (COOKIE_ATTRIBUTES.contains(name.lowercase(java.util.Locale.US))) continue
                out[name] = seg.substring(eq + 1).trim()
            }
            return out
        }

        /** 把 cookie 对拼回一条 Cookie 请求头（`k=v; k2=v2`）。 */
        @JvmStatic
        fun buildCookieHeader(pairs: Map<String, String>): String {
            return pairs.entries.joinToString("; ") { it.key + "=" + it.value }
        }

        /**
         * 下载失败是不是“浏览器验证过期”：曾用浏览器 cookie 拉订阅，
         * 又拿到 403，就是 cf_clearance 之类的验证 cookie 失效了
         * （不是订阅本身 403——没 cookie 时的 403 可能是站方直接拒，
         * 不归到这一类，调用方只在 hadCookie 时才调这个判断）。
         */
        @JvmStatic
        fun isExpiredAuthError(message: String?): Boolean {
            return message != null && message.contains("403")
        }
    }
}
