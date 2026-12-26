package com.jcclash

/**
 * 匿名使用统计单测（第 2.6 步，opt-in）。
 * 纯 JVM，不依赖 Android API；device_id 与上报体一律用占位值，不含真实节点信息。
 */
object UsageStatsTest {

    private var checks = 0

    private fun check(cond: Boolean, label: String) {
        checks++
        if (!cond) throw AssertionError("UsageStatsTest 失败：" + label)
    }

    /** 内存版 Store（代替 SharedPreferences）。 */
    private class MemoryStore : UsageStats.Store {
        val map = HashMap<String, Any?>()
        override fun getBoolean(key: String, def: Boolean): Boolean =
            map[key] as? Boolean ?: def

        override fun getString(key: String, def: String?): String? =
            map[key] as? String ?: def

        override fun putBoolean(key: String, value: Boolean) {
            map[key] = value
        }

        override fun putString(key: String, value: String) {
            map[key] = value
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        runAll()
        println("UsageStatsTest OK（$checks 项）")
    }

    private fun runAll() {
        val fixedId = "11111111-2222-3333-4444-555555555555"

        // ---- 默认关闭：不发任何请求 ----
        run {
            val store = MemoryStore()
            var calls = 0
            val out = UsageStats.maybeReport(
                store, "2.4.0", "mihomo", "vless",
                today = "2026-12-26", nowSec = 1798216800L,
                post = { _, _ -> calls++; 200 }
            )
            check(out == UsageStats.Outcome.DISABLED, "默认关闭时应返回 DISABLED")
            check(calls == 0, "默认关闭时不应发任何请求")
        }

        // ---- 打开开关：只发约定的 5 个字段 ----
        run {
            val store = MemoryStore()
            store.putBoolean(UsageStats.PREF_ENABLED, true)
            store.putString(UsageStats.PREF_DEVICE_ID, fixedId)
            val bodies = ArrayList<String>()
            val out = UsageStats.maybeReport(
                store, "2.4.0", "jc-core", "hy2",
                today = "2026-12-26", nowSec = 1798216800L,
                post = { _, body -> bodies.add(body); 200 }
            )
            check(out == UsageStats.Outcome.REPORTED, "打开开关后应上报成功")
            check(bodies.size == 1, "打开开关后应只发一次")
            val body = bodies[0]
            check(body.contains("\"app_version\":\"2.4.0\""), "上报体应含 app_version")
            check(body.contains("\"core\":\"jc-core\""), "上报体应含 core")
            check(body.contains("\"protocol\":\"hy2\""), "上报体应含 protocol")
            check(body.contains("\"device_id\":\"$fixedId\""), "上报体应含 device_id")
            check(body.contains("\"ts\":1798216800"), "上报体应含 ts")
            check(!body.contains("node"), "上报体不应含节点字段")
            check(!body.contains("server"), "上报体不应含服务器地址")
            check(!body.contains("sub"), "上报体不应含订阅内容")
            check(!body.contains("http"), "上报体不应含浏览内容")
            // 只含约定的 5 个键：数冒号分隔的顶层字段名
            val keys = "\"app_version\"|\"core\"|\"protocol\"|\"device_id\"|\"ts\""
                .toRegex().findAll(body).count()
            check(keys == 5, "上报体应恰好 5 个字段")
            check(
                store.getString(UsageStats.PREF_LAST_REPORT_DATE, null) == "2026-12-26",
                "上报成功后应记下当天日期"
            )
        }

        // ---- 同一天第二次：不再发 ----
        run {
            val store = MemoryStore()
            store.putBoolean(UsageStats.PREF_ENABLED, true)
            store.putString(UsageStats.PREF_DEVICE_ID, fixedId)
            store.putString(UsageStats.PREF_LAST_REPORT_DATE, "2026-12-26")
            var calls = 0
            val out = UsageStats.maybeReport(
                store, "2.4.0", "mihomo", "vless",
                today = "2026-12-26", nowSec = 1798216800L,
                post = { _, _ -> calls++; 200 }
            )
            check(out == UsageStats.Outcome.ALREADY_REPORTED, "同一天第二次应返回 ALREADY_REPORTED")
            check(calls == 0, "同一天第二次不应再发请求")
        }

        // ---- 第二天：再发一次 ----
        run {
            val store = MemoryStore()
            store.putBoolean(UsageStats.PREF_ENABLED, true)
            store.putString(UsageStats.PREF_DEVICE_ID, fixedId)
            store.putString(UsageStats.PREF_LAST_REPORT_DATE, "2026-12-26")
            var calls = 0
            val out = UsageStats.maybeReport(
                store, "2.4.0", "mihomo", "vless",
                today = "2026-12-27", nowSec = 1798303200L,
                post = { _, _ -> calls++; 200 }
            )
            check(out == UsageStats.Outcome.REPORTED, "第二天应再次上报")
            check(calls == 1, "第二天应只发一次")
        }

        // ---- 服务端 500：失败，不记日期，下次再试 ----
        run {
            val store = MemoryStore()
            store.putBoolean(UsageStats.PREF_ENABLED, true)
            store.putString(UsageStats.PREF_DEVICE_ID, fixedId)
            var calls = 0
            val out = UsageStats.maybeReport(
                store, "2.4.0", "mihomo", "vless",
                today = "2026-12-26", nowSec = 1798216800L,
                post = { _, _ -> calls++; 500 }
            )
            check(out == UsageStats.Outcome.FAILED, "服务端 500 应返回 FAILED")
            check(
                store.getString(UsageStats.PREF_LAST_REPORT_DATE, null) == null,
                "上报失败不应记日期"
            )
            val out2 = UsageStats.maybeReport(
                store, "2.4.0", "mihomo", "vless",
                today = "2026-12-26", nowSec = 1798216800L,
                post = { _, _ -> calls++; 200 }
            )
            check(out2 == UsageStats.Outcome.REPORTED, "失败后重试应能成功")
            check(calls == 2, "失败后重试应再发一次")
        }

        // ---- 网络异常：失败，不抛 ----
        run {
            val store = MemoryStore()
            store.putBoolean(UsageStats.PREF_ENABLED, true)
            val out = UsageStats.maybeReport(
                store, "2.4.0", "mihomo", "vless",
                today = "2026-12-26", nowSec = 1798216800L,
                post = { _, _ -> throw java.io.IOException("no network") }
            )
            check(out == UsageStats.Outcome.FAILED, "网络异常应返回 FAILED 而不是抛异常")
        }

        // ---- device_id：首次生成后稳定不变 ----
        run {
            val store = MemoryStore()
            val id1 = UsageStats.deviceId(store)
            val id2 = UsageStats.deviceId(store)
            check(id1.isNotEmpty(), "device_id 不应为空")
            check(id1 == id2, "device_id 生成后应稳定不变")
            check(id1.length == 36 && id1[8] == '-' && id1[13] == '-', "device_id 应是 UUID 形态")
        }

        // ---- 协议归一化 ----
        check(UsageStats.normalizeProtocol("VLESS") == "vless", "VLESS 应归一化为 vless")
        check(UsageStats.normalizeProtocol("hysteria2") == "hy2", "hysteria2 应归一化为 hy2")
        check(UsageStats.normalizeProtocol("hy2") == "hy2", "hy2 应保持 hy2")
        check(UsageStats.normalizeProtocol("shadowsocks") == "ss", "shadowsocks 应归一化为 ss")
        check(UsageStats.normalizeProtocol("vmess") == "vmess", "vmess 应保持 vmess")
        check(UsageStats.normalizeProtocol("trojan") == "trojan", "trojan 应保持 trojan")
        check(UsageStats.normalizeProtocol("tuic") == "tuic", "tuic 应保持 tuic")
        check(UsageStats.normalizeProtocol("wireguard") == "other", "未知协议应归为 other")
        check(UsageStats.normalizeProtocol(null) == "none", "没选节点应为 none")
        check(UsageStats.normalizeProtocol("") == "none", "空协议应为 none")

        // ---- buildPayload 形态 ----
        val payload = UsageStats.buildPayload("2.4.0", "jc-core", "hy2", fixedId, 1798216800L)
        check(
            payload == "{\"app_version\":\"2.4.0\",\"core\":\"jc-core\",\"protocol\":\"hy2\"," +
                "\"device_id\":\"$fixedId\",\"ts\":1798216800}",
            "buildPayload 应拼出约定的 JSON 形态"
        )
    }
}
