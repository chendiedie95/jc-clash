package com.jcclash

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * 内置带宽测试（v2.3.4 追加⑥，v2.3.5 改按需下载）：iperf3 客户端 + 服务端，支持 UDP。
 *
 * 获取方式（v2.3.5 起不再随 APK 打包，省约 135KB）：
 * 用户在“更多 → 带宽测试”里点“下载 iperf3”才下载，来源是
 * 上游 davidBar-On/android-iperf3 的 gh-pages 分支
 * （https://raw.githubusercontent.com/davidBar-On/android-iperf3/
 * gh-pages/libs/arm64-v8a/iperf3.22.2），下完先验 SHA256
 * （IPERF3_SHA256），对不上拒绝执行、删掉重下；上游没有给这个
 * 二进制发签名，哈希是唯一的校验手段，下载失败时明确报错、
 * 绝不静默回落到假数据（没服务器时仍可用诊断页的 HTTP 测速）。
 * 客户端：iperf3 -c <服务器> -p <端口> -t 10 -J（TCP 下载加 -R；
 * UDP 加 -u -b 10M），跑完解析 JSON 拿带宽。
 * 服务端：iperf3 -s -p <端口> -1（只接一次测完就退，不常驻占端口），
 * 供别的设备 / 电脑测这台手机的带宽；测完自动停。
 * 限制（实话实说）：
 * - 二进制是 NDK r28c 编译、目标 API 28+：安卓 8（API 26/27）的机器
 *   可能跑不起来，跑不起来时明确报错并回落到 HTTP 测速；
 * - 沙箱是 x86_64，arm64 二进制在沙箱里跑不了，单测只覆盖参数拼装
 *   与 JSON 解析，真实执行等真机验证；
 * - 服务端模式要对方能连到本机（同一 Wi-Fi / 有公网 IP），
 *   移动网络下一般连不上，这是网络条件限制，不是 App 的问题。
 *
 * HTTP 回落：没 iperf3 服务器时，用 HTTP 下载计时估算带宽
 * （computeMbps 是纯函数，可单测；真实下载走 HttpURLConnection）。
 *
 * 纯 Java（ProcessBuilder + JSON 解析），不依赖 Android API，
 * 可在 JVM 上单测（执行部分只在真机上跑）。
 */
class BandwidthTest private constructor() {

    /** 一次带宽测试结果。 */
    class Result(
        /** 下行 Mbps（-1 = 没测到）。 */
        @JvmField val downMbps: Double,
        /** 上行 Mbps（-1 = 没测到）。 */
        @JvmField val upMbps: Double,
        /** UDP 丢包率（0–1；TCP 测试为 -1）。 */
        @JvmField val lostPct: Double,
        /** 抖动（毫秒；TCP 测试为 -1）。 */
        @JvmField val jitterMs: Double,
        /** 原始说明（给界面显示）。 */
        @JvmField val note: String
    ) {
        fun ok(): Boolean = downMbps >= 0 || upMbps >= 0
    }

    companion object {
        /**
         * iperf3 3.22.2 arm64 Android 版的按需下载地址（上游
         * davidBar-On/android-iperf3 的 gh-pages 分支，文件 134,736 字节，
         * SHA256 与 IPERF3_SHA256 一致，已在沙箱里核实过）。
         */
        const val DOWNLOAD_URL =
            "https://raw.githubusercontent.com/davidBar-On/android-iperf3/gh-pages/libs/arm64-v8a/iperf3.22.2"

        /** iperf3 3.22.2 arm64 Android 版 SHA256（下载时核实过）。 */
        const val IPERF3_SHA256 =
            "39ab55267185fb123030b9f836d8e9be60778dbbe6087e79c1952b8333dde36f"

        /** 默认测试时长（秒）。 */
        const val DEFAULT_SECONDS = 10

        /** 默认 iperf3 端口。 */
        const val DEFAULT_PORT = 5201

        /** UDP 默认带宽（iperf3 要求显式给，不给默认 1M 太慢）。 */
        const val DEFAULT_UDP_BANDWIDTH = "10M"

        /** 校验测试目标：返回中文错误，null 表示可用。 */
        @JvmStatic
        fun validateTarget(host: String?, port: Int): String? {
            val h = host?.trim() ?: ""
            if (h.isEmpty()) return "请填 iperf3 服务器地址"
            if (h.contains(" ") || h.contains("/")) return "服务器地址格式不对"
            if (port < 1 || port > 65535) return "端口应在 1–65535 之间"
            return null
        }

        /**
         * 拼客户端命令参数（不含二进制路径，调用方前面拼上）。
         * download=true 时加 -R（服务端向客户端发数据，测下行）；
         * udp=true 时加 -u -b 10M。
         */
        @JvmStatic
        fun clientArgs(
            host: String, port: Int, seconds: Int,
            udp: Boolean, download: Boolean
        ): List<String> {
            val args = ArrayList<String>()
            args.add("-c")
            args.add(host.trim())
            args.add("-p")
            args.add(port.toString())
            args.add("-t")
            args.add(maxOf(1, seconds).toString())
            args.add("-J")
            if (download) args.add("-R")
            if (udp) {
                args.add("-u")
                args.add("-b")
                args.add(DEFAULT_UDP_BANDWIDTH)
            }
            return args
        }

        /** 服务端命令参数（-1：只接一次测完就退，不常驻）。 */
        @JvmStatic
        fun serverArgs(port: Int): List<String> {
            return listOf("-s", "-p", port.toString(), "-1")
        }

        /** 校验 iperf3 文件哈希（安装前验一次）。 */
        @JvmStatic
        fun verifyBinary(file: File?): Boolean {
            if (file == null || !file.exists()) return false
            return try {
                val md = MessageDigest.getInstance("SHA-256")
                FileInputStream(file).use { ins ->
                    val buf = ByteArray(8192)
                    var n: Int
                    while (ins.read(buf).also { n = it } >= 0) md.update(buf, 0, n)
                }
                val hex = md.digest().joinToString("") { "%02x".format(it) }
                hex.equals(IPERF3_SHA256, ignoreCase = true)
            } catch (e: Exception) {
                false
            }
        }

        /**
         * 把下载来的 iperf3 流装到目标文件：先写临时文件、验哈希，
         * 通过才换上去；哈希对不上就删掉临时文件、返回 false，
         * 绝不拿没验过的二进制去执行。
         */
        @JvmStatic
        fun installFromStream(input: java.io.InputStream?, dest: File): Boolean {
            if (input == null) return false
            return try {
                val parent = dest.parentFile
                if (parent != null && !parent.exists()) parent.mkdirs()
                val tmp = File(parent, dest.name + ".tmp")
                java.io.FileOutputStream(tmp).use { out ->
                    input.copyTo(out)
                }
                if (!verifyBinary(tmp)) {
                    tmp.delete()
                    return false
                }
                if (dest.exists() && !dest.delete()) {
                    tmp.delete()
                    return false
                }
                if (!tmp.renameTo(dest)) {
                    tmp.delete()
                    return false
                }
                dest.setExecutable(true)
                verifyBinary(dest)
            } catch (e: Exception) {
                false
            }
        }

        /**
         * 解析 iperf3 -J 的 JSON 输出（最小解析，只取需要的数）：
         * - 下载（-R）：end.sum_received.bits_per_second；
         * - 上传：end.sum_sent.bits_per_second；
         * - UDP：sum 里还有 lost_percent / jitter_ms。
         * direction 是 "down" 或 "up"。解析不到返回全 -1 的结果。
         */
        @JvmStatic
        fun parseJsonResult(json: String?, direction: String): Result {
            if (json.isNullOrBlank()) {
                return Result(-1.0, -1.0, -1.0, -1.0, "iperf3 没有输出结果")
            }
            val sumReceived = Regex("\"sum_received\"\\s*:\\s*\\{([^}]*)}").find(json)
            val sumSent = Regex("\"sum_sent\"\\s*:\\s*\\{([^}]*)}").find(json)
            fun bps(block: String?): Double {
                if (block == null) return -1.0
                val m = Regex("\"bits_per_second\"\\s*:\\s*([0-9.eE+-]+)").find(block)
                    ?: return -1.0
                return (m.groupValues[1].toDoubleOrNull() ?: -1.0) / 1_000_000.0
            }
            fun num(block: String?, key: String): Double {
                if (block == null) return -1.0
                val m = Regex("\"" + key + "\"\\s*:\\s*([0-9.eE+-]+)").find(block)
                    ?: return -1.0
                return m.groupValues[1].toDoubleOrNull() ?: -1.0
            }
            val down = bps(sumReceived?.groupValues?.getOrNull(1))
            val up = bps(sumSent?.groupValues?.getOrNull(1))
            val block = if (direction == "down") sumReceived?.groupValues?.getOrNull(1)
                else sumSent?.groupValues?.getOrNull(1)
            val lost = num(block, "lost_percent")
            val jitter = num(block, "jitter_ms")
            return if (direction == "down") {
                Result(down, -1.0, lost, jitter, "下行 " + fmtMbps(down))
            } else {
                Result(-1.0, up, lost, jitter, "上行 " + fmtMbps(up))
            }
        }

        /** HTTP 回落：字节数 + 毫秒 → Mbps（纯函数，可单测）。 */
        @JvmStatic
        fun computeMbps(bytes: Long, ms: Long): Double {
            if (bytes <= 0 || ms <= 0) return -1.0
            return bytes * 8.0 / (ms / 1000.0) / 1_000_000.0
        }

        @JvmStatic
        fun fmtMbps(mbps: Double): String {
            if (mbps < 0) return "没测到"
            return if (mbps >= 100) "%.0f Mbps".format(mbps)
            else "%.1f Mbps".format(mbps)
        }

        /** 结果显示文本（中文）。 */
        @JvmStatic
        fun displayText(r: Result, udp: Boolean): String {
            if (!r.ok()) return "带宽没测到：" + r.note
            val sb = StringBuilder()
            if (r.downMbps >= 0) sb.append("下行 ").append(fmtMbps(r.downMbps))
            if (r.upMbps >= 0) {
                if (sb.isNotEmpty()) sb.append(" · ")
                sb.append("上行 ").append(fmtMbps(r.upMbps))
            }
            if (udp && r.lostPct >= 0) {
                sb.append(" · 丢包 ").append("%.1f%%".format(r.lostPct))
                if (r.jitterMs >= 0) sb.append(" · 抖动 ").append("%.1fms".format(r.jitterMs))
            }
            return sb.toString()
        }
    }
}
