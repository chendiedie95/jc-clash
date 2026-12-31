package com.jcclash

import java.io.File

/**
 * v2.7.2 性能基线 / 回归测试（JVM 单测，只断言正确性，耗时只打印）。
 *
 * 用法：先跑一遍记下“改前”数字，改完再跑一遍对照。耗时不断言
 * （沙箱机器负载会抖），只断言优化前后的结果一致：
 * 缓存的地区识别、map 查表、批量可用率算出来的值必须和原来
 * 逐个算的一样。
 *
 * 覆盖的四处热点（v2.7.1 已做过的批量 availabilityMap、
 * 后台解析订阅不在这里重复测）：
 * 1. RegionUtil.detect：每秒轮询的 updateServerCard 与每次订阅
 *    加载的 nodeSubtitle 都要调；原来每次都是 32 个地区线性扫。
 * 2. 服务器卡片查表：updateServerCard 原来每秒对全部节点
 *    firstOrNull 线性扫两遍（proxies + allNodeItems）。
 * 3. 测速收尾：原来主线程逐节点调 availability()，每调一次就
 *    全文件重读一遍（N 个节点 = N 次读盘）。
 * 4. SubParser.parse：200 节点订阅的解析耗时基线（D 格式扩展
 *    不能让 YAML 主路径变慢）。
 */
object PerfBench272Test {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        benchDetect()
        benchServerCardLookup()
        benchAvailability()
        benchRecordAll()
        benchSubParser()
        println("TOTAL PASSED: $passed")
    }

    /** 200 个不同节点名 × 200 遍 = 4 万次地区识别。 */
    private fun benchDetect() {
        val names = ArrayList<String>()
        val regions = arrayOf("香港", "日本", "美国", "新加坡", "英国", "德国", "法国", "韩国")
        for (i in 0 until 200) {
            names.add(regions[i % regions.size] + "-节点-" + i + "号")
        }
        // 正确性：缓存前后结果一致（先记下第一遍的结果）。
        val first = names.map { RegionUtil.detect(it)?.code }
        val t0 = System.nanoTime()
        for (r in 0 until 200) {
            for (n in names) RegionUtil.detect(n)
        }
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        val second = names.map { RegionUtil.detect(it)?.code }
        check(first == second, "地区识别：多次调用结果一致")
        check(RegionUtil.flagFor("香港-节点-1号") == "🇭🇰", "地区识别：香港国旗")
        check(RegionUtil.flagFor("认不出来的名字-xyz") == "", "地区识别：认不出返回空")
        println("BENCH detect 200名 x 200遍 = ${"%.1f".format(ms)} ms")
    }

    /** 200 节点：线性扫 vs map 查表，各 2 万次。 */
    private fun benchServerCardLookup() {
        val proxies = ArrayList<Map<String, Any?>>()
        for (i in 0 until 200) {
            val p = LinkedHashMap<String, Any?>()
            p["name"] = "节点-$i"
            p["type"] = "vless"
            p["server"] = "203.0.113." + (i % 250 + 1)
            p["port"] = 443
            p["uuid"] = "11111111-2222-3333-4444-555555555555"
            proxies.add(p)
        }
        val byName = proxies.associateBy { it["name"].toString() }
        val target = "节点-199"
        val tScan = System.nanoTime()
        var foundScan: Map<String, Any?>? = null
        for (i in 0 until 20000) {
            foundScan = proxies.firstOrNull { it["name"]?.toString() == target }
        }
        val msScan = (System.nanoTime() - tScan) / 1_000_000.0
        val tMap = System.nanoTime()
        var foundMap: Map<String, Any?>? = null
        for (i in 0 until 20000) {
            foundMap = byName[target]
        }
        val msMap = (System.nanoTime() - tMap) / 1_000_000.0
        check(foundScan === foundMap, "查表：map 与线性扫找到同一节点")
        println("BENCH 查表 2万次：线性扫 ${"%.1f".format(msScan)} ms，map ${"%.1f".format(msMap)} ms")
    }

    /** 100 节点 × 7 天记录：逐个 availability() vs 一次 availabilityMap。 */
    private fun benchAvailability() {
        val dir = File.createTempFile("perf272", "")
        dir.delete()
        dir.mkdir()
        val now = System.currentTimeMillis()
        val dayMs = 24 * 3600 * 1000L
        // 100 个节点、每天各一笔（奇数天通、偶数天不通 → 可用率约 57%）。
        for (d in 0 until 7) {
            for (i in 0 until 100) {
                NodeStability.record(dir, "节点-$i", (d % 2 == 0), now - d * dayMs)
            }
        }
        val tOne = System.nanoTime()
        val perNode = HashMap<String, Int?>()
        for (i in 0 until 100) {
            perNode["节点-$i"] = NodeStability.availability(dir, "节点-$i", now)
        }
        val msOne = (System.nanoTime() - tOne) / 1_000_000.0
        val tBatch = System.nanoTime()
        val batch = NodeStability.availabilityMap(dir, now)
        val msBatch = (System.nanoTime() - tBatch) / 1_000_000.0
        for (i in 0 until 100) {
            check(perNode["节点-$i"] == batch["节点-$i"], "可用率：逐个与批量一致（节点-$i）")
        }
        check(batch["节点-0"] == 57, "可用率：节点-0 应为 57%（4 通 / 7 笔）")
        println("BENCH 可用率 100节点：逐个 ${"%.1f".format(msOne)} ms，批量一次 ${"%.1f".format(msBatch)} ms")
    }

    /**
     * 测速收尾写盘：100 节点逐个 record()（每节点两次全文件重写）
     * vs 一次 recordAll()。写完后文件内容必须一致（逐行比对）。
     */
    private fun benchRecordAll() {
        val now = System.currentTimeMillis()
        val results = ArrayList<Pair<String, Boolean>>()
        val archive = ArrayList<Pair<String, Int>>()
        for (i in 0 until 100) {
            results.add("节点-$i" to (i % 3 != 0))
            archive.add("节点-$i" to (50 + i))
        }
        // 逐个：先在空目录各写 100 次。
        val dirOne = File.createTempFile("perf272-one", "")
        dirOne.delete()
        dirOne.mkdir()
        val tOne = System.nanoTime()
        for ((n, ok) in results) NodeStability.record(dirOne, n, ok, now)
        for ((n, ms) in archive) DelayArchive.record(dirOne, n, ms, now)
        val msOne = (System.nanoTime() - tOne) / 1_000_000.0
        // 批量：同一批数据一次写完。
        val dirAll = File.createTempFile("perf272-all", "")
        dirAll.delete()
        dirAll.mkdir()
        val tAll = System.nanoTime()
        NodeStability.recordAll(dirAll, results, now)
        DelayArchive.recordAll(dirAll, archive, now)
        val msAll = (System.nanoTime() - tAll) / 1_000_000.0
        val stabOne = File(dirOne, NodeStability.FILE).readText()
        val stabAll = File(dirAll, NodeStability.FILE).readText()
        check(stabOne == stabAll, "批量记录：稳定性文件内容与逐个写一致")
        val archOne = File(dirOne, DelayArchive.FILE).readText()
        val archAll = File(dirAll, DelayArchive.FILE).readText()
        check(archOne == archAll, "批量记录：延迟存档内容与逐个写一致")
        check(NodeStability.availabilityMap(dirAll, now)["节点-1"] == 100,
            "批量记录：写完可用率 100%（节点-1 当批全通）")
        check(NodeStability.availabilityMap(dirAll, now)["节点-0"] == 0,
            "批量记录：节点-0 当批不通可用率 0%")
        check(DelayArchive.cached(dirAll, "节点-0", now) == 50,
            "批量记录：延迟存档能查到当批结果")
        println("BENCH 测速收尾写盘 100节点：逐个 ${"%.1f".format(msOne)} ms，批量 ${"%.1f".format(msAll)} ms")
    }

    /** 200 节点 Clash YAML 解析 × 20 遍的平均耗时。 */
    private fun benchSubParser() {
        val sb = StringBuilder("proxies:\n")
        for (i in 0 until 200) {
            sb.append("  - name: \"节点-$i\"\n")
                .append("    type: vless\n")
                .append("    server: 203.0.113." + (i % 250 + 1) + "\n")
                .append("    port: 443\n")
                .append("    uuid: 11111111-2222-3333-4444-555555555555\n")
        }
        val yaml = sb.toString()
        val first = SubParser.parse(yaml)
        check(first.proxies.size == 200, "解析基线：200 节点全解析出来")
        check(SubParser.names(first.proxies)[199] == "节点-199", "解析基线：顺序不变")
        val t0 = System.nanoTime()
        for (i in 0 until 20) SubParser.parse(yaml)
        val avgMs = (System.nanoTime() - t0) / 20_000_000.0
        println("BENCH SubParser 200节点 YAML 平均 ${"%.1f".format(avgMs)} ms/次")
    }
}
