package com.jcclash

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import java.util.Calendar

/**
 * 按时间段换节点的闹钟接收器（v2.3.5）：
 * 闹钟到点 → 按当前分钟算该切哪个节点，切过去（代理在跑就重启
 * 核心生效）→ 排下一次边界；开机完成 → 重新排闹钟（闹钟重启后会丢）。
 * 切节点失败（时间段被删了、节点不在订阅里了）就只排下一次，不报错。
 */
class SlotSwitchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        if (Intent.ACTION_BOOT_COMPLETED == intent.action) {
            SlotScheduler.schedule(context)
            return
        }
        if (SlotScheduler.ACTION_SLOT_SWITCH != intent.action) return
        try {
            val prefs = context.getSharedPreferences(
                MainActivity.PREFS, Context.MODE_PRIVATE
            )
            val slots = SlotAlarm.parseSlots(prefs.getString("time_slots", null))
            if (slots.isNotEmpty()) {
                val cal = Calendar.getInstance()
                val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
                val target = SlotAlarm.nodeAt(slots, minute)
                val current = prefs.getString("selected_node", null)
                if (target != null && target != current) {
                    val names = try {
                        SubParser.names(SubStore.loadProxies(prefs, context.filesDir))
                    } catch (e: Exception) {
                        emptyList()
                    }
                    if (names.contains(target)) {
                        NodeSwitcher.switch(context, target)
                        Toast.makeText(
                            context,
                            "到了换节点的时间段，已切到「" + target + "」",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        } catch (ignored: Exception) {
        } finally {
            SlotScheduler.schedule(context)
        }
    }
}
