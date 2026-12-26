package com.jcclash

/**
 * 快捷开关的下一步动作（纯逻辑，可 JVM 单测）：
 * 代理在跑就停，没跑就开。通知栏常驻开关与桌面小部件都走这条判定。
 */
class ToggleLogic private constructor() {

    companion object {
        const val ACTION_STOP = "stop"
        const val ACTION_START = "start"

        @JvmStatic
        fun nextAction(running: Boolean): String {
            return if (running) ACTION_STOP else ACTION_START
        }
    }
}
