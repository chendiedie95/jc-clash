package com.jcclash

import java.util.regex.Pattern

/**
 * MITM 模块解析（安卓侧，v2.3.7 第 9 项），与 Go 版
 * mini-clash-windows/app/mitm/module.go 同语义。
 *
 * 解析 Surge / Quantumult X / Stash 格式的模块文件：
 * [MITM]、[URL Rewrite]、[Header Rewrite]、[Body Rewrite]、
 * [Map Local]、[Script]、[Host]、[Rule]、[General]、
 * QuanX 的 [rewrite_local] / [mitm] / [filter_local]。
 *
 * 只解析 + 校验 + 管理，不执行脚本、不下载远程脚本、
 * 不做 TLS 拦截（拦截在 MitmCa + 集成层，见 INTEGRATION.md）。
 * 纯 Kotlin，不依赖 Android API，可进 JVM 单测。
 */
enum class MitmFormat { UNKNOWN, SURGE, QUANX }

data class MitmParseError(val line: Int, val msg: String) {
    override fun toString(): String = "第 $line 行：$msg"
}

data class MitmUrlRewrite(
    val rawPattern: String,
    val pattern: Pattern,
    val replacement: String,
    val kind: String, // reject / reject-200 / reject-img / reject-tinygif / reject-dict / reject-array / 302 / 307 / header
    val line: Int
)

data class MitmHeaderRewrite(
    val direction: String, // http-request / http-response
    val rawPattern: String,
    val pattern: Pattern,
    val op: String, // header-add / header-del / header-replace / header-replace-regex / raw-regex
    val field: String,
    val value: String = "",
    val regex: String = "",
    val replacement: String = "",
    val rawRegex: String = "",
    val rawRepl: String = "",
    val line: Int
)

data class MitmBodyRewrite(
    val direction: String, // http-response
    val rawPattern: String,
    val pattern: Pattern,
    val op: String, // body-replace / body-replace-regex
    val regex: String,
    val replacement: String,
    val line: Int
)

data class MitmMapLocal(
    val rawPattern: String,
    val pattern: Pattern,
    val status: Int,
    val body: String,
    val contentType: String,
    val filePath: String = "",
    val line: Int
)

/** 脚本引用。executable 恒为 false：本版只解析、不执行。 */
data class MitmScriptRef(
    val name: String,
    val type: String,
    val rawPattern: String,
    val pattern: Pattern?,
    val scriptPath: String,
    val requiresBody: Boolean,
    val timeout: Int,
    val executable: Boolean = false,
    val line: Int
)

class MitmModule(val name: String) {
    var desc: String = ""
    var author: String = ""
    var icon: String = ""
    var format: MitmFormat = MitmFormat.UNKNOWN
    val hostnames = mutableListOf<String>()
    val excludes = mutableListOf<String>()
    val disabled = mutableListOf<String>()
    val general = mutableMapOf<String, String>()
    val urlRewrites = mutableListOf<MitmUrlRewrite>()
    val headerRewrites = mutableListOf<MitmHeaderRewrite>()
    val bodyRewrites = mutableListOf<MitmBodyRewrite>()
    val mapLocals = mutableListOf<MitmMapLocal>()
    val scripts = mutableListOf<MitmScriptRef>()
    val hosts = mutableMapOf<String, String>()
    val rules = mutableListOf<String>()
    val warnings = mutableListOf<String>()
    val errors = mutableListOf<MitmParseError>()

    /** ok / failed（有解析错误）。failed 的模块不允许启用。 */
    fun status(): String = if (errors.isEmpty()) "ok" else "failed"
}

object MitmModuleParser {
    private val REJECT_KINDS = setOf(
        "reject", "reject-200", "reject-img",
        "reject-tinygif", "reject-dict", "reject-array"
    )

    fun parse(name: String, content: String): MitmModule {
        val mod = MitmModule(name)
        val p = Parser(mod)
        p.run(content)
        return mod
    }

    /** 判断 host 是否命中 MITM 域名表（正向命中且不在排除/禁用表里）。 */
    fun matchHostname(host: String, positive: List<String>, excludes: List<String>, disabled: List<String>): Boolean {
        val h = host.trim().lowercase().trimEnd('.')
        for (d in disabled) if (hostnameOne(h, d)) return false
        for (e in excludes) if (hostnameOne(h, e)) return false
        for (pt in positive) if (hostnameOne(h, pt)) return true
        return false
    }

    private fun hostnameOne(host: String, pattern: String): Boolean {
        val pt = pattern.trim().lowercase()
        if (pt == "*") return true
        if (pt.startsWith("*.")) {
            val suffix = pt.substring(1) // .example.com
            return host.endsWith(suffix) && host.length > suffix.length
        }
        return host == pt
    }

    private class Parser(val mod: MitmModule) {
        var section: String = ""
        var seenQuanX: Boolean = false

        fun run(content: String) {
            val lines = content.replace("\r\n", "\n").split("\n")
            for ((idx, raw) in lines.withIndex()) {
                val ln = idx + 1
                val line = raw.trim()
                // 元数据 #!name= 等必须先于通用注释判断：它也以 # 开头。
                if (line.startsWith("#!")) {
                    meta(line, ln)
                    continue
                }
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";") || line.startsWith("//")) continue
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length - 1).trim().lowercase()
                    // 注意：[MITM] 小写后也是 "mitm"，不能拿它当 QuanX 特征。
                    if (section == "rewrite_local" || section == "filter_local") seenQuanX = true
                    continue
                }
                dispatch(line, ln)
            }
            if (seenQuanX && mod.format == MitmFormat.UNKNOWN) mod.format = MitmFormat.QUANX
            if (mod.format == MitmFormat.UNKNOWN) mod.format = MitmFormat.SURGE
            if (content.contains("{{{")) {
                mod.warnings.add("模块含 {{{arguments}}} 占位符，未做参数展开：启用前需先填参数值")
            }
        }

        fun err(ln: Int, msg: String) { mod.errors.add(MitmParseError(ln, msg)) }
        fun warn(msg: String) { mod.warnings.add(msg) }

        fun compile(pattern: String, ln: Int): Pattern? {
            return try {
                Pattern.compile(pattern)
            } catch (e: Exception) {
                err(ln, "正则编译失败 \"$pattern\"：${e.message}（Java 正则与 Surge 的 ICU 语法有差异，如命名组写法不同）")
                null
            }
        }

        fun meta(line: String, ln: Int) {
            val kv = line.removePrefix("#!")
            val eq = kv.indexOf('=')
            if (eq < 0) return
            val k = kv.substring(0, eq).trim().lowercase()
            val v = kv.substring(eq + 1).trim()
            when (k) {
                // #!name= 只是文件里的自述名，模块名以调用方传入的为准。
                "name" -> Unit
                "desc" -> mod.desc = v
                "author" -> mod.author = v
                "icon" -> mod.icon = v
                "arguments" -> warn("第 $ln 行：#!arguments 声明的参数未展开，模块按原样解析")
            }
        }

        fun dispatch(line: String, ln: Int) {
            when (section) {
                "mitm" -> mitm(line, ln)
                "url rewrite", "rewrite" -> if (seenQuanX) quanxRewrite(line, ln) else surgeUrlRewrite(line, ln)
                "rewrite_local" -> quanxRewrite(line, ln)
                "header rewrite" -> headerRewrite(line, ln)
                "body rewrite" -> bodyRewrite(line, ln)
                "map local" -> mapLocal(line, ln)
                "script" -> script(line, ln)
                "host" -> host(line, ln)
                "rule" -> mod.rules.add(line)
                "general" -> general(line, ln)
                "filter_local" -> {
                    mod.rules.add(line)
                    warn("第 $ln 行：[filter_local] 规则只记录不执行（主机级过滤不在本版重写范围）")
                }
                "" -> surgeUrlRewrite(line, ln)
                else -> warn("第 $ln 行：未知小节 [$section]，该行已忽略")
            }
        }

        fun general(line: String, ln: Int) {
            val eq = line.indexOf('=')
            if (eq < 0) {
                err(ln, "[General] 行格式不对，应为 key = value：\"$line\"")
                return
            }
            mod.general[line.substring(0, eq).trim()] = stripInlineComment(line.substring(eq + 1))
        }

        fun mitm(line: String, ln: Int) {
            val eq = line.indexOf('=')
            if (eq < 0) {
                err(ln, "[MITM] 行格式不对，应为 key = value：\"$line\"")
                return
            }
            val key = line.substring(0, eq).trim().lowercase()
            val value = stripInlineComment(line.substring(eq + 1))
            when (key) {
                "hostname", "hostname-disabled" -> {
                    var v = value.trim()
                    v = v.removePrefix("%APPEND%").removePrefix("%INSERT%").trim()
                    for (h in v.split(",")) {
                        val host = h.trim()
                        if (host.isEmpty()) continue
                        if (!validHostnamePattern(host)) {
                            err(ln, "域名格式不对：\"$host\"（可用 *、*.example.com、example.com，- 前缀表示排除）")
                            continue
                        }
                        when {
                            host.startsWith("-") -> mod.excludes.add(host.removePrefix("-"))
                            key == "hostname-disabled" -> mod.disabled.add(host)
                            else -> mod.hostnames.add(host)
                        }
                    }
                }
                "skip-server-cert-verify" -> {
                    warn("第 $ln 行：skip-server-cert-verify 被模块要求，已忽略（只能由用户在设置里手动开）")
                    mod.general["mitm.$key"] = value
                }
                else -> mod.general["mitm.$key"] = value
            }
        }

        fun host(line: String, ln: Int) {
            val eq = line.indexOf('=')
            if (eq < 0) {
                err(ln, "[Host] 行格式不对，应为 域名 = IP：\"$line\"")
                return
            }
            val domain = line.substring(0, eq).trim()
            val ip = stripInlineComment(line.substring(eq + 1))
            if (!validHostnamePattern(domain) || domain.startsWith("-")) {
                err(ln, "[Host] 域名格式不对：\"$domain\"")
                return
            }
            if (!isValidIp(ip)) {
                err(ln, "[Host] IP 格式不对：\"$ip\"")
                return
            }
            mod.hosts[domain] = ip
        }

        fun surgeUrlRewrite(line: String, ln: Int) {
            val fields = splitQuoted(line)
            if (fields.size < 2 || fields.size > 3) {
                err(ln, "[URL Rewrite] 行格式不对，应为“正则 目标 [类型]”：\"$line\"")
                return
            }
            val pattern = unquote(fields[0])
            var kind = "header"
            var repl = ""
            when (fields.size) {
                2 -> if (REJECT_KINDS.contains(fields[1])) kind = fields[1] else repl = fields[1]
                3 -> {
                    repl = fields[1]
                    kind = fields[2]
                }
            }
            if (repl == "-") repl = ""
            if (!REJECT_KINDS.contains(kind) && kind != "302" && kind != "307" && kind != "header") {
                err(ln, "[URL Rewrite] 未知的重写类型 \"$kind\"（可用 reject 家族 / 302 / 307 / header）：\"$line\"")
                return
            }
            val re = compile(pattern, ln) ?: return
            mod.urlRewrites.add(MitmUrlRewrite(pattern, re, repl, kind, ln))
        }

        fun quanxRewrite(line: String, ln: Int) {
            val fields = splitQuoted(line)
            if (fields.size < 3 || fields[1] != "url") {
                err(ln, "[rewrite_local] 行格式不对，应为“正则 url 动词 [参数]”：\"$line\"")
                return
            }
            val pattern = unquote(fields[0])
            val verb = fields[2]
            val rest = fields.drop(3)
            when {
                REJECT_KINDS.contains(verb) -> {
                    val re = compile(pattern, ln) ?: return
                    mod.urlRewrites.add(MitmUrlRewrite(pattern, re, "", verb, ln))
                }
                verb == "302" || verb == "307" -> {
                    if (rest.isEmpty()) {
                        err(ln, "[rewrite_local] $verb 缺少跳转目标：\"$line\"")
                        return
                    }
                    val re = compile(pattern, ln) ?: return
                    mod.urlRewrites.add(MitmUrlRewrite(pattern, re, rest[0], verb, ln))
                }
                verb.startsWith("script-") -> quanxScript(pattern, verb, rest, line, ln)
                verb == "request-header" || verb == "response-header" -> quanxHeader(pattern, verb, rest, line, ln)
                verb == "request-body" || verb == "response-body" -> {
                    if (rest.size < 2) {
                        warn("第 $ln 行：$verb 参数不足，已忽略：\"$line\"")
                        return
                    }
                    val re = compile(pattern, ln) ?: return
                    val dir = if (verb == "response-body") "http-response" else "http-request"
                    mod.bodyRewrites.add(
                        MitmBodyRewrite(dir, pattern, re, "body-replace-regex", rest[0], rest[1], ln)
                    )
                }
                else -> warn("第 $ln 行：不支持的 rewrite_local 动词 \"$verb\"，已忽略")
            }
        }

        fun quanxScript(pattern: String, verb: String, rest: List<String>, line: String, ln: Int) {
            if (verb == "script-echo-response") {
                var status = 200
                var body = ""
                if (rest.isNotEmpty()) {
                    val n = rest[0].toIntOrNull()
                    if (n != null) {
                        status = n
                        body = rest.drop(1).joinToString(" ")
                    } else {
                        body = rest.joinToString(" ")
                    }
                }
                val re = compile(pattern, ln) ?: return
                val ct = if (body.trim().startsWith("{") || body.trim().startsWith("[")) "application/json" else "text/plain"
                mod.mapLocals.add(MitmMapLocal(pattern, re, status, body, ct, "", ln))
                return
            }
            if (rest.isEmpty()) {
                err(ln, "[rewrite_local] $verb 缺少脚本地址：\"$line\"")
                return
            }
            val re = compile(pattern, ln) ?: return
            mod.scripts.add(
                MitmScriptRef("", verb, pattern, re, rest[0], false, 0, false, ln)
            )
        }

        fun quanxHeader(pattern: String, verb: String, rest: List<String>, line: String, ln: Int) {
            if (rest.size < 3 || (rest[1] != "request-header" && rest[1] != "response-header")) {
                err(ln, "[rewrite_local] $verb 头重写格式不对，应为“正则 request-header 替换”：\"$line\"")
                return
            }
            val re = compile(pattern, ln) ?: return
            val dir = if (verb == "response-header") "http-response" else "http-request"
            val rawRe = rest[0]
            // 替换值里可能含空格，要把剩余字段拼回来。
            val rawRepl = rest.drop(2).joinToString(" ")
            val trick = parseQuanXHeaderTrick(rawRe, rawRepl)
            if (trick != null) {
                mod.headerRewrites.add(
                    MitmHeaderRewrite(dir, pattern, re, "header-replace", trick.first, trick.second, line = ln)
                )
                return
            }
            mod.headerRewrites.add(
                MitmHeaderRewrite(dir, pattern, re, "raw-regex", "", "", rawRegex = rawRe, rawRepl = rawRepl, line = ln)
            )
        }

        fun headerRewrite(line: String, ln: Int) {
            var fields = splitQuoted(line)
            var dir = "http-request"
            if (fields.isNotEmpty() && (fields[0] == "http-request" || fields[0] == "http-response")) {
                dir = fields[0]
                fields = fields.drop(1)
            }
            if (fields.size < 3) {
                err(ln, "[Header Rewrite] 行格式不对，应为“[方向] 正则 操作 字段 [值]”：\"$line\"")
                return
            }
            val pattern = unquote(fields[0])
            val op = fields[1]
            val field = fields[2]
            if (op != "header-add" && op != "header-del" && op != "header-replace" && op != "header-replace-regex") {
                err(ln, "[Header Rewrite] 未知的操作 \"$op\"（可用 header-add / header-del / header-replace / header-replace-regex）：\"$line\"")
                return
            }
            if ((op == "header-add" || op == "header-replace") && fields.size < 4) {
                err(ln, "[Header Rewrite] $op 缺少新值：\"$line\"")
                return
            }
            if (op == "header-replace-regex" && fields.size < 5) {
                err(ln, "[Header Rewrite] header-replace-regex 缺少正则与替换模板：\"$line\"")
                return
            }
            val re = compile(pattern, ln) ?: return
            val hr = MitmHeaderRewrite(
                direction = dir, rawPattern = pattern, pattern = re, op = op, field = field, line = ln,
                value = if (fields.size >= 4) fields[3] else "",
                regex = if (op == "header-replace-regex") fields[3] else "",
                replacement = if (op == "header-replace-regex") fields[4] else ""
            )
            mod.headerRewrites.add(hr)
        }

        fun bodyRewrite(line: String, ln: Int) {
            var fields = splitQuoted(line)
            var dir = "http-response"
            if (fields.isNotEmpty() && (fields[0] == "http-request" || fields[0] == "http-response")) {
                dir = fields[0]
                fields = fields.drop(1)
            }
            if (fields.size < 2) {
                err(ln, "[Body Rewrite] 行格式不对：\"$line\"")
                return
            }
            val pattern = unquote(fields[0])
            val op = fields[1]
            when (op) {
                "body-replace-regex", "body-replace" -> {
                    if (fields.size < 4) {
                        err(ln, "[Body Rewrite] $op 缺少参数：\"$line\"")
                        return
                    }
                    val re = compile(pattern, ln) ?: return
                    mod.bodyRewrites.add(MitmBodyRewrite(dir, pattern, re, op, fields[2], fields[3], ln))
                }
                else -> warn("第 $ln 行：[Body Rewrite] 不支持的操作 \"$op\"（本版只做 body-replace / body-replace-regex，json-jq 等未做），已忽略")
            }
        }

        fun mapLocal(line: String, ln: Int) {
            val fields = splitQuoted(line)
            if (fields.size < 2) {
                err(ln, "[Map Local] 行格式不对，应为“正则 data=\"内容\" 或 正则 文件路径”：\"$line\"")
                return
            }
            val pattern = unquote(fields[0])
            val re = compile(pattern, ln) ?: return
            val second = fields[1]
            if (second.startsWith("data=")) {
                var body = unquote(second.removePrefix("data="))
                // 真实模块里 JSON 常写成 data="{\"k\":1}"：把转义的引号还原。
                body = body.replace("\\\"", "\"")
                val ct = if (body.trim().startsWith("{") || body.trim().startsWith("[")) "application/json" else "text/plain"
                mod.mapLocals.add(MitmMapLocal(pattern, re, 200, body, ct, "", ln))
            } else {
                mod.mapLocals.add(MitmMapLocal(pattern, re, 200, "", "text/plain", second, ln))
            }
        }

        fun script(line: String, ln: Int) {
            val eq = line.indexOf('=')
            if (eq < 0) {
                err(ln, "[Script] 行格式不对，应为“名字 = type=..., pattern=..., script-path=...”：\"$line\"")
                return
            }
            val name = line.substring(0, eq).trim()
            val rest = line.substring(eq + 1)
            var type = ""
            var rawPattern = ""
            var compiled: Pattern? = null
            var scriptPath = ""
            var requiresBody = false
            var timeout = 0
            for (kv in rest.split(",")) {
                val e2 = kv.indexOf('=')
                if (e2 < 0) continue
                val k = kv.substring(0, e2).trim().lowercase()
                val v = kv.substring(e2 + 1).trim()
                when (k) {
                    "type" -> type = v
                    "pattern" -> {
                        rawPattern = v
                        compiled = compile(v, ln)
                    }
                    "script-path" -> scriptPath = v
                    "requires-body" -> requiresBody = (v == "true" || v == "1")
                    "timeout" -> timeout = v.toIntOrNull() ?: 0
                }
            }
            if (type.isEmpty() || compiled == null || scriptPath.isEmpty()) {
                err(ln, "[Script] 缺少 type / pattern / script-path：\"$line\"")
                return
            }
            if (scriptPath.startsWith("http://")) {
                err(ln, "[Script] 脚本地址只接受 https 或本地路径，不接受 http：\"$scriptPath\"")
                return
            }
            mod.scripts.add(MitmScriptRef(name, type, rawPattern, compiled, scriptPath, requiresBody, timeout, false, ln))
        }
    }

    /** QuanX (\r\n)Name:.+(\r\n) / $1Name: value$2 惯用写法 → (字段, 新值)。 */
    fun parseQuanXHeaderTrick(rawRe: String, rawRepl: String): Pair<String, String>? {
        // 字面量由字节拼：反斜杠(92) r(114) 反斜杠(92) n(110)，不是真换行。
        val crlf = "(" + String(byteArrayOf(92, 114, 92, 110), Charsets.UTF_8) + ")"
        if (!rawRe.startsWith(crlf)) return null
        val rest = rawRe.removePrefix(crlf)
        val colon = rest.indexOf(':')
        if (colon < 0) return null
        val name = rest.substring(0, colon).trim()
        val tail = rest.substring(colon + 1)
        if (name.isEmpty() || !tail.contains(".+")) return null
        var repl = rawRepl.removePrefix("\$1").removeSuffix("\$2")
        val colon2 = repl.indexOf(':')
        if (colon2 < 0) return null
        if (repl.substring(0, colon2).trim() != name) return null
        return Pair(name, repl.substring(colon2 + 1).trim())
    }

    /** 按空白切分，尊重双引号（引号内的空白不切分）。 */
    fun splitQuoted(s: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuote = false
        for (c in s) {
            when {
                c == '"' -> {
                    inQuote = !inQuote
                    cur.append(c)
                }
                (c == ' ' || c == '\t') && !inQuote -> {
                    if (cur.isNotEmpty()) {
                        out.add(cur.toString())
                        cur.clear()
                    }
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    fun unquote(s: String): String {
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length - 1)
        return s
    }

    fun stripInlineComment(s: String): String {
        val i = s.indexOf(" #")
        return if (i >= 0) s.substring(0, i).trim() else s.trim()
    }

    fun validHostnamePattern(h: String): Boolean {
        var host = h.removePrefix("-")
        if (host.isEmpty()) return false
        if (host == "*") return true
        if (host.startsWith("*.")) host = host.substring(2)
        if (host.contains(" ") || host.contains("/") || host.contains("\\") || host.contains("*")) return false
        val labels = host.split(".")
        if (labels.isEmpty()) return false
        for (lb in labels) {
            if (lb.isEmpty()) return false
            for (c in lb) {
                if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-')) return false
            }
        }
        return true
    }

    fun isValidIp(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size == 4) {
            return parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
        }
        // IPv6：简单校验（冒号分隔的十六进制段）。
        if (ip.contains(":")) {
            return ip.split(":").all { seg -> seg.isEmpty() || seg.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }
        }
        return false
    }
}

/** 模块管理器：解析、启用/停用、汇总 MITM 域名。 */
class MitmManager {
    private val modules = LinkedHashMap<String, MitmModule>()
    private val enabled = HashMap<String, Boolean>()

    /** 解析并加入一个模块。解析失败时模块照样存下来，但默认不启用。 */
    fun add(name: String, content: String): MitmModule {
        val mod = MitmModuleParser.parse(name, content)
        modules[name] = mod
        enabled[name] = mod.errors.isEmpty()
        return mod
    }

    fun remove(name: String) {
        modules.remove(name)
        enabled.remove(name)
    }

    /** 启用/停用模块。failed 的模块不允许启用。 */
    fun setEnabled(name: String, on: Boolean): String? {
        val mod = modules[name] ?: return "没有这个模块：$name"
        if (on && mod.errors.isNotEmpty()) return "模块 $name 解析失败（${mod.errors.size} 个错误），不能启用"
        enabled[name] = on
        return null
    }

    fun get(name: String): MitmModule? = modules[name]

    fun list(): List<String> = modules.keys.toList()

    fun enabledModules(): List<MitmModule> =
        modules.entries.filter { enabled[it.key] == true }.map { it.value }

    /** 汇总已启用模块的 MITM 域名（正向、排除、禁用三张表）。 */
    fun hostnames(): Triple<List<String>, List<String>, List<String>> {
        val pos = mutableListOf<String>()
        val ex = mutableListOf<String>()
        val dis = mutableListOf<String>()
        for (m in enabledModules()) {
            pos.addAll(m.hostnames)
            ex.addAll(m.excludes)
            dis.addAll(m.disabled)
        }
        return Triple(pos, ex, dis)
    }

    fun matchesMitm(host: String): Boolean {
        val (pos, ex, dis) = hostnames()
        return MitmModuleParser.matchHostname(host, pos, ex, dis)
    }

    fun resolveHost(host: String): String? {
        for (m in enabledModules()) {
            m.hosts[host.lowercase()]?.let { return it }
        }
        return null
    }
}
