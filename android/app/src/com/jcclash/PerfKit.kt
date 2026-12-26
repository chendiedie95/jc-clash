package com.jcclash

/**
 * 性能优化（v2.3.4，纯逻辑；“又快又顺又省”是这版重点）：
 * - 内存压到 100MB 以内（v2.3.3 约 147MB：界面进程 83MB + 核心子进程 64MB；
 *   地理库按需加载 v2.3.1 已做一部分，继续压：缓存上限、日志节流、测速并发收敛）
 * - 启动再快（界面冷启动 v2.3.3 沙箱实测 277ms 就绪；继续砍启动路径上的重活）
 * - 安装包再瘦（v2.3.3 20,791,788 字节；R8 + .so 压缩已在 build.sh，继续裁）
 * - 省电（后台轮询、测速频率省着点；后台任务合并/降频见 AutoOps）
 * - 后台保活再稳（前台服务 + 电池优化引导）
 * - 节点列表滑动改虚拟列表（NodeAdapter 只绑可见行）
 * - 测速结果缓存（刚测过的别重复测）
 * - 日志自动清理（按大小 / 天数轮转）
 * - 首次启动引导（新用户一步步教）
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class PerfKit private constructor() {

    /** 启动阶段耗时。 */
    class Stage(val name: String, val ms: Long)

    /** 测速结果缓存（TTL 5 分钟）。 */
    class DelayCache {
        private val map = HashMap<String, Pair<Int, Long>>()
        @Synchronized
        fun put(node: String, ms: Int, nowMs: Long) { map[node] = Pair(ms, nowMs) }
        /** 命中返回毫秒数；过期或没测过返回 null。 */
        @Synchronized
        fun get(node: String, nowMs: Long): Int? {
            val v = map[node] ?: return null
            if (nowMs - v.second > DELAY_CACHE_TTL_MS) { map.remove(node); return null }
            return v.first
        }
        @Synchronized
        fun size(): Int = map.size
        @Synchronized
        fun clear() { map.clear() }
    }

    companion object {
        // ---- 内存 ----
        /** v2.3.3 基线：界面 277ms 就绪（Linux 沙箱实测，真机待验）。 */
        const val BASELINE_STARTUP_MS = 277
        /** 启动预算：比基线再快 20%。 */
        const val STARTUP_BUDGET_MS = 220

        /** 内存目标：界面 + 核心子进程合计 100MB 以内。 */
        const val MEMORY_LIMIT_MB = 100
        /** v2.3.3 基线：界面 83MB + 核心 64MB = 147MB（沙箱实测）。 */
        const val BASELINE_UI_MB = 83
        const val BASELINE_CORE_MB = 64
        const val BASELINE_TOTAL_MB = BASELINE_UI_MB + BASELINE_CORE_MB

        @JvmStatic
        fun totalMemoryMb(uiMb: Int, coreMb: Int): Int = uiMb + coreMb

        @JvmStatic
        fun withinBudget(uiMb: Int, coreMb: Int): Boolean {
            return totalMemoryMb(uiMb, coreMb) <= MEMORY_LIMIT_MB
        }

        /** 还要再省多少 MB 才达标。 */
        @JvmStatic
        fun toSaveMb(uiMb: Int, coreMb: Int): Int {
            val over = totalMemoryMb(uiMb, coreMb) - MEMORY_LIMIT_MB
            return if (over > 0) over else 0
        }

        /** 地理库按需加载：规则模式且最近用过才常驻，否则用完就放。 */
        @JvmStatic
        fun geoShouldStayLoaded(modeRule: Boolean, usedInLastHour: Boolean): Boolean {
            return modeRule && usedInLastHour
        }

        /** 缓存上限：节点列表图片/测速缓存合计不超过 8MB。 */
        const val CACHE_CAP_MB = 8

        // ---- 启动 ----
        /** 各阶段耗时求和；超过预算的阶段名列出来。 */
        @JvmStatic
        fun startupTotal(stages: List<Stage>): Long {
            var t = 0L
            for (s in stages) t += s.ms
            return t
        }

        @JvmStatic
        fun slowStages(stages: List<Stage>, budgetMs: Long): List<String> {
            val out = ArrayList<String>()
            for (s in stages) if (s.ms > budgetMs) out.add(s.name)
            return out
        }

        /** 启动时可延后的重活：Geo 校验、订阅自动更新、核心更新检查。 */
        val DEFERRED_AT_STARTUP: List<String> = listOf("Geo 数据库校验", "订阅自动更新", "核心更新检查")

        // ---- 安装包 ----
        const val BASELINE_APK_BYTES = 20791788L

        @JvmStatic
        fun apkSavedBytes(newBytes: Long): Long = BASELINE_APK_BYTES - newBytes

        @JvmStatic
        fun apkSavedPct(newBytes: Long): Double {
            if (BASELINE_APK_BYTES <= 0) return 0.0
            return (BASELINE_APK_BYTES - newBytes).toDouble() * 100.0 / BASELINE_APK_BYTES
        }

        // ---- 后台保活 ----
        /** 前台服务心跳间隔（秒）：保活不断、又不频繁唤醒。 */
        const val KEEPALIVE_HEARTBEAT_SEC = 60

        /** 是否弹电池优化引导：没忽略电池优化、且厂商以杀后台出名时才弹。 */
        @JvmStatic
        fun shouldShowBatteryGuide(batteryOptIgnored: Boolean, aggressiveManufacturer: Boolean): Boolean {
            return !batteryOptIgnored && aggressiveManufacturer
        }

        @JvmStatic
        fun batteryGuideText(): String {
            return "系统可能在后台杀掉代理：请在设置里把 JCGo 的电池优化设为“不优化”，" +
                "并允许后台运行"
        }

        // ---- 虚拟列表 ----
        /** 可见窗口：返回 [first, last]（含 overscan 预取行），只绑这些行。 */
        @JvmStatic
        fun window(total: Int, viewportPx: Int, itemPx: Int, scrollPx: Int, overscan: Int): Pair<Int, Int> {
            if (total <= 0 || itemPx <= 0 || viewportPx <= 0) return Pair(0, -1)
            val first = maxOf(0, scrollPx / itemPx - overscan)
            val last = minOf(total - 1, (scrollPx + viewportPx) / itemPx + overscan)
            return Pair(first, last)
        }

        @JvmStatic
        fun visibleCount(total: Int, viewportPx: Int, itemPx: Int): Int {
            if (total <= 0 || itemPx <= 0) return 0
            return minOf(total, viewportPx / itemPx + 2)
        }

        // ---- 测速结果缓存 ----
        const val DELAY_CACHE_TTL_MS = 5L * 60 * 1000

        // ---- 日志自动清理 ----
        const val LOG_MAX_BYTES = 1024L * 1024
        const val LOG_MAX_DAYS = 7

        /** 该不该轮转日志：超 1MB 或超 7 天就轮转。 */
        @JvmStatic
        fun shouldRotateLog(sizeBytes: Long, ageDays: Int): Boolean {
            return sizeBytes > LOG_MAX_BYTES || ageDays > LOG_MAX_DAYS
        }

        @JvmStatic
        fun rotatedName(base: String, day: String): String {
            return base + "." + day + ".old"
        }

        // ---- 首次启动引导 ----
        val ONBOARD_STEPS: List<String> = listOf(
            "粘贴订阅链接", "选一个节点", "点大开关开启代理", "去“更多”里看看流量和诊断", "完成"
        )

        /** 下一步是第几步（done 是已完成的步数集合，从 0 起）；全做完返回 -1。 */
        @JvmStatic
        fun nextOnboardStep(done: Set<Int>): Int {
            for (i in ONBOARD_STEPS.indices) if (!done.contains(i)) return i
            return -1
        }

        @JvmStatic
        fun onboardDone(done: Set<Int>): Boolean = nextOnboardStep(done) < 0
    }
}
