package com.jcclash

/**
 * 迷你 JSON 解析器（纯 Kotlin，不依赖 Android API，可在 JVM 上单测）。
 *
 * 只为解析核心控制接口这类小 JSON 而写：对象、数组、字符串、数字、
 * true/false/null。数字是整数时返回 Long，否则返回 Double。
 * 解析失败抛异常，调用方按“测不到”处理。
 *
 * 由 Json.java 迁移而来：类名、包名、公开接口不变。
 */
class Json private constructor(private val text: String) {

    private var pos = 0

    companion object {
        /** 解析一段 JSON 文本，返回 Map / List / String / Long / Double / Boolean / null。 */
        @JvmStatic
        @Throws(Exception::class)
        fun parse(text: String?): Any? {
            if (text == null) throw Exception("JSON 为空")
            val p = Json(text)
            p.skipWs()
            val v = p.value()
            p.skipWs()
            if (p.pos != p.text.length) throw Exception("JSON 尾部有多余内容")
            return v
        }

        /** 取对象里的 Map（不是对象返回 null）。 */
        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun obj(v: Any?): Map<String, Any?>? = v as? Map<String, Any?>

        /** 取数组里的 List（不是数组返回 null）。 */
        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun arr(v: Any?): List<Any?>? = v as? List<Any?>

        /** 取对象里某字段的字符串值，缺失或不是字符串返回 def。 */
        @JvmStatic
        fun str(m: Map<String, Any?>?, key: String, def: String): String {
            if (m == null) return def
            val v = m[key]
            if (v is String) return v
            if (v is Number) return v.toString()
            return def
        }

        /** 取对象里某字段的 long 值，缺失或不是数字返回 def。 */
        @JvmStatic
        fun num(m: Map<String, Any?>?, key: String, def: Long): Long {
            if (m == null) return def
            val v = m[key]
            if (v is Number) return v.toLong()
            return def
        }
    }

    private fun skipWs() {
        while (pos < text.length) {
            val c = text[pos]
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++ else break
        }
    }

    @Throws(Exception::class)
    private fun value(): Any? {
        if (pos >= text.length) throw Exception("JSON 意外结束")
        return when (val c = text[pos]) {
            '{' -> objectValue()
            '[' -> array()
            '"' -> string()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> number()
        }
    }

    @Throws(Exception::class)
    private fun literal(word: String, v: Any?): Any? {
        if (!text.startsWith(word, pos)) throw Exception("JSON 字面量错误 @$pos")
        pos += word.length
        return v
    }

    @Throws(Exception::class)
    private fun objectValue(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        pos++ // {
        skipWs()
        if (pos < text.length && text[pos] == '}') {
            pos++
            return m
        }
        while (true) {
            skipWs()
            if (pos >= text.length || text[pos] != '"') {
                throw Exception("JSON 对象键必须是字符串 @$pos")
            }
            val key = string()
            skipWs()
            if (pos >= text.length || text[pos] != ':') {
                throw Exception("JSON 对象缺冒号 @$pos")
            }
            pos++
            skipWs()
            m[key] = value()
            skipWs()
            if (pos >= text.length) throw Exception("JSON 对象意外结束")
            val c = text[pos]
            if (c == '}') {
                pos++
                return m
            }
            if (c != ',') throw Exception("JSON 对象缺逗号 @$pos")
            pos++
        }
    }

    @Throws(Exception::class)
    private fun array(): List<Any?> {
        val list = ArrayList<Any?>()
        pos++ // [
        skipWs()
        if (pos < text.length && text[pos] == ']') {
            pos++
            return list
        }
        while (true) {
            skipWs()
            list.add(value())
            skipWs()
            if (pos >= text.length) throw Exception("JSON 数组意外结束")
            val c = text[pos]
            if (c == ']') {
                pos++
                return list
            }
            if (c != ',') throw Exception("JSON 数组缺逗号 @$pos")
            pos++
        }
    }

    @Throws(Exception::class)
    private fun string(): String {
        pos++ // "
        val sb = StringBuilder()
        while (pos < text.length) {
            val c = text[pos++]
            if (c == '"') return sb.toString()
            if (c == '\\') {
                if (pos >= text.length) break
                val e = text[pos++]
                when (e) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (pos + 4 > text.length) throw Exception("JSON \\u 转义不完整")
                        sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                        pos += 4
                    }
                    else -> throw Exception("JSON 未知转义 \\$e")
                }
            } else {
                sb.append(c)
            }
        }
        throw Exception("JSON 字符串未闭合")
    }

    @Throws(Exception::class)
    private fun number(): Number {
        val start = pos
        if (pos < text.length && text[pos] == '-') pos++
        while (pos < text.length) {
            val c = text[pos]
            if ((c in '0'..'9') || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                pos++
            } else {
                break
            }
        }
        val s = text.substring(start, pos)
        if (s.isEmpty() || s == "-") throw Exception("JSON 数字错误 @$start")
        try {
            if (s.contains(".") || s.contains("e") || s.contains("E")) {
                return s.toDouble()
            }
            return s.toLong()
        } catch (e: NumberFormatException) {
            throw Exception("JSON 数字错误：$s")
        }
    }
}
