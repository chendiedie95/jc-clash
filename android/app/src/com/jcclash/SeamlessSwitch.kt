package com.jcclash

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * 切换节点不断流（v2.3.4 追加⑧）。
 *
 * 原理：mihomo 核心的外部控制接口支持不重启切换——
 * PUT http://127.0.0.1:9090/proxies/PROXY {"name": "新节点"}，
 * 只改 PROXY 组的当前选择，核心不重启、已建立的连接不断、
 * 新连接走新节点。以前是改 selected_node 后整个重启核心
 * （停 800ms 再起），正在传的连接全断。
 *
 * 失败就回落到老办法（重启核心），不断流只是优先尝试；
 * “自动选择”也能这样切（name 传“自动选择”即可）。
 *
 * 请求拼装与结果判定是纯函数，可在 JVM 上单测；真正发请求
 * 在 MainActivity 的后台线程里做（控制器只监听本机回环）。
 */
class SeamlessSwitch private constructor() {
    companion object {
        /** 控制器上 PROXY 组接口。 */
        @JvmStatic
        fun switchUrl(port: Int): String {
            return "http://127.0.0.1:" + port + "/proxies/" +
                ConfigGen.GROUP_NAME
        }

        /** 切换请求体：{"name": "节点名"}。 */
        @JvmStatic
        fun switchBody(node: String?): String {
            return "{\"name\":" + ConfigGen.jsonQuote(node) + "}"
        }

        /** 响应判定：204 / 200 都算切成功；其他算失败。 */
        @JvmStatic
        fun isSuccess(httpCode: Int): Boolean {
            return httpCode == 200 || httpCode == 204
        }

        /**
         * 真正发一次切换请求（阻塞调用，只能在后台线程里用）。
         * 成功返回 true；控制器不通、超时、非 200/204 都返回 false
         * （调用方回落到重启核心）。
         */
        @JvmStatic
        fun trySwitch(node: String?, port: Int, timeoutMs: Int): Boolean {
            if (node.isNullOrBlank()) return false
            var conn: HttpURLConnection? = null
            try {
                val url = URL(switchUrl(port))
                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "PUT"
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                val body = switchBody(node).toByteArray(StandardCharsets.UTF_8)
                conn.setRequestProperty("Content-Length", body.size.toString())
                conn.outputStream.use { os: OutputStream -> os.write(body) }
                val code = conn.responseCode
                // 读掉响应体再关，避免连接复用问题
                try {
                    BufferedReader(
                        InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)
                    ).use { it.readText() }
                } catch (ignored: Exception) {
                }
                return isSuccess(code)
            } catch (ignored: Exception) {
                return false
            } finally {
                conn?.disconnect()
            }
        }

        @JvmStatic
        fun trySwitch(node: String?): Boolean {
            return trySwitch(node, ConfigGen.CONTROLLER_PORT, 3000)
        }
    }
}
