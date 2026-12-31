package com.jcclash

/**
 * 最小 JSON 解析（手写，不依赖 Android API 与第三方库）。
 *
 * 用处：订阅格式扩展（v2.7.2）——sing-box JSON（顶层 outbounds）与
 * SIP008（ss:// 里包着的 {"servers": [...]}）都要读 JSON；项目
 * 里没有纯 Kotlin 的 JSON 解析器，org.json 在 JVM 单测的 classpath
 * 里不一定有，手写一个只够解析订阅用的子集反而更稳。
 *
 * 支持：对象（→ LinkedHashMap，保序）、数组（→ ArrayList）、
 * 字符串（含 \" \\ \/ \b \f \n \r \t 与 \uXXXX 转义）、
 * 数字（整数 → Long，小数 → Double）、true / false / null。
 * 解析失败抛 Exception（message 直接给调用方当跳过原因）。
 * 不支持：注释、尾逗号、单引号——都不是合法 JSON，照错处理。
 *
 * 纯 Kotlin，可在 JVM 上单测。
 */
class MiniJson private constructor() {

    companion object {
        /** 解析一段 JSON 文本，返回 Map / List / String / Long / Double / Boolean / null。 */
        @JvmStatic
        @Throws(Exception::class)
        fun parse(text: String?): Any? {
            if (text == null) throw Exception("JSON 内容为空")
            val p = Parser(text)
            val v = p.parseValue()
            p.skipWs()
            if (p.pos != text.length) throw Exception("JSON 解析失败：多余内容（位置 " + p.pos + "）")
            return v
        }

        /** 取值是对象就返回它，否则 null（调用方按“不是对象”处理）。 */
        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun asMap(v: Any?): Map<String, Any?>? = v as? Map<String, Any?>

        /** 取值是数组就返回它，否则 null。 */
        @JvmStatic
        @Suppress("UNCHECKED_CAST")
        fun asList(v: Any?): List<Any?>? = v as? List<Any?>

        /** 对象里的字符串字段（不是字符串返回 null）。 */
        @JvmStatic
        fun str(m: Map<String, Any?>?, key: String): String? {
            return m?.get(key) as? String
        }

        /** 对象里的整数字段（Number 或数字字符串都认；认不出返回 null）。 */
        @JvmStatic
        fun intVal(m: Map<String, Any?>?, key: String): Int? {
            return intOf(m?.get(key))
        }

        /** 任意值转 Int（Number 或数字字符串；认不出返回 null）。 */
        @JvmStatic
        fun intOf(v: Any?): Int? {
            return when (v) {
                is Number -> v.toInt()
                is String -> v.trim().toIntOrNull()
                else -> null
            }
        }

        /** 对象里的布尔字段（Boolean 或 "true"/"false" 字符串；认不出返回 null）。 */
        @JvmStatic
        fun boolVal(m: Map<String, Any?>?, key: String): Boolean? {
            return when (val v = m?.get(key)) {
                is Boolean -> v
                is String -> when (v.trim().lowercase()) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
                else -> null
            }
        }
    }

    /** 递归下降解析器（下标指针 + 报错带位置）。 */
    private class Parser(val text: String) {
        var pos = 0

        fun skipWs() {
            while (pos < text.length && text[pos] in " \t\r\n") pos++
        }

        fun parseValue(): Any? {
            skipWs()
            if (pos >= text.length) throw Exception("JSON 解析失败：意外结束")
            return when (val c = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw Exception("JSON 解析失败：位置 $pos 有非法字符 '$c'")
            }
        }

        private fun parseLiteral(word: String, value: Any?): Any? {
            if (!text.startsWith(word, pos)) {
                throw Exception("JSON 解析失败：位置 $pos 应为 $word")
            }
            pos += word.length
            return value
        }

        private fun parseObject(): LinkedHashMap<String, Any?> {
            pos++ // {
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return out
            }
            while (true) {
                skipWs()
                if (pos >= text.length || text[pos] != '"') {
                    throw Exception("JSON 解析失败：位置 $pos 应为对象键")
                }
                val key = parseString()
                skipWs()
                if (pos >= text.length || text[pos] != ':') {
                    throw Exception("JSON 解析失败：位置 $pos 应为冒号")
                }
                pos++
                out[key] = parseValue()
                skipWs()
                if (pos >= text.length) throw Exception("JSON 解析失败：对象未闭合")
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return out
                    }
                    else -> throw Exception("JSON 解析失败：位置 $pos 应为逗号或 }")
                }
            }
        }

        private fun parseArray(): ArrayList<Any?> {
            pos++ // [
            val out = ArrayList<Any?>()
            skipWs()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return out
            }
            while (true) {
                out.add(parseValue())
                skipWs()
                if (pos >= text.length) throw Exception("JSON 解析失败：数组未闭合")
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return out
                    }
                    else -> throw Exception("JSON 解析失败：位置 $pos 应为逗号或 ]")
                }
            }
        }

        private fun parseString(): String {
            pos++ // "
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) break
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) {
                                    throw Exception("JSON 解析失败：\\u 转义不完整")
                                }
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw Exception("JSON 解析失败：\\u$hex 不是十六进制")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw Exception("JSON 解析失败：非法转义 \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw Exception("JSON 解析失败：字符串未闭合")
        }

        private fun parseNumber(): Any {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos] in '0'..'9') pos++
            var isDouble = false
            if (pos < text.length && text[pos] == '.') {
                isDouble = true
                pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isDouble = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            val num = text.substring(start, pos)
            return try {
                if (isDouble) num.toDouble() else num.toLong()
            } catch (e: Exception) {
                throw Exception("JSON 解析失败：数字 $num 非法")
            }
        }
    }
}
