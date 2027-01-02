package com.jcclash

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 抓包 Flows 查看页（v3.0）。
 *
 * 列表实时显示本机 MitM 代理抓到的流量（只记元数据）：
 * 方法、域名、路径、状态码、大小、耗时、类型、命中规则。
 * 点一行看详情。HTTPS 只显示元数据，不存内容；不记查询串与正文。
 * 页面可见时每 2 秒刷新一次；离开即停。
 */
class FlowsActivity : Activity() {

    private lateinit var controller: MitmController
    private lateinit var tvSummary: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var lvFlows: ListView
    private lateinit var adapter: FlowAdapter
    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2000)
        }
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleApplier.wrap(ThemeMode.wrap(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_flows)

        controller = MitmRuntime.init(File(filesDir, "mitm"))

        val prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
        SkinApplier.applyConnections(this, prefs, findViewById(android.R.id.content))

        tvSummary = findViewById(R.id.tv_flow_summary)
        tvEmpty = findViewById(R.id.tv_flow_empty)
        lvFlows = findViewById(R.id.lv_flows)
        adapter = FlowAdapter()
        lvFlows.adapter = adapter
        lvFlows.onItemClickListener =
            AdapterView.OnItemClickListener { _, _, pos, _ ->
                val f = adapter.getItem(pos) as? MitmFlowRecord ?: return@OnItemClickListener
                showFlowDetail(f)
            }

        findViewById<Button>(R.id.btn_flow_refresh).setOnClickListener { refresh() }
        findViewById<Button>(R.id.btn_flow_clear).setOnClickListener {
            controller.flowStore().clear()
            refresh()
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshRunnable)
    }

    private fun refresh() {
        val snap = controller.snapshot()
        val flows = controller.flowStore().snapshot().reversed()
        adapter.setFlows(flows)
        val stateText = when (snap.state) {
            MitmController.State.RUNNING -> getString(R.string.mitm_running)
            MitmController.State.ERROR -> getString(R.string.mitm_error_state)
            else -> getString(R.string.mitm_off)
        }
        tvSummary.text = "$stateText · ${getString(R.string.mitm_flows_count, flows.size)}"
        tvEmpty.visibility = if (flows.isEmpty()) View.VISIBLE else View.GONE
    }

    /** 点一行：详情（方法、域名、路径、协议/类型、状态码、大小、耗时、是否拦截、命中规则、错误）。 */
    private fun showFlowDetail(f: MitmFlowRecord) {
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val sb = StringBuilder()
        sb.append("时间：").append(timeFmt.format(Date(f.startedAtMs))).append("\n")
        sb.append("方法：").append(f.method).append("\n")
        sb.append("域名：").append(f.host).append("\n")
        sb.append("路径：").append(f.path).append("\n")
        sb.append("协议：").append(f.scheme).append("（").append(flowKindText(f.kind)).append("）\n")
        sb.append("状态：").append(if (f.status == 0) "—" else f.status.toString()).append("\n")
        sb.append("大小：上行 ").append(formatBytes(f.reqBytes))
            .append(" / 下行 ").append(formatBytes(f.respBytes)).append("\n")
        sb.append("耗时：").append(f.durationMs).append(" ms\n")
        sb.append("TLS 拦截：").append(if (f.intercepted) "是" else "否").append("\n")
        if (f.rules.isNotEmpty()) {
            sb.append("命中规则：\n")
            for (r in f.rules) sb.append("· ").append(r).append("\n")
        }
        if (f.error.isNotEmpty()) sb.append("错误：").append(f.error).append("\n")
        sb.append("\n只记元数据：不含查询串与正文。")
        AlertDialog.Builder(this)
            .setTitle(f.method + " " + f.host)
            .setMessage(sb.toString().trimEnd())
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun flowKindText(kind: String): String {
        return when (kind) {
            MitmFlowKind.HTTPS -> "HTTPS（已拦截，只看元数据）"
            MitmFlowKind.SSE -> "SSE 事件流"
            MitmFlowKind.WEBSOCKET -> "WebSocket"
            MitmFlowKind.TUNNEL -> "透传（未拦截）"
            else -> "HTTP"
        }
    }

    private fun formatBytes(n: Long): String {
        if (n < 1024) return "$n B"
        if (n < 1024 * 1024) return "%.1f KB".format(n / 1024.0)
        return "%.2f MB".format(n / 1024.0 / 1024.0)
    }

    private inner class FlowAdapter : BaseAdapter() {
        private var flows: List<MitmFlowRecord> = emptyList()
        private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

        fun setFlows(list: List<MitmFlowRecord>) {
            flows = list
            notifyDataSetChanged()
        }

        override fun getCount(): Int = flows.size
        override fun getItem(position: Int): Any = flows[position]
        override fun getItemId(position: Int): Long = flows[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@FlowsActivity)
                .inflate(R.layout.item_flow, parent, false)
            val f = flows[position]
            view.findViewById<TextView>(R.id.tv_flow_method).text = f.method
            view.findViewById<TextView>(R.id.tv_flow_host).text = f.host
            view.findViewById<TextView>(R.id.tv_flow_status).text =
                if (f.status == 0) "—" else f.status.toString()
            view.findViewById<TextView>(R.id.tv_flow_path).text = f.path
            view.findViewById<TextView>(R.id.tv_flow_meta).text =
                timeFmt.format(Date(f.startedAtMs)) + " · " +
                    formatBytes(f.reqBytes + f.respBytes) + " · " +
                    f.durationMs + "ms · " + flowKindText(f.kind)
            val tvRules = view.findViewById<TextView>(R.id.tv_flow_rules)
            if (f.rules.isNotEmpty()) {
                tvRules.visibility = View.VISIBLE
                tvRules.text = "规则：" + f.rules.joinToString("；")
            } else {
                tvRules.visibility = View.GONE
            }
            return view
        }
    }
}
