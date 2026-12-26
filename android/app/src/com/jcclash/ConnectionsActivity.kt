package com.jcclash

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/**
 * 连接记录页（第二屏里打开）：实时列出本机当前连接。
 * 每行：域名或目标地址、走的规则、走的节点、上下行速度、已传流量、
 * 持续时间。数据只存在内存里，不写盘、不上传；代理关了就清空，
 * 离开本页也清空。
 * 由 ConnectionsActivity.java 迁移而来：类名、包名、行为不变。
 */
class ConnectionsActivity : Activity() {

    private lateinit var tvSummary: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var lvConns: ListView
    private lateinit var adapter: ConnAdapter
    private var client: ConnectionsClient? = null
    private var tracker: ConnectionsClient.Tracker? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_connections)

        // 2.7：连接页也统一成液态玻璃（底渐变 + 光斑 + 玻璃卡片，按档位）
        val prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
        SkinApplier.applyConnections(this, prefs, findViewById(android.R.id.content))

        tvSummary = findViewById(R.id.tv_conn_summary)
        tvEmpty = findViewById(R.id.tv_conn_empty)
        lvConns = findViewById(R.id.lv_conns)
        adapter = ConnAdapter()
        lvConns.adapter = adapter
        // v2.3.4：点一条连接 → 规则路径可视化（这条连接为什么走了代理）
        // + 从这条连接直接建规则（按域名/IP，主域名识别）。
        lvConns.onItemClickListener =
            AdapterView.OnItemClickListener { _, _, pos, _ ->
                val c = adapter.getItem(pos) as? ConnectionsClient.Conn ?: return@OnItemClickListener
                showConnDetail(c)
            }
    }

    /** 点一条连接：先画规则路径，再给生成规则的建议。 */
    private fun showConnDetail(c: ConnectionsClient.Conn) {
        val trace = RuleTrace.displayText(c.host, c.rule, c.node)
        val suggestions = ConnRuleBuilder.suggestions(c.host, c.dest, c.node)
        val items = ArrayList<String>()
        items.add("规则路径：" + trace)
        for (s in suggestions) items.add("生成规则：" + s.label)
        if (suggestions.isEmpty()) {
            items.add("这条连接生成不了规则（没有域名也没有 IP）")
        }
        SkinApplier.showGlassDialog(this, getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE), AlertDialog.Builder(this)
            .setTitle(c.host)
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) return@setItems
                val s = suggestions.getOrNull(which - 1) ?: return@setItems
                val prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                val cur = ConnRuleBuilder.parseStored(
                    prefs.getString(ConnRuleBuilder.PREF_CUSTOM_RULES, null)
                )
                val updated = ConnRuleBuilder.addRule(cur, s.rule)
                if (updated.size == cur.size) {
                    Toast.makeText(this, "这条规则已经有了", Toast.LENGTH_SHORT).show()
                    return@setItems
                }
                prefs.edit().putString(
                    ConnRuleBuilder.PREF_CUSTOM_RULES,
                    ConnRuleBuilder.toStored(updated)
                ).apply()
                Toast.makeText(
                    this, "已加规则：" + s.rule + "，重启代理后生效", Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton("关闭", null)
            )
    }

    override fun onResume() {
        super.onResume()
        if (!MiniVpnService.running) {
            tvSummary.text = "代理未启动"
            tvEmpty.text = "先回主界面开启代理，再来看连接记录"
            tvEmpty.visibility = View.VISIBLE
            adapter.setConns(arrayListOf())
            return
        }
        tvEmpty.visibility = View.GONE
        tvSummary.text = "正在连接核心…"
        tracker = ConnectionsClient.Tracker()
        client = ConnectionsClient()
        val c = client!!
        val t = tracker!!
        Thread {
            c.connect(
                "127.0.0.1", ConfigGen.CONTROLLER_PORT, t,
                object : ConnectionsClient.Listener {
                    override fun onUpdate(conns: List<ConnectionsClient.Conn>) {
                        runOnUiThread { showConns(conns) }
                    }

                    override fun onError(msg: String) {
                        runOnUiThread {
                            tvSummary.text = msg
                            tvEmpty.text = "连接记录已清空"
                            tvEmpty.visibility = View.VISIBLE
                            adapter.setConns(arrayListOf())
                        }
                    }
                }
            )
        }.start()
    }

    override fun onPause() {
        super.onPause()
        // 离开本页就断开并清空（数据只留内存）
        client?.close()
        tracker?.clear()
        adapter.setConns(arrayListOf())
    }

    private fun showConns(conns: List<ConnectionsClient.Conn>) {
        adapter.setConns(conns)
        if (conns.isEmpty()) {
            tvSummary.text = "当前没有连接"
            tvEmpty.text = "有 App 联网经过代理时，这里会实时列出来"
            tvEmpty.visibility = View.VISIBLE
            return
        }
        tvEmpty.visibility = View.GONE
        var up = 0L
        var down = 0L
        for (c in conns) {
            up += c.upSpeed
            down += c.downSpeed
        }
        tvSummary.text = conns.size.toString() + " 个连接 · ↑ " +
            TrafficStats.formatBytes(up) + "/s ↓ " +
            TrafficStats.formatBytes(down) + "/s"
    }

    private fun formatDuration(ms: Long): String {
        if (ms < 0) return "—"
        val s = ms / 1000
        if (s < 60) return s.toString() + " 秒"
        val m = s / 60
        if (m < 60) return m.toString() + " 分 " + (s % 60) + " 秒"
        return (m / 60).toString() + " 小时 " + (m % 60) + " 分"
    }

    private inner class ConnAdapter : BaseAdapter() {
        private val items = ArrayList<ConnectionsClient.Conn>()

        fun setConns(conns: List<ConnectionsClient.Conn>) {
            items.clear()
            items.addAll(conns)
            notifyDataSetChanged()
        }

        override fun getCount(): Int {
            return items.size
        }

        override fun getItem(position: Int): Any? {
            return items[position]
        }

        override fun getItemId(position: Int): Long {
            return position.toLong()
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            var v = convertView
            if (v == null) {
                v = LayoutInflater.from(this@ConnectionsActivity)
                    .inflate(R.layout.item_connection, parent, false)
            }
            val c = items[position]
            val tvHost = v.findViewById<TextView>(R.id.tv_conn_host)
            val tvSpeed = v.findViewById<TextView>(R.id.tv_conn_speed)
            val tvDetail = v.findViewById<TextView>(R.id.tv_conn_detail)
            tvHost.text = c.host
            tvSpeed.text = "↑ " + TrafficStats.formatBytes(c.upSpeed) + "/s ↓ " +
                TrafficStats.formatBytes(c.downSpeed) + "/s"
            val total = c.upload + c.download
            val dur = formatDuration(c.durationMs(System.currentTimeMillis()))
            tvDetail.text = "规则 " + c.rule + " · 节点 " + c.node +
                " · 已传 " + TrafficStats.formatBytes(total) + " · " + dur
            return v
        }
    }
}
