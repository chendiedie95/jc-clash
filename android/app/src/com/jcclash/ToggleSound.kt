package com.jcclash

/**
 * 开关音效的决策逻辑（纯 Kotlin，不依赖 Android API，可在 JVM 上单测）。
 *
 * v2.3.1 新增：点大开关开/关代理时播一段小团团原声（开“来啦老弟”、
 * 关“我要下线了”）。只剪她原来说过的话，不做声音克隆/合成；
 * 音频只打进本地 APK，不进任何公开仓库、不发 GitHub、不上软件云盘。
 *
 * 规则：
 * - 只在用户主动点开关时播（主界面大开关、通知栏开关、桌面小部件）；
 *   启动自动恢复、订阅更新重起、规则切换重起这些不播——触发点只放在
 *   MainActivity.startProxy/stopProxy 与 ProxyToggleReceiver 里。
 * - 跟手机静音走：静音模式/勿扰时不播（Android 侧用 AudioManager 的
 *   响铃模式 + 勿扰过滤判断，别只看音量）。
 * - “更多”第二屏有“开关音效”开关，默认开，关了就不播；选择记 prefs。
 * - 音效绝不能卡住开关：播失败、文件缺失、解码失败都只静默跳过，
 *   playIfAllowed 永远不抛异常，开关照常开/关。
 */
class ToggleSound private constructor() {

    /**
     * 真正播声音的出口（Android 侧实现，MediaPlayer）。
     * 允许抛异常：playIfAllowed 会吞掉，绝不影响开关。
     */
    fun interface Player {
        fun play(resName: String)
    }

    companion object {
        /** “更多”里“开关音效”的 prefs 键。 */
        const val PREF_ENABLED = "toggle_sound_enabled"

        /** 默认开。 */
        const val DEFAULT_ENABLED = true

        /** 开音资源名（app/res/raw/toggle_on.mp3，小团团“来啦老弟”）。 */
        const val RES_ON = "toggle_on"

        /** 关音资源名（app/res/raw/toggle_off.mp3，小团团“我要下线了”）。 */
        const val RES_OFF = "toggle_off"

        /** 要不要播：音效开关开着、且手机不在静音/勿扰时才播。 */
        @JvmStatic
        fun shouldPlay(soundEnabled: Boolean, silentMode: Boolean): Boolean {
            return soundEnabled && !silentMode
        }

        /** 开播开音、关播关音。 */
        @JvmStatic
        fun resNameFor(starting: Boolean): String {
            return if (starting) RES_ON else RES_OFF
        }

        /**
         * 按规则决定播不播并播一次。
         * 不该播时不调 player；player 抛异常（文件缺失、解码失败等）
         * 只静默跳过，永远不抛异常——调用方的开关流程不受影响。
         */
        @JvmStatic
        fun playIfAllowed(
            soundEnabled: Boolean,
            silentMode: Boolean,
            starting: Boolean,
            player: Player
        ) {
            if (!shouldPlay(soundEnabled, silentMode)) return
            try {
                player.play(resNameFor(starting))
            } catch (ignored: Exception) {
            }
        }
    }
}
