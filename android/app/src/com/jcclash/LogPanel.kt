package com.jcclash

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader

/**
 * 日志面板（v2.3.4 新加⑥）：App 内查看日志。
 *
 * 看 parse.log（订阅解析跳过的节点）与诊断时写的日志：
 * - 可筛选：按关键词 / 级别（INFO/WARN/ERROR）筛；
 * - 可分享：筛完的结果拼成文本走系统分享；
 * - 轮转：复用 PerfKit.shouldRotateLog（超 1MB 或超 7 天就
 *   该轮转，调用方据此把旧日志改名，不在这里删文件）。
 *
 * 日志里不写订阅链接、密码、token（parse.log 本来就不含这些，
 * 面板再过一遍脱敏：含 http 开头链接的行只留域名）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class LogPanel private constructor() {
    companion object {
        /** 面板一次最多显示多少行（多了卡）。 */
        const val MAX_LINES = 200

        /** 分享时最多多少字符。 */
        const val MAX_SHARE_CHARS = 20000

        /** 读日志文件最后 N 行（纯函数，可单测）。 */
        @JvmStatic
        fun tailLines(file: File?, maxLines: Int): List<String> {
            if (file == null || !file.exists()) return emptyList()
            val all = ArrayList<String>()
            try {
                BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) all.add(line!!)
                }
            } catch (ignored: Exception) {
                return emptyList()
            }
            val n = if (maxLines <= 0) MAX_LINES else maxLines
            return if (all.size <= n) all else all.subList(all.size - n, all.size)
        }

        /** 按关键词筛选（忽略大小写；关键词为空返回原列表）。 */
        @JvmStatic
        fun filter(lines: List<String>, keyword: String?): List<String> {
            val q = keyword?.trim() ?: ""
            if (q.isEmpty()) return lines
            return lines.filter { it.contains(q, ignoreCase = true) }
        }

        /** 按级别筛选（行里含 [ERROR]/[WARN]/[INFO] 才算；没标级别的不过滤）。 */
        @JvmStatic
        fun filterLevel(lines: List<String>, level: String?): List<String> {
            val lv = level?.trim()?.uppercase() ?: ""
            if (lv.isEmpty() || lv == "全部") return lines
            val tag = "[$lv]"
            return lines.filter { it.contains(tag) }
        }

        /** 脱敏一行：把 http(s) 链接的路径与参数去掉，只留域名。 */
        @JvmStatic
        fun redactLine(line: String): String {
            return Regex("https?://[^\\s/]+/[^\\s]*").replace(line) { m ->
                val url = m.value
                val slash = url.indexOf("/", 8)
                if (slash < 0) url else url.substring(0, slash) + "/…"
            }
        }

        /** 分享文本（脱敏 + 截断，总长不超过 MAX_SHARE_CHARS）。 */
        @JvmStatic
        fun shareText(lines: List<String>): String {
            val suffix = "…（后面已省略）"
            val sb = StringBuilder()
            for (line in lines) {
                val t = redactLine(line)
                if (sb.length + t.length + 1 > MAX_SHARE_CHARS) {
                    // 给省略标记留位置，总长不许超上限
                    if (sb.length > MAX_SHARE_CHARS - suffix.length) {
                        sb.setLength(MAX_SHARE_CHARS - suffix.length)
                    }
                    sb.append(suffix)
                    break
                }
                sb.append(t).append("\n")
            }
            return sb.toString()
        }
    }
}
