package com.jcclash

/**
 * JVM 单测：有人用节点提醒的隐藏入口（v2.3.1 藏起来之后）。
 * 覆盖：连点 4 下不弹、连点 5 下弹、触发后计数清零、隔久了重数、
 * 隐藏开关关了取消轮询、开了重新排闹钟、功能默认开（关了就不轮询）。
 *
 * 测的是 HiddenFriendAlert 的纯逻辑（连点计数、开关拨动后的动作、
 * 默认值）。对话框本身、版本号那行的真机点击、真机上的轮询与通知，
 * 沙箱里没有 Android 运行时，测不了，需真机验证。
 */
object HiddenFriendAlertTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testFourTapsDoNotTrigger()
        testFiveTapsTrigger()
        testCounterResetsAfterTrigger()
        testSlowTapsDoNotTrigger()
        testHiddenSwitchOffCancels()
        testHiddenSwitchOnSchedules()
        testDefaultEnabled()
        println("TOTAL PASSED: $passed")
    }

    /** 点 4 下不弹：第 1–4 下都返回 false，计数停在 4。 */
    private fun testFourTapsDoNotTrigger() {
        val c = HiddenFriendAlert.TapCounter()
        var t = 1000L
        for (i in 1..4) {
            check(!c.tap(t), "点 4 下不弹：第 $i 下不触发")
            t += 200
        }
        check(c.tapCount() == 4, "点 4 下不弹：计数停在 4")
    }

    /** 点 5 下弹：第 5 下返回 true。 */
    private fun testFiveTapsTrigger() {
        val c = HiddenFriendAlert.TapCounter()
        var t = 1000L
        for (i in 1..4) {
            c.tap(t)
            t += 200
        }
        check(c.tap(t), "点 5 下弹：第 5 下触发")
    }

    /** 触发后计数清零：刚弹完再点 1 下不弹，要重新攒满 5 下才再弹。 */
    private fun testCounterResetsAfterTrigger() {
        val c = HiddenFriendAlert.TapCounter()
        var t = 1000L
        for (i in 1..5) {
            c.tap(t)
            t += 200
        }
        check(c.tapCount() == 0, "触发后清零：弹完计数回到 0")
        check(!c.tap(t), "触发后清零：弹完再点 1 下不弹")
        for (i in 2..4) {
            t += 200
            c.tap(t)
        }
        t += 200
        check(c.tap(t), "触发后清零：重新攒满 5 下再弹")
    }

    /** 隔久了重数：两下之间超过 3 秒，之前的计数作废。 */
    private fun testSlowTapsDoNotTrigger() {
        val c = HiddenFriendAlert.TapCounter()
        var t = 1000L
        for (i in 1..4) {
            c.tap(t)
            t += 200
        }
        // 隔 4 秒再点：上一轮 4 下作废
        t += 4000
        check(!c.tap(t), "隔久了重数：隔 4 秒后点的第 1 下不触发")
        check(c.tapCount() == 1, "隔久了重数：计数从 1 重新攒")
        // 再连点 3 下也才 4 下，仍不触发
        for (i in 1..3) {
            t += 200
            check(!c.tap(t), "隔久了重数：重数后第 ${i + 1} 下不触发")
        }
        t += 200
        check(c.tap(t), "隔久了重数：重数后第 5 下触发")
    }

    /** 隐藏开关能关掉功能：关 → 取消闹钟，且轮询判定为不拉。 */
    private fun testHiddenSwitchOffCancels() {
        check(
            HiddenFriendAlert.actionFor(false) ==
                HiddenFriendAlert.ToggleAction.CANCEL,
            "隐藏开关关：拨到关是取消闹钟"
        )
        check(
            !FriendEvents.shouldPoll(false, true, true),
            "隐藏开关关：关了就不轮询（有订阅、有网也不拉）"
        )
    }

    /** 隐藏开关开了重新排闹钟：开 → 排闹钟，轮询判定恢复。 */
    private fun testHiddenSwitchOnSchedules() {
        check(
            HiddenFriendAlert.actionFor(true) ==
                HiddenFriendAlert.ToggleAction.SCHEDULE,
            "隐藏开关开：拨到开是重新排闹钟"
        )
        check(
            FriendEvents.shouldPoll(true, true, true),
            "隐藏开关开：开了就恢复轮询"
        )
    }

    /** 默认开：默认值 true，且与 FriendEventPoller 用同一个键和默认值。 */
    private fun testDefaultEnabled() {
        check(HiddenFriendAlert.DEFAULT_ENABLED, "默认开：提醒默认开启")
        check(HiddenFriendAlert.REQUIRED_TAPS == 5, "默认开：连点 5 下才触发")
        check(HiddenFriendAlert.TAP_WINDOW_MS == 3000L, "默认开：两下间隔上限 3 秒")
        // prefs 键 "friend_alert_enabled" 在 FriendEventPoller 里（依赖 Android，
        // JVM 单测引不到），这次没动它，老用户已存的值不受影响。
    }
}
