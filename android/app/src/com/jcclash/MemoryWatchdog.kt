package com.jcclash

/**
 * 内存看门狗（v2.3.7，第 6 项；照 FlClash 的 memoryWatchdog /
 * memoryLimit / memorySafetyMargin 思路）。
 *
 * FlClash 的核心自己盯 RSS、超限处理。JCGo 的核心是 mihomo
 * （Go 进程），App 侧看不到核心内部，只能从 /proc 读两个进程
 * 的 RSS：App 自身（/proc/self/status）+ 核心进程
 * （/proc/<pid>/status，pid 由 Clash 侧给，读不到写“未知”），
 * 读数口子复用 MemStats。
 *
 * 阈值：预算沿用 PerfKit.MEMORY_LIMIT_MB（100MB，App + 核心
 * 合计）；软限 = 预算，硬限 = 预算 + 50MB（安全余量，
 * 对应 FlClash 的 memorySafetyMargin）。
 *
 * 超限处理（三档，绝不能静默断用户流量）：
 * - OK：没超，什么都不做；
 * - WARN（合计超 100MB、未超 150MB）：记日志 + 通知用户
 *   （诊断页/通知栏写清两边各用了多少），不碰流量；
 * - CRITICAL（合计超 150MB）：记日志 + 通知用户 + 安全的
 *   降内存动作——只做不影响流量的事：清测速结果内存缓存、
 *   清连接记录的内存快照、提示系统回收（System.gc 只是建议）。
 *   绝不做的事：不停核心、不停 TUN、不断开用户正在用的连接、
 *   不杀进程、不静默丢规则。
 * 读不到某一边（-1）时不误判：只有两边都读到了才按合计判；
 * 只读到一边时按那一边单独超预算才告警。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 通知与“降内存动作”的真正执行在调用方（MainActivity 里
 * 按 Action 做），这里只做判定 + 给文案。
 */
class MemoryWatchdog private constructor() {

    /** 判定结果。 */
    enum class Action {
        /** 没超，什么都不做。 */
        OK,
        /** 超预算：记日志 + 通知用户，不碰流量。 */
        WARN,
        /** 严重超限：记日志 + 通知用户 + 安全的降内存动作。 */
        CRITICAL
    }

    /** 一次检查的完整结论（调用方按这个记日志/发通知/做降内存）。 */
    class Verdict(
        /** 判定。 */
        @JvmField val action: Action,
        /** App 自身 RSS（MB；-1 = 读不到）。 */
        @JvmField val appMb: Int,
        /** 核心 RSS（MB；-1 = 读不到）。 */
        @JvmField val coreMb: Int,
        /** 合计（MB；有一边读不到为 -1）。 */
        @JvmField val totalMb: Int,
        /** 给用户看的一句话（中文；界面/通知直接用）。 */
        @JvmField val message: String
    )

    companion object {
        /** 预算：App + 核心合计不超过这个数（MB，沿用 PerfKit）。 */
        const val LIMIT_MB = PerfKit.MEMORY_LIMIT_MB

        /** 安全余量：合计超预算这么多才进 CRITICAL（MB）。 */
        const val SAFETY_MARGIN_MB = 50

        /** CRITICAL 的线：预算 + 余量。 */
        const val CRITICAL_MB = LIMIT_MB + SAFETY_MARGIN_MB

        /** 单边读不到时，单独超这条线也告警（MB）。 */
        const val SINGLE_SIDE_WARN_MB = 200

        /**
         * 按两边读数判定（纯函数，可单测）。
         * - 两边都读到了：合计 <= 100 → OK；<= 150 → WARN；> 150 → CRITICAL；
         * - 只读到一边：那一边 <= 200 → OK，> 200 → WARN（不进 CRITICAL，
         *   因为另一边未知，不能断定真的超了很多）；
         * - 两边都读不到：OK（不误报，调用方下次再查）。
         */
        @JvmStatic
        fun evaluate(appMb: Int, coreMb: Int): Verdict {
            val total = if (appMb >= 0 && coreMb >= 0) appMb + coreMb else -1
            if (total >= 0) {
                return when {
                    total <= LIMIT_MB -> Verdict(
                        Action.OK, appMb, coreMb, total,
                        "内存正常：App ${appMb}MB + 核心 ${coreMb}MB = ${total}MB（预算 ${LIMIT_MB}MB）"
                    )
                    total <= CRITICAL_MB -> Verdict(
                        Action.WARN, appMb, coreMb, total,
                        "内存超预算：App ${appMb}MB + 核心 ${coreMb}MB = ${total}MB，" +
                            "已超预算 ${total - LIMIT_MB}MB；流量不受影响，可稍后在诊断页查看"
                    )
                    else -> Verdict(
                        Action.CRITICAL, appMb, coreMb, total,
                        "内存严重超限：App ${appMb}MB + 核心 ${coreMb}MB = ${total}MB，" +
                            "已超预算 ${total - LIMIT_MB}MB；正在清理缓存降内存，" +
                            "代理不断流，如持续超限请重启代理"
                    )
                }
            }
            val known = if (appMb >= 0) appMb else coreMb
            if (known < 0) {
                return Verdict(Action.OK, appMb, coreMb, -1, "内存读不到，跳过本次检查")
            }
            val who = if (appMb >= 0) "App 自身" else "核心"
            return if (known <= SINGLE_SIDE_WARN_MB) {
                Verdict(
                    Action.OK, appMb, coreMb, -1,
                    "内存正常：$who ${known}MB（另一边读不到）"
                )
            } else {
                Verdict(
                    Action.WARN, appMb, coreMb, -1,
                    "内存偏高：$who ${known}MB（另一边读不到）；流量不受影响"
                )
            }
        }

        /** 读一次真实读数并判定（阻塞读 /proc，只能在后台线程里用）。 */
        @JvmStatic
        fun check(corePid: Int): Verdict {
            val app = MemStats.readSelfMb()
            val core = MemStats.readPidMb(corePid)
            return evaluate(app, core)
        }

        /**
         * CRITICAL 时可做的安全降内存动作清单（只列动作名，执行在调用方）：
         * - clear_delay_cache：清测速结果的内存缓存（可重测）；
         * - clear_conn_snapshot：清连接记录的内存快照（文件里的记录不动）；
         * - gc_hint：提示系统回收（System.gc()，只是建议、不保证）。
         * 清单里没有停核心、停 TUN、断连接、杀进程——那些永远不做。
         */
        @JvmField
        val SAFE_REDUCE_ACTIONS: List<String> = listOf(
            "clear_delay_cache", "clear_conn_snapshot", "gc_hint"
        )
    }
}
