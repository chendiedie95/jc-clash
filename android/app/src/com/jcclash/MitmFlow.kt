package com.jcclash

import java.util.ArrayDeque

/**
 * MitM Flows（v3.0：抓包查看，只看不改）。
 *
 * 一条 Flow 只记元数据：方法、域名、路径、状态码、大小、耗时、
 * 类型、命中的改写规则。绝不记 URL 查询串、请求体、响应体；
 * HTTPS 只在 TLS 终结后才看得到内层请求（仍只记元数据，不存内容）；
 * 透传的 CONNECT 只记域名与字节数。
 * 只存本机内存（环形缓冲，最多 200 条），不落盘、不上传；关掉
 * MitM 即停，进程退出即丢。
 *
 * 纯 Kotlin，不依赖 Android API，可进 JVM 单测。
 */
object MitmFlowKind {
    const val HTTP = "http" // 明文 HTTP
    const val HTTPS = "https" // TLS 终结后看到的 HTTPS 内层请求
    const val SSE = "sse" // text/event-stream
    const val WEBSOCKET = "websocket" // 101 升级
    const val TUNNEL = "tunnel" // 非 MITM 域名的 CONNECT 透传（只记元数据）
}

data class MitmFlowRecord(
    var id: Long = 0,
    var startedAtMs: Long = System.currentTimeMillis(),
    var method: String = "",
    var host: String = "",
    /** 不含查询串的路径；透传时为空。 */
    var path: String = "",
    var scheme: String = "http", // http / https / tunnel
    /** 响应状态码；透传/失败时为 0。 */
    var status: Int = 0,
    var reqBytes: Long = 0,
    var respBytes: Long = 0,
    var durationMs: Long = 0,
    var kind: String = MitmFlowKind.HTTP,
    /** 是否经过 TLS 终结。 */
    var intercepted: Boolean = false,
    /** 命中的改写规则（标签，只标记、不执行改写是 v3.0 的“只看”）。 */
    var rules: List<String> = emptyList(),
    /** 失败原因（空表示成功）。 */
    var error: String = ""
)

/** 环形缓冲：新记录进来、满了丢最旧的。线程安全。 */
class MitmFlowStore(private val maxSize: Int = MAX_FLOWS) {
    companion object {
        const val MAX_FLOWS = 200
    }

    private val lock = Any()
    private val flows = ArrayDeque<MitmFlowRecord>()
    private var nextId: Long = 0

    /** 加入一条记录，返回同一条记录（调用方可再补字段）。 */
    fun add(f: MitmFlowRecord): MitmFlowRecord {
        synchronized(lock) {
            nextId++
            f.id = nextId
            if (f.startedAtMs == 0L) f.startedAtMs = System.currentTimeMillis()
            flows.addLast(f)
            while (flows.size > maxSize) flows.removeFirst()
            return f
        }
    }

    /** 在原记录上补字段（透传结束时补字节/耗时用）。 */
    fun touch(f: MitmFlowRecord, fn: (MitmFlowRecord) -> Unit) {
        synchronized(lock) {
            if (flows.contains(f)) fn(f)
        }
    }

    /** 当前全部记录的拷贝（新的在后）。 */
    fun snapshot(): List<MitmFlowRecord> {
        synchronized(lock) {
            return flows.map { it.copy(rules = it.rules.toList()) }
        }
    }

    fun clear() {
        synchronized(lock) { flows.clear() }
    }

    fun size(): Int {
        synchronized(lock) { return flows.size }
    }
}

/** 去掉 URL 里的查询串与 fragment，只留 scheme://host/path。 */
fun mitmStripQuery(rawUrl: String): String {
    return try {
        val u = java.net.URL(rawUrl)
        val sb = StringBuilder()
        sb.append(u.protocol).append("://").append(u.host)
        if (u.port != -1) sb.append(":").append(u.port)
        sb.append(if (u.path.isNullOrEmpty()) "/" else u.path)
        sb.toString()
    } catch (_: Exception) {
        val i = rawUrl.indexOfAny(charArrayOf('?', '#'))
        if (i >= 0) rawUrl.substring(0, i) else rawUrl
    }
}

/** 取 URL 里不含查询串的路径部分（Flows 列表显示用）。 */
fun mitmPathOf(rawUrl: String): String {
    return try {
        val u = java.net.URL(rawUrl)
        if (u.path.isNullOrEmpty()) "/" else u.path
    } catch (_: Exception) {
        val i = rawUrl.indexOfAny(charArrayOf('?', '#'))
        val p = if (i >= 0) rawUrl.substring(0, i) else rawUrl
        // 绝对 URL 失败时，去掉 scheme://host 前缀再取路径。
        val schemeEnd = p.indexOf("://")
        if (schemeEnd >= 0) {
            val slash = p.indexOf('/', schemeEnd + 3)
            if (slash >= 0) p.substring(slash) else "/"
        } else {
            p
        }
    }
}

/**
 * 按请求/响应头判断流量类型：
 * Upgrade: websocket + 101 → websocket；响应 text/event-stream → sse；
 * 其余按 scheme 分 http / https。
 */
fun mitmDetectKind(scheme: String, reqUpgrade: String?, respStatus: Int, respContentType: String?): String {
    if (reqUpgrade != null && reqUpgrade.trim().equals("websocket", ignoreCase = true) && respStatus == 101) {
        return MitmFlowKind.WEBSOCKET
    }
    var ct = (respContentType ?: "").lowercase().trim()
    val semi = ct.indexOf(';')
    if (semi >= 0) ct = ct.substring(0, semi).trim()
    if (ct == "text/event-stream") return MitmFlowKind.SSE
    return if (scheme == "https") MitmFlowKind.HTTPS else MitmFlowKind.HTTP
}
