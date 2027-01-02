package com.jcclash

import android.app.Activity
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * v2.7.5 网络测试页（安卓，对标 Verge 的 Test 专页）：
 * 直连 vs 代理的 IPv4/IPv6 并排对比、站点探针、Route Probe、钉规则。
 *
 * 直连走 VpnService.protect 绕过 TUN 的 socket（复用 SubFetcher 的
 * ProtectingSSLSocketFactory），代理走 127.0.0.1:7890 混合端口；
 * Route Probe 触发请求后读 127.0.0.1:9090/connections 找命中的规则与链路。
 * 探针目标是用户自己输入的域名（像浏览器一样由用户发起），不走
 * NetGuard 白名单，但每条请求都记进本机联网记录（netlog.txt）。
 * 钉规则：把域名写进自定义规则（DOMAIN-SUFFIX），保存后回主界面应用
 * （MainActivity.applyRulesChange 走配置守卫：校验 + 备份 + 重启 +
 * 健康检查，失败自动恢复旧配置）。
 * 全部请求都在后台线程跑，测不到的项显示“—”+ 原因，不写假数字。
 */
class NetTestActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tvIpDirect4: TextView
    private lateinit var tvIpDirect6: TextView
    private lateinit var tvIpProxy4: TextView
    private lateinit var tvIpProxy6: TextView
    private lateinit var etProbeDomain: EditText
    private lateinit var tvProbeDirect: TextView
    private lateinit var tvProbeProxy: TextView
    private lateinit var tvProbeResolved: TextView
    private lateinit var etRouteDomain: EditText
    private lateinit var tvRouteRule: TextView
    private lateinit var tvRouteChains: TextView
    private lateinit var tvRouteNote: TextView

    private val prefs: SharedPreferences
        get() = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_net_test)
        tvIpDirect4 = findViewById(R.id.tv_ip_direct4)
        tvIpDirect6 = findViewById(R.id.tv_ip_direct6)
        tvIpProxy4 = findViewById(R.id.tv_ip_proxy4)
        tvIpProxy6 = findViewById(R.id.tv_ip_proxy6)
        etProbeDomain = findViewById(R.id.et_probe_domain)
        tvProbeDirect = findViewById(R.id.tv_probe_direct)
        tvProbeProxy = findViewById(R.id.tv_probe_proxy)
        tvProbeResolved = findViewById(R.id.tv_probe_resolved)
        etRouteDomain = findViewById(R.id.et_route_domain)
        tvRouteRule = findViewById(R.id.tv_route_rule)
        tvRouteChains = findViewById(R.id.tv_route_chains)
        tvRouteNote = findViewById(R.id.tv_route_note)
        findViewById<Button>(R.id.btn_nettest_ip).setOnClickListener { runIpCompare() }
        findViewById<Button>(R.id.btn_probe).setOnClickListener { runSiteProbe() }
        findViewById<Button>(R.id.btn_route).setOnClickListener { runRouteProbe() }
        findViewById<Button>(R.id.btn_pin_proxy).setOnClickListener { pinRule("PROXY") }
        findViewById<Button>(R.id.btn_pin_direct).setOnClickListener { pinRule("DIRECT") }
        runIpCompare()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun runOnUi(f: () -> Unit) {
        handler.post(f)
    }

    /** 直连连接：socket 经 VpnService.protect 绕过 TUN（VPN 没开时 protect 是空操作）。 */
    private fun openDirect(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = SubFetcher.ProtectingSSLSocketFactory(
                HttpsURLConnection.getDefaultSSLSocketFactory()
            ) { socket -> MiniVpnService.protectSocket(socket) }
        }
        conn.connectTimeout = NetTest.PROBE_TIMEOUT_MS
        conn.readTimeout = NetTest.PROBE_TIMEOUT_MS
        conn.setRequestProperty("User-Agent", "JCClash")
        return conn
    }

    /** 代理连接：走本机 127.0.0.1:7890 混合端口。 */
    private fun openViaProxy(url: String): HttpURLConnection {
        val proxy = Proxy(
            Proxy.Type.HTTP,
            InetSocketAddress("127.0.0.1", NetTest.MIX_PORT)
        )
        val conn = URL(url).openConnection(proxy) as HttpURLConnection
        conn.connectTimeout = NetTest.PROBE_TIMEOUT_MS
        conn.readTimeout = NetTest.PROBE_TIMEOUT_MS
        conn.setRequestProperty("User-Agent", "JCClash")
        return conn
    }

    private fun readBody(conn: HttpURLConnection): String {
        return try {
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                .use { it.readText() }
        } catch (e: Exception) {
            ""
        }
    }

    private fun fetchIp(direct: Boolean, wantV6: Boolean): NetTest.IpOutcome {
        val url = if (wantV6) NetTest.IP6_URL else NetTest.IP4_URL
        val host = if (wantV6) "api64.ipify.org" else "api.ipify.org"
        var conn: HttpURLConnection? = null
        return try {
            conn = if (direct) openDirect(url) else openViaProxy(url)
            val t0 = System.currentTimeMillis()
            val code = conn.responseCode
            if (code != 200) {
                NetTest.IpOutcome.unknown("HTTP $code")
            } else {
                val ip = NetTest.parseIpJson(readBody(conn))
                NetTest.IpOutcome.from(ip, System.currentTimeMillis() - t0, null, wantV6)
            }
        } catch (e: Exception) {
            NetTest.IpOutcome.unknown(e.message ?: "连接失败")
        } finally {
            try {
                NetGuard.record(filesDir, "网络测试", host, if (direct) "直连" else "代理")
            } catch (ignored: Exception) {
            }
            conn?.disconnect()
        }
    }

    private fun ipText(prefix: String, o: NetTest.IpOutcome): String {
        return if (o.ip.isNotEmpty()) "$prefix：${o.ip}（${o.ms}ms）"
        else "$prefix：— ${o.error}"
    }

    private fun runIpCompare() {
        tvIpDirect4.text = "直连 IPv4：测中…"
        tvIpDirect6.text = "直连 IPv6：测中…"
        tvIpProxy4.text = "代理 IPv4：测中…"
        tvIpProxy6.text = "代理 IPv6：测中…"
        Thread {
            val d4 = fetchIp(direct = true, wantV6 = false)
            val d6 = fetchIp(direct = true, wantV6 = true)
            val running = MiniVpnService.running
            val p4 = if (running) fetchIp(direct = false, wantV6 = false)
            else NetTest.IpOutcome.unknown("代理未开启")
            val p6 = if (running) fetchIp(direct = false, wantV6 = true)
            else NetTest.IpOutcome.unknown("代理未开启")
            runOnUi {
                tvIpDirect4.text = ipText("直连 IPv4", d4)
                tvIpDirect6.text = ipText("直连 IPv6", d6)
                tvIpProxy4.text = ipText("代理 IPv4", p4)
                tvIpProxy6.text = ipText("代理 IPv6", p6)
            }
        }.start()
    }

    private fun probeSite(direct: Boolean, domain: String): NetTest.ProbeOutcome {
        var conn: HttpURLConnection? = null
        return try {
            conn = if (direct) openDirect("https://$domain/") else openViaProxy("https://$domain/")
            val t0 = System.currentTimeMillis()
            val code = conn.responseCode
            // 只读前 64KB 就断开，探通不通就够了
            try {
                conn.inputStream.use { it.read(ByteArray(64 * 1024)) }
            } catch (ignored: Exception) {
            }
            NetTest.ProbeOutcome(code, System.currentTimeMillis() - t0, "")
        } catch (e: Exception) {
            NetTest.ProbeOutcome.unknown(e.message ?: "连接失败")
        } finally {
            try {
                NetGuard.record(filesDir, "网络测试", domain, if (direct) "直连探针" else "代理探针")
            } catch (ignored: Exception) {
            }
            conn?.disconnect()
        }
    }

    private fun probeText(prefix: String, o: NetTest.ProbeOutcome): String {
        return if (o.status != 0) "$prefix：HTTP ${o.status}（${o.ms}ms）"
        else "$prefix：— ${o.error}"
    }

    private fun runSiteProbe() {
        val domain = NetTest.normalizeDomain(etProbeDomain.text.toString())
        if (domain == null) {
            toast("域名格式不对")
            return
        }
        tvProbeDirect.text = "直连：测中…"
        tvProbeProxy.text = "代理：测中…"
        tvProbeResolved.text = "—"
        Thread {
            val resolved = try {
                java.net.InetAddress.getAllByName(domain)
                    .map { it.hostAddress ?: "" }.filter { it.isNotEmpty() }
            } catch (e: Exception) {
                emptyList()
            }
            val d = probeSite(direct = true, domain = domain)
            val p = if (MiniVpnService.running) probeSite(direct = false, domain = domain)
            else NetTest.ProbeOutcome.unknown("代理未开启")
            runOnUi {
                tvProbeDirect.text = probeText("直连", d)
                tvProbeProxy.text = probeText("代理", p)
                tvProbeResolved.text = if (resolved.isEmpty()) "域名解析不到（DNS 失败）"
                else "解析到：" + resolved.joinToString("、")
            }
        }.start()
    }

    private fun runRouteProbe() {
        val domain = NetTest.normalizeDomain(etRouteDomain.text.toString())
        if (domain == null) {
            toast("域名格式不对")
            return
        }
        if (!MiniVpnService.running) {
            toast("先回主界面启动代理再查")
            return
        }
        tvRouteRule.text = "命中的规则：查中…"
        tvRouteChains.text = "链路：—"
        tvRouteNote.text = "—"
        Thread {
            // 经代理触发一次到目标站的请求，再查连接表
            probeSite(direct = false, domain = domain)
            Thread.sleep(300)
            var match: NetTest.RouteMatch? = null
            var errMsg: String? = null
            try {
                val conn = URL(NetTest.CONTROLLER_CONNECTIONS_URL).openConnection()
                    as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                if (conn.responseCode == 200) {
                    val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                        .use { it.readText() }
                    match = NetTest.matchRouteConn(domain, body)
                } else {
                    errMsg = "控制器返回 HTTP ${conn.responseCode}"
                }
                conn.disconnect()
            } catch (e: Exception) {
                errMsg = e.message ?: "读连接表失败"
            }
            runOnUi {
                if (errMsg != null) {
                    tvRouteNote.text = "读连接表失败：$errMsg"
                    return@runOnUi
                }
                if (match == null) {
                    tvRouteRule.text = "命中的规则：—"
                    tvRouteChains.text = "链路：—"
                    tvRouteNote.text = "连接表里没找到去 $domain 的连接（可能请求还没建立、或走了直连没进核心）"
                } else {
                    tvRouteRule.text = "命中的规则：${if (match.rule.isEmpty()) "—" else match.rule}"
                    tvRouteChains.text = "链路：" +
                        if (match.chains.isEmpty()) "—" else match.chains.joinToString(" → ")
                    tvRouteNote.text = "目标 ${match.host}"
                }
            }
        }.start()
    }

    private fun pinRule(target: String) {
        val domain = NetTest.normalizeDomain(
            etRouteDomain.text.toString().ifBlank { etProbeDomain.text.toString() }
        )
        if (domain == null) {
            toast("先在上面输入域名")
            return
        }
        Thread {
            val entries = try {
                UserRules.load(
                    prefs.getString(UserRules.PREF_V2, null),
                    prefs.getString(ConnRuleBuilder.PREF_CUSTOM_RULES, null)
                )
            } catch (e: Exception) {
                emptyList()
            }
            if (NetTest.alreadyPinned(domain, entries)) {
                runOnUi { toast("这条域名已经钉过规则了") }
                return@Thread
            }
            val newEntries = UserRules.assignIds(entries + NetTest.pinRuleEntry(domain, target))
            prefs.edit()
                .putString(UserRules.PREF_V2, UserRules.toStored(newEntries))
                .putString(ConnRuleBuilder.PREF_CUSTOM_RULES, UserRules.toLegacyText(newEntries))
                .apply()
            // 回主界面应用：MainActivity.applyRulesChange 走配置守卫
            // （校验 + 备份 + 重启 + 健康检查，失败自动恢复旧配置）。
            // 不在这里自己拼配置——主界面的 buildConfigWithAll 才含全部
            // 规则/分组/链式/DNS，在这里拼会丢东西。
            runOnUi {
                val i = android.content.Intent(this, MainActivity::class.java)
                i.action = "com.jcclash.APPLY_PINNED_RULE"
                i.putExtra(
                    "note",
                    "规则已添加：" + domain + " → " +
                        if (target == "DIRECT") "直连" else "走代理"
                )
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                startActivity(i)
                finish()
            }
        }.start()
    }
}
