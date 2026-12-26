package com.jcclash

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader

/**
 * 把内存数字公开写出来（v2.3.4 新加③，Mistgate 式）。
 *
 * 性能优化拿实测数字说话：App 内（诊断页 / 关于页）展示
 * 实测内存数字——App 自身进程 + 核心进程各用多少、离 100MB
 * 预算还差多少，不只写“已优化”这种空话。
 *
 * 读数来源：/proc/self/status 的 VmRSS（App 自身，纯文件读取，
 * JVM 上也能测——测试用假文件）；核心进程的 RSS 由调用方
 * 从 /proc/<pid>/status 读（mihomo 是 Go 子进程，pid 由
 * Clash 侧给，读不到就写“未知”，不编数字）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class MemStats private constructor() {

    /** 一次内存读数。 */
    class Reading(
        /** App 自身 RSS（MB；-1 = 读不到）。 */
        @JvmField val appMb: Int,
        /** 核心 RSS（MB；-1 = 读不到）。 */
        @JvmField val coreMb: Int
    ) {
        fun totalMb(): Int {
            if (appMb < 0 || coreMb < 0) return -1
            return appMb + coreMb
        }

        fun withinBudget(): Boolean {
            val t = totalMb()
            return t >= 0 && t <= PerfKit.MEMORY_LIMIT_MB
        }
    }

    companion object {
        /** 从 /proc/<pid>/status 文本里取 VmRSS（kB → MB）。 */
        @JvmStatic
        fun parseVmRssMb(statusText: String?): Int {
            if (statusText.isNullOrBlank()) return -1
            for (line in statusText.lines()) {
                val t = line.trim()
                if (!t.startsWith("VmRSS:")) continue
                val parts = t.substringAfter(":").trim().split(Regex("\\s+"))
                if (parts.isEmpty()) return -1
                val kb = parts[0].toLongOrNull() ?: return -1
                return (kb / 1024).toInt()
            }
            return -1
        }

        /** 读 /proc/self/status 的 VmRSS（App 自身）。 */
        @JvmStatic
        fun readSelfMb(): Int {
            return try {
                BufferedReader(
                    InputStreamReader(FileInputStream("/proc/self/status"), Charsets.UTF_8)
                ).use { br ->
                    parseVmRssMb(br.readText())
                }
            } catch (e: Exception) {
                -1
            }
        }

        /** 读指定 pid 的 VmRSS（核心进程用）。 */
        @JvmStatic
        fun readPidMb(pid: Int): Int {
            if (pid <= 0) return -1
            return try {
                val f = File("/proc/$pid/status")
                if (!f.exists()) return -1
                BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)).use { br ->
                    parseVmRssMb(br.readText())
                }
            } catch (e: Exception) {
                -1
            }
        }

        /** 内存数字显示文本（中文，诊断页 / 关于页直接用）。 */
        @JvmStatic
        fun displayText(r: Reading): String {
            val sb = StringBuilder()
            sb.append("App 自身：")
            sb.append(if (r.appMb < 0) "未知" else r.appMb.toString() + " MB")
            sb.append(" · 核心：")
            sb.append(if (r.coreMb < 0) "未知" else r.coreMb.toString() + " MB")
            val total = r.totalMb()
            if (total >= 0) {
                sb.append(" · 合计 ").append(total).append(" MB")
                sb.append("（预算 ").append(PerfKit.MEMORY_LIMIT_MB).append(" MB，")
                if (r.withinBudget()) sb.append("达标")
                else sb.append("超了 ").append(total - PerfKit.MEMORY_LIMIT_MB).append(" MB")
                sb.append("）")
            }
            return sb.toString()
        }
    }
}
