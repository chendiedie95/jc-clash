package com.jcclash

/**
 * 定时自动测速的闹钟计划（v2.3.5，纯逻辑）：
 *
 * 之前定时测速靠 MainActivity 的 1 秒轮询 + 1 分钟节流，
 * 主界面一关（进程被杀）就停了。现在改走 AlarmManager：
 * SpeedTestScheduler 按这里算出的时间排闹钟，到点由
 * SpeedTestReceiver 唤醒 SpeedTestService 跑测速，应用
 * 被杀也不影响（闹钟是系统级的）。
 *
 * 触发时间：上次跑完 + 间隔（AutoOps.nextSpeedTestMs）；
 * 算出来已过期（比如手机关机了一晚）就 1 分钟后补跑一次，
 * 不攒着、不一次补跑多轮。
 * 精确闹钟：API 31+ 且有 SCHEDULE_EXACT_ALARM 权限才用
 * setExactAndAllowWhileIdle，否则降级成 setAndAllowWhileIdle
 * （Doze 下也能醒，最多晚几分钟，界面上会说明，不假装准时）。
 * 该不该跑的判定复用 AutoOps.shouldSpeedTest（代理开着 +
 * Wi-Fi 条件 + 到间隔），这里只算“什么时候醒”。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SpeedTestAlarm private constructor() {

    /** 一次闹钟计划：几点醒 + 用不用精确闹钟。 */
    class Plan(
        @JvmField val triggerAtMs: Long,
        @JvmField val exact: Boolean
    )

    companion object {
        /** 已过期的触发时间：1 分钟后补跑。 */
        const val SOON_DELAY_MS = 60_000L

        /**
         * 算下一次闹钟：上次跑完 + 间隔；已过期就 1 分钟后补跑。
         * canExactAlarms：系统有没有精确闹钟权限（API 31+ 才有这概念，
         * 31 以下传 true 即可）；sdkAtLeastS：是不是 API 31+。
         */
        @JvmStatic
        fun plan(
            lastRunMs: Long, intervalHours: Int, nowMs: Long,
            canExactAlarms: Boolean, sdkAtLeastS: Boolean
        ): Plan {
            var trigger = AutoOps.nextSpeedTestMs(lastRunMs, intervalHours)
            if (trigger <= nowMs) trigger = nowMs + SOON_DELAY_MS
            val exact = !sdkAtLeastS || canExactAlarms
            return Plan(trigger, exact)
        }

        /** 该不该跑这次测速（复用 AutoOps 的判定）。 */
        @JvmStatic
        fun shouldRunNow(
            proxyOn: Boolean, wifiOnly: Boolean, isWifi: Boolean,
            lastRunMs: Long, nowMs: Long, intervalHours: Int
        ): Boolean {
            return AutoOps.shouldSpeedTest(
                proxyOn, wifiOnly, isWifi, lastRunMs, nowMs, intervalHours
            )
        }
    }
}
