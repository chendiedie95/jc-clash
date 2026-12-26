package com.jcclash

import java.util.Calendar

/**
 * 定时开关的时间计算（纯逻辑，可 JVM 单测）。
 * 时间是当天 0–1439 分钟；跨夜时段也支持（比如 22:00 开、07:00 关）。
 */
class ScheduleLogic private constructor() {

    companion object {
        /** 现在是否应在开启时段内（跨夜也支持；开=关视为全天开）。 */
        @JvmStatic
        fun shouldBeOn(nowMin: Int, onMin: Int, offMin: Int): Boolean {
            if (onMin == offMin) return true
            return if (onMin < offMin) {
                nowMin in onMin until offMin
            } else {
                nowMin >= onMin || nowMin < offMin
            }
        }

        /**
         * 下一次事件：返回（是开启事件，下次事件距现在多少分钟）。
         * 距离为 0 时算 24 小时后，避免刚处理完的事件立刻重触发。
         */
        @JvmStatic
        fun nextEventAfter(nowMin: Int, onMin: Int, offMin: Int): Pair<Boolean, Long> {
            val isOn = !shouldBeOn(nowMin, onMin, offMin)
            val target = if (isOn) onMin else offMin
            var delta = (target - nowMin + 1440) % 1440
            if (delta == 0) delta = 1440
            return Pair(isOn, delta.toLong())
        }

        /** 当前是当天的第几分钟（0–1439）。 */
        @JvmStatic
        fun minutesOfDay(nowMs: Long): Int {
            val cal = Calendar.getInstance()
            cal.timeInMillis = nowMs
            return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        }
    }
}
