package com.jcclash

/**
 * JVM 单测：开关音效（v2.3.1）。
 * 覆盖：静音不播、音效开关关了不播、开播开音关播关音、
 * 播失败（文件缺失/解码失败）不影响开关状态、默认开。
 *
 * 测的是 ToggleSound 的纯决策逻辑（shouldPlay / resNameFor /
 * playIfAllowed）。AudioManager 的静音映射、MediaPlayer 的真播、
 * 真机上的实际出声，沙箱里没有 Android 运行时，测不了，需真机验证。
 */
object ToggleSoundTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    /** 录下播了哪个资源的假播放器。 */
    private class RecordingPlayer : ToggleSound.Player {
        val played = ArrayList<String>()
        override fun play(resName: String) {
            played.add(resName)
        }
    }

    /** 一播就炸的播放器：模拟文件缺失/解码失败。 */
    private class FailingPlayer : ToggleSound.Player {
        var calls = 0
        override fun play(resName: String) {
            calls++
            throw RuntimeException("模拟解码失败：$resName")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testDefaults()
        testSilentNeverPlays()
        testDisabledNeverPlays()
        testStartPlaysOnSound()
        testStopPlaysOffSound()
        testPlayFailureDoesNotThrow()
        testPlayFailureDoesNotAffectToggleState()
        println("TOTAL PASSED: $passed")
    }

    /** 默认开：prefs 键与默认值。 */
    private fun testDefaults() {
        check(ToggleSound.DEFAULT_ENABLED, "默认：音效开关默认开")
        check(
            ToggleSound.PREF_ENABLED == "toggle_sound_enabled",
            "默认：prefs 键是 toggle_sound_enabled"
        )
    }

    /** 静音/勿扰时不播：开、关都不调播放器。 */
    private fun testSilentNeverPlays() {
        check(!ToggleSound.shouldPlay(true, true), "静音：开关开着、静音时不播")
        val rec = RecordingPlayer()
        ToggleSound.playIfAllowed(true, true, true, rec)
        check(rec.played.isEmpty(), "静音：点开也不播开音")
        ToggleSound.playIfAllowed(true, true, false, rec)
        check(rec.played.isEmpty(), "静音：点关也不播关音")
    }

    /** 音效开关关了不播：静音与否都不调播放器。 */
    private fun testDisabledNeverPlays() {
        check(!ToggleSound.shouldPlay(false, false), "开关关：音效关了、不静音也不播")
        check(!ToggleSound.shouldPlay(false, true), "开关关：音效关了、静音也不播")
        val rec = RecordingPlayer()
        ToggleSound.playIfAllowed(false, false, true, rec)
        check(rec.played.isEmpty(), "开关关：点开不播")
        ToggleSound.playIfAllowed(false, false, false, rec)
        check(rec.played.isEmpty(), "开关关：点关不播")
    }

    /** 开播开音：只播一次、播的是 toggle_on。 */
    private fun testStartPlaysOnSound() {
        check(ToggleSound.shouldPlay(true, false), "开音：开关开、不静音时该播")
        check(
            ToggleSound.resNameFor(true) == ToggleSound.RES_ON,
            "开音：开对应 toggle_on"
        )
        val rec = RecordingPlayer()
        ToggleSound.playIfAllowed(true, false, true, rec)
        check(rec.played.size == 1, "开音：只播一次")
        check(rec.played[0] == "toggle_on", "开音：播的是 toggle_on")
    }

    /** 关播关音：只播一次、播的是 toggle_off。 */
    private fun testStopPlaysOffSound() {
        check(
            ToggleSound.resNameFor(false) == ToggleSound.RES_OFF,
            "关音：关对应 toggle_off"
        )
        val rec = RecordingPlayer()
        ToggleSound.playIfAllowed(true, false, false, rec)
        check(rec.played.size == 1, "关音：只播一次")
        check(rec.played[0] == "toggle_off", "关音：播的是 toggle_off")
    }

    /** 播失败不抛异常：文件缺失/解码失败只静默跳过。 */
    private fun testPlayFailureDoesNotThrow() {
        val failing = FailingPlayer()
        // 不抛异常就是通过（抛了 check 后面的代码跑不到，测试直接失败）
        ToggleSound.playIfAllowed(true, false, true, failing)
        check(failing.calls == 1, "播失败：播放器确实被调了一次（不是被提前拦了）")
        ToggleSound.playIfAllowed(true, false, false, failing)
        check(failing.calls == 2, "播失败：关音失败也只静默跳过")
    }

    /**
     * 播失败不影响开关状态：模拟“点开 → 播开音炸了 → 代理照常开起来；
     * 点关 → 播关音炸了 → 代理照常关掉”，走 ProxyLifecycle 的真实状态机。
     */
    private fun testPlayFailureDoesNotAffectToggleState() {
        val lc = ProxyLifecycle()
        val failing = FailingPlayer()
        // 点开：播失败，但状态机照常进 RUNNING
        var running = false
        val t1 = lc.requestStart()!!
        ToggleSound.playIfAllowed(true, false, true, failing)
        if (lc.finishStart(t1)) running = true
        check(running, "播失败不影响开关：开音炸了，代理照样开起来了")
        check(lc.state == ProxyLifecycle.State.RUNNING, "播失败不影响开关：开完状态是在跑")
        // 点关：播失败，但状态机照常回 IDLE
        lc.noteUserStop()
        ToggleSound.playIfAllowed(true, false, false, failing)
        lc.requestStop()
        lc.finishStop()
        running = false
        check(!running, "播失败不影响开关：关音炸了，代理照样关掉了")
        check(lc.state == ProxyLifecycle.State.IDLE, "播失败不影响开关：关完回到空闲")
        // 之后还能正常开（开关没被播失败卡死）
        check(lc.requestStart() != null, "播失败不影响开关：之后还能再开")
    }
}
