package com.jcclash

import java.io.File
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * MITM 重写引擎（安卓侧，v2.3.7 第 9 项），与 Go 版
 * mini-clash-windows/app/mitm/rewrite.go 同语义。
 *
 * 语义（与 Surge/QuanX 一致）：URL 重写与 map-local 首条命中即停；
 * Header 重写与 Body 重写全部执行，按顺序来。
 * Content-Length / Transfer-Encoding 不允许被头重写改。
 * Body 重写只做文本类 Content-Type、1MB 以内。
 *
 * 纯 Kotlin，不依赖 Android API，可进 JVM 单测。
 */
data class MitmHttpRequest(
    val method: String,
    val url: String,
    val headers: MutableMap<String, MutableList<String>>,
    val body: ByteArray
)

data class MitmHttpResponse(
    val status: Int,
    val headers: MutableMap<String, MutableList<String>>,
    val body: ByteArray,
    val contentType: String = ""
)

/** ProcessRequest 的结果。action：forward / reject / redirect / maplocal。 */
data class MitmRequestOutcome(
    val action: String,
    val response: MitmHttpResponse? = null,
    val newUrl: String = "",
    val headers: MutableMap<String, MutableList<String>> = mutableMapOf()
)

class MitmEngine(val manager: MitmManager) {
    var maxBodySize: Int = DEFAULT_MAX_BODY_SIZE

    companion object {
        const val DEFAULT_MAX_BODY_SIZE = 1 shl 20
        val GIF_1X1: ByteArray = byteArrayOf(
            0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
            0x80.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00,
            0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x21, 0xf9.toByte(),
            0x04, 0x01, 0x00, 0x00, 0x00, 0x00, 0x2c, 0x00, 0x00, 0x00,
            0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01,
            0x00, 0x3b
        )

        fun rejectResponse(kind: String): MitmHttpResponse {
            return when (kind) {
                "reject" -> MitmHttpResponse(404, mutableMapOf(), byteArrayOf())
                "reject-200" -> MitmHttpResponse(200, mutableMapOf(), byteArrayOf())
                "reject-img", "reject-tinygif" -> MitmHttpResponse(
                    200, mutableMapOf("Content-Type" to mutableListOf("image/gif")),
                    GIF_1X1, "image/gif"
                )
                "reject-dict" -> MitmHttpResponse(
                    200, mutableMapOf("Content-Type" to mutableListOf("application/json")),
                    "{}".toByteArray(Charsets.UTF_8), "application/json"
                )
                "reject-array" -> MitmHttpResponse(
                    200, mutableMapOf("Content-Type" to mutableListOf("application/json")),
                    "[]".toByteArray(Charsets.UTF_8), "application/json"
                )
                else -> MitmHttpResponse(404, mutableMapOf(), byteArrayOf())
            }
        }

        fun isTextContent(ct: String): Boolean {
            var c = ct.lowercase().trim()
            val semi = c.indexOf(';')
            if (semi >= 0) c = c.substring(0, semi).trim()
            return when (c) {
                "text/plain", "text/html", "text/css", "text/javascript",
                "application/json", "application/javascript", "application/xml",
                "text/xml", "application/x-www-form-urlencoded" -> true
                else -> c.startsWith("text/") || c.endsWith("+json")
            }
        }

        fun isFramingHeader(field: String): Boolean {
            val f = field.lowercase().trim()
            return f == "content-length" || f == "transfer-encoding"
        }

        /** 头名规范化（首字母大写，其余小写，短横线分隔的每段都如此）。 */
        fun canonHeader(name: String): String {
            return name.split("-").joinToString("-") { seg ->
                if (seg.isEmpty()) seg else seg[0].uppercaseChar() + seg.substring(1).lowercase()
            }
        }

        /** Go regexp.ReplaceAllString 语义：$1 展开捕获组。Java 的
         * Matcher.replaceAll 也用 $1；替换模板非法（如 $9 不存在）
         * 时退回原串，不编结果。 */
        fun replaceGroups(pattern: Pattern, input: String, replacement: String): String {
            return try {
                pattern.matcher(input).replaceAll(replacement)
            } catch (e: Exception) {
                input
            }
        }

        /** Java replaceAll 的替换串里 $ 与 \ 有特殊含义；调用方传进来的
         * 替换模板按字面走时先 quote。 */
        fun quoteReplacement(s: String): String = Matcher.quoteReplacement(s)

        fun copyHeaders(src: Map<String, List<String>>): MutableMap<String, MutableList<String>> {
            val out = mutableMapOf<String, MutableList<String>>()
            for ((k, v) in src) out[canonHeader(k)] = v.toMutableList()
            return out
        }

        fun getHeader(h: Map<String, List<String>>, name: String): String {
            val key = canonHeader(name)
            return h[key]?.firstOrNull() ?: ""
        }
    }

    /**
     * 只做规则匹配、不改动任何内容：返回命中 req 的规则标签
     * （v3.0 “只看不改”：Flows 页用它标出命中规则的请求，真正的改写与
     * 断点不在本版做）。语义与 processRequest/processResponse 的匹配
     * 顺序一致：URL 重写与 map-local 只取首条命中，Header/Body 全部列出。
     * respContentType 为空时不匹配 Body 规则（不知道响应类型）。
     */
    fun matchRules(req: MitmHttpRequest, respContentType: String = ""): List<String> {
        val out = mutableListOf<String>()
        val mods = manager.enabledModules()

        // 1. URL 重写：首条命中即停。
        outerUrl@ for (mod in mods) {
            for (r in mod.urlRewrites) {
                if (!r.pattern.matcher(req.url).find()) continue
                out.add("${mod.name} · URL重写 ${r.rawPattern} → ${r.kind}")
                break@outerUrl
            }
        }
        // 2. 请求头重写：全部列出。
        for (mod in mods) {
            for (hr in mod.headerRewrites) {
                if (hr.direction != "http-request") continue
                if (!hr.pattern.matcher(req.url).find()) continue
                out.add("${mod.name} · 请求头重写 ${hr.rawPattern} (${hr.op})")
            }
        }
        // 3. map-local：首条命中即停。
        outerMap@ for (mod in mods) {
            for (ml in mod.mapLocals) {
                if (!ml.pattern.matcher(req.url).find()) continue
                out.add("${mod.name} · 本地映射 ${ml.rawPattern}")
                break@outerMap
            }
        }
        // 4. 响应头重写：全部列出。
        for (mod in mods) {
            for (hr in mod.headerRewrites) {
                if (hr.direction != "http-response") continue
                if (!hr.pattern.matcher(req.url).find()) continue
                out.add("${mod.name} · 响应头重写 ${hr.rawPattern} (${hr.op})")
            }
        }
        // 5. Body 重写：只在文本类响应上匹配。
        if (respContentType.isNotEmpty() && isTextContent(respContentType)) {
            for (mod in mods) {
                for (br in mod.bodyRewrites) {
                    if (br.direction != "http-response") continue
                    if (!br.pattern.matcher(req.url).find()) continue
                    out.add("${mod.name} · Body重写 ${br.rawPattern} (${br.op})")
                }
            }
        }
        return out
    }

    /** 对请求应用 URL 重写、请求头重写、map-local。 */
    fun processRequest(req: MitmHttpRequest): MitmRequestOutcome {
        val hdr = copyHeaders(req.headers)
        var newUrl = req.url
        val mods = manager.enabledModules()

        // 1. URL 重写：首条命中即停。透明重写只替换匹配到的部分，其余保留。
        //    规则一律按原始 URL 匹配（与 Go 版一致）。
        outer@ for (mod in mods) {
            for (r in mod.urlRewrites) {
                if (!r.pattern.matcher(req.url).find()) continue
                when (r.kind) {
                    "reject", "reject-200", "reject-img", "reject-tinygif", "reject-dict", "reject-array" ->
                        return MitmRequestOutcome("reject", rejectResponse(r.kind))
                    "302", "307" -> {
                        val target = replaceGroups(r.pattern, req.url, r.replacement)
                        val h = mutableMapOf("Location" to mutableListOf(target))
                        val status = if (r.kind == "307") 307 else 302
                        return MitmRequestOutcome("redirect", MitmHttpResponse(status, h, byteArrayOf()))
                    }
                    "header" -> {
                        newUrl = replaceGroups(r.pattern, req.url, r.replacement)
                        // 透明重写后 Host 头要跟上新地址。
                        try {
                            val u = java.net.URL(newUrl)
                            if (u.host.isNotEmpty()) {
                                hdr["Host"] = mutableListOf(u.host)
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
                break@outer
            }
        }

        // 2. 请求头重写：全部执行。
        for (mod in mods) {
            for (hr in mod.headerRewrites) {
                if (hr.direction != "http-request") continue
                if (!hr.pattern.matcher(req.url).find()) continue
                applyHeaderRewrite(hdr, hr)
            }
        }
        // 3. map-local：首条命中即停。
        for (mod in mods) {
            for (ml in mod.mapLocals) {
                if (!ml.pattern.matcher(req.url).find()) continue
                var body = ml.body.toByteArray(Charsets.UTF_8)
                val ct = ml.contentType
                if (ml.filePath.isNotEmpty()) {
                    val f = File(ml.filePath)
                    if (!f.isFile) {
                        return MitmRequestOutcome(
                            "reject",
                            MitmHttpResponse(404, mutableMapOf(), "map-local 文件读不到".toByteArray(Charsets.UTF_8))
                        )
                    }
                    val data = f.readBytes()
                    if (data.size > DEFAULT_MAX_BODY_SIZE) {
                        return MitmRequestOutcome(
                            "reject",
                            MitmHttpResponse(413, mutableMapOf(), "map-local 文件超过 1MB".toByteArray(Charsets.UTF_8))
                        )
                    }
                    body = data
                }
                val h = mutableMapOf<String, MutableList<String>>()
                if (ct.isNotEmpty()) h["Content-Type"] = mutableListOf(ct)
                return MitmRequestOutcome(
                    "maplocal",
                    MitmHttpResponse(ml.status, h, body, ct)
                )
            }
        }
        return MitmRequestOutcome("forward", null, newUrl, hdr)
    }

    /** 对响应应用响应头重写与 Body 重写。 */
    fun processResponse(req: MitmHttpRequest, resp: MitmHttpResponse): MitmHttpResponse {
        val hdr = copyHeaders(resp.headers)
        var out = MitmHttpResponse(resp.status, hdr, resp.body, resp.contentType)
        val mods = manager.enabledModules()

        for (mod in mods) {
            for (hr in mod.headerRewrites) {
                if (hr.direction != "http-response") continue
                if (!hr.pattern.matcher(req.url).find()) continue
                applyHeaderRewrite(hdr, hr)
            }
        }

        var ct = out.contentType
        if (ct.isEmpty()) ct = getHeader(hdr, "Content-Type")
        if (isTextContent(ct) && out.body.size <= maxBodySize) {
            var body = String(out.body, Charsets.UTF_8)
            for (mod in mods) {
                for (br in mod.bodyRewrites) {
                    if (br.direction != "http-response") continue
                    if (!br.pattern.matcher(req.url).find()) continue
                    when (br.op) {
                        "body-replace" -> body = body.replace(br.regex, br.replacement)
                        "body-replace-regex" -> {
                            try {
                                val re = java.util.regex.Pattern.compile(br.regex)
                                body = re.matcher(body).replaceAll(quoteReplacement(br.replacement))
                            } catch (_: Exception) {
                                // 坏的 body 正则：跳过该规则。
                            }
                        }
                    }
                }
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            hdr.remove("Content-Length")
            out = MitmHttpResponse(out.status, hdr, bytes, out.contentType)
        }
        return out
    }

    fun applyHeaderRewrite(hdr: MutableMap<String, MutableList<String>>, hr: MitmHeaderRewrite) {
        when (hr.op) {
            "header-add" -> {
                if (isFramingHeader(hr.field)) return
                val k = canonHeader(hr.field)
                hdr.getOrPut(k) { mutableListOf() }.add(hr.value)
            }
            "header-del" -> {
                if (isFramingHeader(hr.field)) return
                hdr.remove(canonHeader(hr.field))
            }
            "header-replace" -> {
                if (isFramingHeader(hr.field)) return
                val k = canonHeader(hr.field)
                if (hdr.containsKey(k)) hdr[k] = mutableListOf(hr.value)
            }
            "header-replace-regex" -> {
                if (isFramingHeader(hr.field)) return
                val k = canonHeader(hr.field)
                val vals = hdr[k] ?: return
                try {
                    val re = java.util.regex.Pattern.compile(hr.regex)
                    hdr[k] = vals.map { v -> re.matcher(v).replaceAll(hr.replacement) }.toMutableList()
                } catch (_: Exception) {
                    // 坏正则：跳过。
                }
            }
            "raw-regex" -> {
                // QuanX 的 (\r\n) 写法：对原始头块做正则替换再解析回来。
                val raw = serializeHeaders(hdr)
                try {
                    val re = java.util.regex.Pattern.compile(hr.rawRegex)
                    val replaced = re.matcher(raw).replaceAll(hr.rawRepl)
                    val nh = parseHeaderBlock(replaced)
                    hdr.clear()
                    hdr.putAll(nh)
                } catch (_: Exception) {
                    // 坏正则：跳过。
                }
            }
        }
    }

    private fun serializeHeaders(hdr: Map<String, List<String>>): String {
        val b = StringBuilder()
        for ((k, vs) in hdr) {
            for (v in vs) b.append(k).append(": ").append(v).append("\r\n")
        }
        return b.toString()
    }

    private fun parseHeaderBlock(raw: String): MutableMap<String, MutableList<String>> {
        val hdr = mutableMapOf<String, MutableList<String>>()
        for (line in raw.split("\r\n")) {
            if (line.isEmpty()) continue
            val idx = line.indexOf(':')
            if (idx < 0) continue
            val k = canonHeader(line.substring(0, idx).trim())
            val v = line.substring(idx + 1).trim()
            hdr.getOrPut(k) { mutableListOf() }.add(v)
        }
        return hdr
    }
}
