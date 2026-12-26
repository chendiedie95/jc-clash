package com.jcclash

import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build

/**
 * 开关音效的 Android 实现（v2.3.1）。
 *
 * 只在用户主动点开关时由调用方调 play()：MainActivity 大开关
 * （startProxy/stopProxy）、ProxyToggleReceiver（通知栏开关与桌面
 * 小部件）。开机自启、定时开关、订阅更新重起、规则切换重起不走这里，
 * 所以不会误播。
 *
 * 静音判断用系统音频模式，不只看音量：
 * - 响铃模式不是 NORMAL（静音/振动）→ 不播；
 * - Android 6+ 勿扰过滤不是 INTERRUPTION_FILTER_ALL（勿扰开着）→ 不播，
 *   勿扰状态从 NotificationManager 读。
 * 读不到 AudioManager 或抛异常时按“不静音”处理（默认播），不因判断
 * 失败把音效永久关掉。
 *
 * 播放本身全程 try/catch：MediaPlayer 创建/解码/启动任何一步失败都
 * 静默跳过，绝不抛到调用方、绝不卡住开关。播完释放；快速连点时先
 * 释放上一个，避免两个声音叠着播。
 */
class ToggleSoundPlayer private constructor() {

    companion object {

        @JvmStatic
        fun isEnabled(prefs: SharedPreferences): Boolean {
            return prefs.getBoolean(ToggleSound.PREF_ENABLED, ToggleSound.DEFAULT_ENABLED)
        }

        @JvmStatic
        fun setEnabled(prefs: SharedPreferences, enabled: Boolean) {
            prefs.edit().putBoolean(ToggleSound.PREF_ENABLED, enabled).apply()
        }

        /** 手机现在是不是静音/勿扰（是就别播）。 */
        @JvmStatic
        fun isSilentMode(ctx: Context): Boolean {
            return try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager?
                    ?: return false
                if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return true
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                    as NotificationManager?
                nm != null && nm.currentInterruptionFilter !=
                    NotificationManager.INTERRUPTION_FILTER_ALL
            } catch (ignored: Exception) {
                false
            }
        }

        /** 上一个还没播完的播放器（连点时先释放，避免叠音）。 */
        @Volatile
        private var current: MediaPlayer? = null

        /**
         * 用户点开关时播一次：starting=true 播开音，否则播关音。
         * 音效开关关着、静音/勿扰、资源缺失、解码失败时都静默跳过，
         * 永远不抛异常。
         */
        @JvmStatic
        fun play(ctx: Context, starting: Boolean) {
            val appCtx = ctx.applicationContext ?: ctx
            val prefs = appCtx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val silent = isSilentMode(appCtx)
            ToggleSound.playIfAllowed(
                isEnabled(prefs),
                silent,
                starting,
                ToggleSound.Player { resName ->
                    playRaw(appCtx, resName)
                }
            )
        }

        private fun playRaw(ctx: Context, resName: String) {
            try {
                val resId = if (resName == ToggleSound.RES_ON) {
                    R.raw.toggle_on
                } else {
                    R.raw.toggle_off
                }
                try {
                    current?.release()
                } catch (ignored: Exception) {
                }
                current = null
                val mp = MediaPlayer.create(ctx, resId) ?: return
                current = mp
                mp.setOnCompletionListener {
                    try {
                        it.release()
                    } catch (ignored: Exception) {
                    }
                    if (current === it) current = null
                }
                mp.setOnErrorListener { p, _, _ ->
                    try {
                        p.release()
                    } catch (ignored: Exception) {
                    }
                    if (current === p) current = null
                    true
                }
                mp.start()
            } catch (ignored: Exception) {
                // 解码/创建失败都静默跳过，开关不受影响
            }
        }
    }
}
