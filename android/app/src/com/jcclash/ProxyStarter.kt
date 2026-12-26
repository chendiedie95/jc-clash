package com.jcclash

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build

/**
 * 后台启动代理的共用入口（开机自启、定时开关都用它）：
 * 有订阅、有已选节点、VPN 已授权过时启动代理，返回 true；
 * 没授权过（后台弹不出授权框）或后台启动被系统拦住时返回 false，
 * 调用方发通知让用户点一下手动开，不假装成功。
 */
class ProxyStarter private constructor() {

    companion object {
        @JvmStatic
        fun start(ctx: Context): Boolean {
            val prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            val url = prefs.getString("sub_url", "")
            if (url.isNullOrEmpty()) return false
            val node = prefs.getString("selected_node", "")
            if (node.isNullOrEmpty()) return false
            if (MiniVpnService.running) return true
            // 未授权过 VPN 时 prepare 会返回授权 Intent，后台弹不出来
            if (VpnService.prepare(ctx) != null) return false
            val i = Intent(ctx, MiniVpnService::class.java)
            i.putExtra("node", node)
            return try {
                // minSdk 26：不用再分 O 上下，一律 startForegroundService
                ctx.startForegroundService(i)
                true
            } catch (e: Exception) {
                // Android 12+ 后台启动前台服务可能被系统拦住
                false
            }
        }
    }
}
