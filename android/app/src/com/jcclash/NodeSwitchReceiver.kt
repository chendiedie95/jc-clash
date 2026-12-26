package com.jcclash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast

/**
 * 通知栏快捷换节点：常驻通知里点“换节点”，弹一张节点列表通知
 * （最多 6 行，每行一个按钮），点一行就切过去、直接生效，不用进 App。
 * 切节点后如果代理在跑就重启一次让新节点生效（停 800ms 再起，
 * 和订阅更新后重启是同一套节奏）；没跑就只换选中项，下次启动生效。
 */
class NodeSwitchReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_SHOW_LIST = "com.jcclash.ACTION_NODE_SWITCH_LIST"
        const val ACTION_SWITCH = "com.jcclash.ACTION_NODE_SWITCH"
        const val EXTRA_NODE = "node"
        private const val NOTIF_LIST_ID = 11
        private const val CHANNEL_ID = "jc_clash"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_SHOW_LIST -> showList(context)
            ACTION_SWITCH -> {
                val node = intent.getStringExtra(EXTRA_NODE) ?: return
                switchNode(context, node)
            }
        }
    }

    private fun showList(context: Context) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val proxies = try {
            SubStore.loadProxies(prefs, context.filesDir)
        } catch (e: Exception) {
            emptyList()
        }
        val names = ArrayList<String>()
        names.add(ConfigGen.AUTO_GROUP_NAME)
        names.addAll(SubParser.names(proxies))
        val current = prefs.getString("selected_node", null)
        val rows = NodeSwitchList.build(names, current, NodeSwitchList.MAX_ROWS)
        if (rows.isEmpty()) {
            Toast.makeText(context, "先导入订阅", Toast.LENGTH_SHORT).show()
            return
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID, "代理状态", NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(ch)
        val nb: Notification.Builder = Notification.Builder(context, CHANNEL_ID)
        nb.setContentTitle("JCGo · 换节点")
            .setContentText("当前：" + (current ?: "未选") + "，点下面切换")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
        for ((index, row) in rows.withIndex()) {
            val i = Intent(context, NodeSwitchReceiver::class.java)
                .setAction(ACTION_SWITCH)
                .putExtra(EXTRA_NODE, row.name)
            val pi = PendingIntent.getBroadcast(
                context, 100 + index, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            nb.addAction(
                android.R.drawable.ic_menu_more,
                if (row.isCurrent) "✓ " + row.name else row.name,
                pi
            )
        }
        nm.notify(NOTIF_LIST_ID, nb.build())
    }

    private fun switchNode(context: Context, node: String) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString("selected_node", node).apply()
        // 手动换节点：清掉自动切备记下的原节点（用户自己选了，就不再惦记切回去）
        prefs.edit().remove("failover_original").apply()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_LIST_ID)
        Toast.makeText(context, "已切到：" + node, Toast.LENGTH_SHORT).show()
        ProxyWidgetProvider.updateAll(context)
        if (!MiniVpnService.running) return
        // 代理在跑：停掉再起，让新节点生效（后台线程等 800ms 再起）
        val pending = goAsync()
        Thread {
            try {
                context.stopService(Intent(context, MiniVpnService::class.java))
                Thread.sleep(800)
                val i = Intent(context, MiniVpnService::class.java)
                i.putExtra("node", node)
                // minSdk 26：不用再分 O 上下，一律 startForegroundService
                context.startForegroundService(i)
            } catch (ignored: Exception) {
            } finally {
                pending.finish()
            }
        }.start()
    }
}
