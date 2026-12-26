package com.jcclash

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * v2.3.5 单测：5 个深层接线缺口 + iperf3 按需下载 + 流量今日缓存。
 * 用法：java -Djava.net.preferIPv4Stack=true -cp ... com.jcclash.V235Test
 * （WebDAV 真传输回环测试要强制 IPv4，同 SubFetcherAuthTest 的原因。）
 */
object V235Test {
    private var passed = 0
    private var failed = 0

    private fun check(name: String, cond: Boolean) {
        if (cond) {
            passed++
            println("PASS: $name")
        } else {
            failed++
            println("FAIL: $name")
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File("test/out/v235-tmp").apply { mkdirs() }
        val now = System.currentTimeMillis()

        // ============ ① 定时自动测速接 AlarmManager ============
        val planExact = SpeedTestAlarm.plan(0L, 1, now, true, true)
        check("测速闹钟：首次跑 1 分钟后补跑", planExact.triggerAtMs == now + SpeedTestAlarm.SOON_DELAY_MS)
        check("测速闹钟：有精确权限就用精确闹钟", planExact.exact)
        val planInexact = SpeedTestAlarm.plan(0L, 1, now, false, true)
        check("测速闹钟：没精确权限就降级非精确", !planInexact.exact)
        val lastRun = now - 30 * 60 * 1000L
        val planFuture = SpeedTestAlarm.plan(lastRun, 1, now, true, true)
        check(
            "测速闹钟：未到间隔按上次+间隔排",
            planFuture.triggerAtMs == lastRun + 3600 * 1000L
        )
        val planOldSdk = SpeedTestAlarm.plan(0L, 1, now, false, false)
        check("测速闹钟：API 31 以下不用精确闹钟权限", planOldSdk.exact)
        check(
            "测速闹钟：代理没开不跑",
            !SpeedTestAlarm.shouldRunNow(false, true, true, 0L, now, 1)
        )
        check(
            "测速闹钟：Wi-Fi 限制下非 Wi-Fi 不跑",
            !SpeedTestAlarm.shouldRunNow(true, true, false, 0L, now, 1)
        )
        check(
            "测速闹钟：到间隔就跑",
            SpeedTestAlarm.shouldRunNow(true, true, true, 0L, now, 1)
        )

        // ============ ④ 按时间段换节点接 ScheduleManager 闹钟 ============
        val slots = SlotAlarm.parseSlots("480-1080|节点A\n1320-420|节点B\n")
        check("时间段解析：两行都解析出来", slots.size == 2)
        check("时间段解析：坏行跳过", SlotAlarm.parseSlots("480-1080|节点A\n坏行\n\n").size == 1)
        check("时间段解析：分钟越界跳过", SlotAlarm.parseSlots("0-1440|节点A").isEmpty())
        check("时间段判定：白天是节点A", SlotAlarm.nodeAt(slots, 600) == "节点A")
        check("时间段判定：跨夜段凌晨是节点B", SlotAlarm.nodeAt(slots, 300) == "节点B")
        check("时间段判定：跨夜段深夜是节点B", SlotAlarm.nodeAt(slots, 1400) == "节点B")
        check("时间段判定：空档返回 null", SlotAlarm.nodeAt(slots, 1200) == null)
        val b1 = SlotAlarm.nextBoundary(slots, 600)
        check("时间段边界：600 分钟后 480 分钟到 1080 切", b1 != null && b1.delayMin == 480 && b1.node == null)
        val b2 = SlotAlarm.nextBoundary(slots, 1200)
        check("时间段边界：空档 120 分钟后切到节点B", b2 != null && b2.delayMin == 120 && b2.node == "节点B")
        // 注意：时间段 end 是开区间，单段 0-1439 盖不住 1439 分钟；
        // 全天同名要用两段拼（第二段跨夜才能盖住 1439 分钟）。
        val allDay = listOf(
            AutoOps.TimeSlot(0, 1200, "节点A"),
            AutoOps.TimeSlot(1200, 600, "节点A")
        )
        check("时间段边界：全天同名就没边界", SlotAlarm.nextBoundary(allDay, 600) == null)
        check("时间段边界：没设时间段不排闹钟", SlotAlarm.nextTriggerMs(emptyList(), 600, now) == -1L)
        check(
            "时间段边界：触发时间 = 现在 + 延迟",
            SlotAlarm.nextTriggerMs(slots, 1200, now) == now + 120L * 60 * 1000L
        )

        // ============ ② 规则订阅下载任务 ============
        check(
            "规则更新：tag 解析",
            RuleUpdate.parseLatestTag("{\"tag_name\":\"202612202206\"}") == "202612202206"
        )
        check("规则更新：tag 解析失败返回 null", RuleUpdate.parseLatestTag("不是 json") == null)
        check(
            "规则更新：sha256sum 解析",
            RuleUpdate.parseSha256Sum("ab".repeat(32) + "  geosite.dat\n") == "ab".repeat(32)
        )
        check("规则更新：sha256sum 非法返回 null", RuleUpdate.parseSha256Sum("xyz geosite.dat") == null)
        val meta = RuleSources.sourceById("meta")
        val lsm = RuleSources.sourceById("loyalsoldier")
        check("规则更新：meta 要更新两个文件", RuleUpdate.plansFor(meta).size == 2)
        check("规则更新：meta 的 geoip 是 metadb", RuleUpdate.plansFor(meta)[1].name == "geoip.metadb")
        check("规则更新：Loyalsoldier 只更新 geosite", RuleUpdate.plansFor(lsm).size == 1)
        check(
            "规则更新：Loyalsoldier 没有 geoip 链接",
            lsm.geoipUrl() == null && lsm.geoipFile() == null
        )
        // 假 Fetcher：上游哈希与内容
        val geoBytes = ByteArray(200 * 1024) { (it % 251).toByte() }
        val geoSha = RuleUpdate.sha256Hex(geoBytes)
        val metaBytes = ByteArray(200 * 1024) { (it % 253).toByte() }
        val metaSha = RuleUpdate.sha256Hex(metaBytes)
        val fakeFetcher = object : RuleUpdate.Fetcher {
            var downloads = 0
            override fun getText(url: String): String? {
                return when {
                    url.contains("api.github.com") -> "{\"tag_name\":\"202612210000\"}"
                    url.endsWith("geosite.dat.sha256sum") -> geoSha + "  geosite.dat\n"
                    url.endsWith("geoip.metadb.sha256sum") -> metaSha + "  geoip.metadb\n"
                    else -> null
                }
            }

            override fun getBytes(url: String): ByteArray? {
                downloads++
                return when {
                    url.endsWith("geosite.dat") -> geoBytes
                    url.endsWith("geoip.metadb") -> metaBytes
                    else -> null
                }
            }
        }
        // 没到检查时间：跳过
        val skip = RuleUpdate.update(
            meta, dir, null, now - 1000L, now, fakeFetcher
        )
        check("规则更新：没到 24 小时跳过", skip.status == RuleUpdate.Status.SKIPPED_NOT_DUE)
        // 本地已是最新：不下载
        File(dir, "geosite.dat").writeBytes(geoBytes)
        File(dir, "geoip.metadb").writeBytes(metaBytes)
        val upToDate = RuleUpdate.update(meta, dir, null, 0L, now, fakeFetcher)
        check("规则更新：哈希一致判定最新", upToDate.status == RuleUpdate.Status.UP_TO_DATE)
        check("规则更新：最新时不下载", fakeFetcher.downloads == 0)
        // 本地旧了：下载并替换
        File(dir, "geosite.dat").writeBytes(ByteArray(200 * 1024) { 7 })
        val updated = RuleUpdate.update(meta, dir, null, 0L, now, fakeFetcher)
        check("规则更新：旧文件被更新", updated.status == RuleUpdate.Status.UPDATED)
        check(
            "规则更新：替换后哈希与上游一致",
            RuleUpdate.sha256Hex(File(dir, "geosite.dat")) == geoSha
        )
        check("规则更新：没留下 .tmp 临时文件", !File(dir, "geosite.dat.tmp").exists())
        // Loyalsoldier：tag 没变直接判定最新
        val lsmUpToDate = RuleUpdate.update(
            lsm, dir, "202612202206", 0L, now,
            object : RuleUpdate.Fetcher {
                override fun getText(url: String): String? {
                    return if (url.contains("api.github.com")) {
                        "{\"tag_name\":\"202612202206\"}"
                    } else null
                }

                override fun getBytes(url: String): ByteArray? = null
            }
        )
        check("规则更新：Loyalsoldier tag 不变直接最新", lsmUpToDate.status == RuleUpdate.Status.UP_TO_DATE)
        // 下载哈希对不上：失败 + 旧文件保留
        val badFetcher = object : RuleUpdate.Fetcher {
            override fun getText(url: String): String? {
                return when {
                    url.contains("api.github.com") -> "{\"tag_name\":\"202612210000\"}"
                    url.endsWith("geosite.dat.sha256sum") -> geoSha + "  geosite.dat\n"
                    url.endsWith("geoip.metadb.sha256sum") -> metaSha + "  geoip.metadb\n"
                    else -> null
                }
            }

            override fun getBytes(url: String): ByteArray? {
                return ByteArray(200 * 1024) { 9 } // 内容与哈希不符
            }
        }
        File(dir, "geosite.dat").writeBytes(ByteArray(200 * 1024) { 7 })
        val beforeBad = File(dir, "geosite.dat").readBytes()
        val badResult = RuleUpdate.update(meta, dir, null, 0L, now, badFetcher)
        check("规则更新：哈希对不上判失败", badResult.status == RuleUpdate.Status.FAILED)
        check(
            "规则更新：失败时旧文件保留",
            File(dir, "geosite.dat").readBytes().contentEquals(beforeBad)
        )
        // 拿不到 tag：失败
        val noTag = RuleUpdate.update(
            meta, dir, null, 0L, now,
            object : RuleUpdate.Fetcher {
                override fun getText(url: String): String? = null
                override fun getBytes(url: String): ByteArray? = null
            }
        )
        check("规则更新：拿不到 tag 判失败", noTag.status == RuleUpdate.Status.FAILED)
        // 重试间隔：指数退避
        check("规则更新：重试间隔 1 秒起", AutoOps.retryDelayMs(1) == 1000L)
        check("规则更新：重试间隔翻倍", AutoOps.retryDelayMs(2) == 2000L)
        check("规则更新：最多重试 5 次", AutoOps.canRetry(5) == false && AutoOps.canRetry(4))

        // ============ ③ WebDAV 上传/下载 ============
        val syncJson = "{\"subs\":[{\"name\":\"订阅1\",\"url\":\"https://example.com/sub\"}],\"settings\":{\"mode\":\"rule\"}}"
        val syncPass = "同步密码123"
        check("WebDAV：http 地址拒绝", SyncShare.validateWebdav("http://x", "u", "p").isNotEmpty())
        check("WebDAV：https 地址通过", SyncShare.validateWebdav("https://dav.example.com", "u", "p").isEmpty())
        check(
            "WebDAV：认证头格式",
            WebdavSync.basicAuthHeader("user", "pass") ==
                "Basic " + java.util.Base64.getEncoder()
                .encodeToString("user:pass".toByteArray(Charsets.UTF_8))
        )
        // 假 Transport：内存里的 WebDAV 服务器
        val store = HashMap<String, ByteArray>()
        val memTransport = object : WebdavSync.Transport {
            var puts = 0
            override fun put(url: String, bytes: ByteArray, user: String, password: String): Int {
                puts++
                store[url] = bytes
                return 201
            }

            override fun get(url: String, user: String, password: String): ByteArray? {
                return store[url]
            }
        }
        val upOk = WebdavSync.upload(
            memTransport, "https://dav.example.com", "u", "p", syncJson, syncPass
        )
        check("WebDAV：上传成功并校验通过", upOk.ok)
        val downOk = WebdavSync.download(
            memTransport, "https://dav.example.com", "u", "p", syncPass
        )
        check("WebDAV：下载成功", downOk.ok && downOk.json == syncJson)
        val downWrongPass = WebdavSync.download(
            memTransport, "https://dav.example.com", "u", "p", "错密码"
        )
        check("WebDAV：同步密码不对明确报错", !downWrongPass.ok && downWrongPass.message.contains("密码"))
        // 服务器一直 500：重试 3 次后失败
        val failTransport = object : WebdavSync.Transport {
            var puts = 0
            override fun put(url: String, bytes: ByteArray, user: String, password: String): Int {
                puts++
                return 500
            }

            override fun get(url: String, user: String, password: String): ByteArray? = null
        }
        val upFail = WebdavSync.upload(
            failTransport, "https://dav.example.com", "u", "p", syncJson, syncPass
        )
        check("WebDAV：服务器 500 时重试后失败", !upFail.ok && upFail.message.contains("500"))
        check("WebDAV：失败重试共 3 次", failTransport.puts == 3)
        // 云端是坏内容：下载后校验拒绝
        val badStore = object : WebdavSync.Transport {
            override fun put(url: String, bytes: ByteArray, user: String, password: String): Int = 201
            override fun get(url: String, user: String, password: String): ByteArray? {
                return SyncShare.encryptPayload("不是同步数据", syncPass)
                    .toByteArray(Charsets.UTF_8)
            }
        }
        val downBad = WebdavSync.download(
            badStore, "https://dav.example.com", "u", "p", syncPass
        )
        check("WebDAV：云端内容不对拒绝覆盖", !downBad.ok)
        // 真传输回环测试：本地起一个最小 WebDAV 服务器
        check("WebDAV：HttpTransport 回环 PUT/GET", webdavLoopback(syncJson, syncPass))

        // ============ ⑤ 分应用流量排行接系统 UID 统计 ============
        val usage = listOf(
            PerAppTraffic.AppUsage("com.a", "应用A", 10001, 100L, 200L),
            PerAppTraffic.AppUsage("com.b", "应用B", 10002, 5000L, 1000L),
            PerAppTraffic.AppUsage("com.c", "应用C", 10003, 0L, 0L),
            PerAppTraffic.AppUsage("com.d", "", 10004, 300L, 300L)
        )
        val ranked = PerAppTraffic.rank(usage, 10)
        check("应用排行：按总量倒序", ranked.map { it.pkg } == listOf("com.b", "com.d", "com.a"))
        check("应用排行：0 流量的不进榜", ranked.none { it.pkg == "com.c" })
        check("应用排行：limit 生效", PerAppTraffic.rank(usage, 2).size == 2)
        check(
            "应用排行：没显示名就用包名",
            ranked.first { it.pkg == "com.d" }.displayName() == "com.d"
        )
        val rankText = PerAppTraffic.rankText(ranked)
        check("应用排行：文本含应用名与流量", rankText.contains("应用B") && rankText.contains("KB"))
        check(
            "应用排行：没权限时明确提示、不编数",
            PerAppTraffic.displayText(
                PerAppTraffic.Result(PerAppTraffic.State.NO_PERMISSION, emptyList(), "")
            ).contains("用量访问权限")
        )
        check(
            "应用排行：没数据时明确说没数据",
            PerAppTraffic.displayText(
                PerAppTraffic.Result(PerAppTraffic.State.EMPTY, emptyList(), "")
            ).contains("还没产生")
        )
        check(
            "应用排行：不支持时明确说不支持",
            PerAppTraffic.displayText(
                PerAppTraffic.Result(PerAppTraffic.State.UNSUPPORTED, emptyList(), "")
            ).contains("不支持")
        )

        // ============ ⑦ iperf3 按需下载 ============
        check(
            "iperf3：下载地址是上游 gh-pages 分支的 3.22.2",
            BandwidthTest.DOWNLOAD_URL ==
                "https://raw.githubusercontent.com/davidBar-On/android-iperf3/gh-pages/libs/arm64-v8a/iperf3.22.2"
        )
        val fixture = File("test/fixtures/iperf3-3.22.2")
        if (fixture.exists()) {
            val dest = File(dir, "iperf3")
            val installed = fixture.inputStream().use { ins ->
                BandwidthTest.installFromStream(ins, dest)
            }
            check("iperf3：真文件下载后验哈希通过", installed && BandwidthTest.verifyBinary(dest))
            check("iperf3：装好后可执行", dest.canExecute())
        } else {
            println("SKIP: iperf3 真文件测试（缺 test/fixtures/iperf3-3.22.2）")
        }
        val badDest = File(dir, "iperf3-bad")
        val badInstalled = ByteArrayInputStream("假的 iperf3".toByteArray(Charsets.UTF_8)).use { ins ->
            BandwidthTest.installFromStream(ins, badDest)
        }
        check("iperf3：哈希对不上拒绝安装", !badInstalled && !badDest.exists())
        check("iperf3：空流拒绝安装", !BandwidthTest.installFromStream(null, File(dir, "iperf3-null")))

        // ============ ⑥ 内存：今日流量缓存（少读盘） ============
        val tdir = File("test/out/v235-traffic").apply { mkdirs() }
        val t0 = System.currentTimeMillis()
        TrafficStats.record(tdir, 1000L, 2000L, t0)
        val today1 = TrafficStats.today(tdir, t0)
        check("流量缓存：今日数正确", today1[0] == 1000L && today1[1] == 2000L)
        val today2 = TrafficStats.today(tdir, t0)
        check("流量缓存：两次读一致", today2[0] == 1000L && today2[1] == 2000L)
        // 强制改 mtime 让缓存失效，再记一次应反映新值
        TrafficStats.record(tdir, 1500L, 2500L, t0)
        File(tdir, TrafficStats.DAYS_FILE).setLastModified(
            System.currentTimeMillis() + 5000L
        )
        val today3 = TrafficStats.today(tdir, t0)
        check("流量缓存：记新数后缓存失效", today3[0] == 1500L && today3[1] == 2500L)
        val otherDay = TrafficStats.today(tdir, t0 + 24 * 3600 * 1000L)
        check("流量缓存：第二天是 0", otherDay[0] == 0L && otherDay[1] == 0L)

        println("TOTAL PASSED: $passed")
        println("TOTAL FAILED: $failed")
        if (failed > 0) throw RuntimeException("$failed 项失败")
    }

    /**
     * 最小 WebDAV 服务器（回环真连）：PUT 存起来返回 201，
     * GET 原样返回；Authorization 不是 Basic 就返回 401。
     * 只给单测用，跑完就关。
     */
    private fun webdavLoopback(syncJson: String, syncPass: String): Boolean {
        var server: ServerSocket? = null
        return try {
            server = ServerSocket(0)
            server.soTimeout = 10000
            val port = server.localPort
            val stored = HashMap<String, ByteArray>()
            val serverThread = Thread {
                try {
                    repeat(4) {
                        val sock: Socket = server!!.accept()
                        sock.soTimeout = 5000
                        try {
                            // 注意：不能用 BufferedReader 读请求头——它会把
                            // body 一起缓冲走，后面再从流里读 body 就读不到了。
                            // 直接从原始流按字节读到 \r\n\r\n，再按 Content-Length 读 body。
                            val ins = sock.getInputStream()
                            val headerBytes = ByteArrayOutputStream()
                            var prev = 0
                            var cur: Int
                            var found = false
                            while (ins.read().also { cur = it } != -1) {
                                headerBytes.write(cur)
                                if (prev == '\r'.code && cur == '\n'.code) {
                                    val h = headerBytes.toString(Charsets.UTF_8.name())
                                    if (h.endsWith("\r\n\r\n")) { found = true; break }
                                }
                                // 连续两个 \r\n 即空行：用最后 4 字节判断更简单，这里
                                // 靠 headerBytes 尾部是否以 \r\n\r\n 结尾（上面已判）
                                prev = cur
                            }
                            if (!found) return@repeat
                            val headerText = headerBytes.toString(Charsets.UTF_8.name())
                            val requestLine = headerText.lineSequence().firstOrNull() ?: ""
                            val parts = requestLine.split(" ")
                            val method = parts.getOrNull(0) ?: ""
                            val path = parts.getOrNull(1) ?: "/"
                            var contentLength = 0
                            var authed = false
                            for (h in headerText.lines()) {
                                if (h.startsWith("Content-Length:", ignoreCase = true)) {
                                    contentLength = h.substringAfter(":").trim().toIntOrNull() ?: 0
                                }
                                if (h.startsWith("Authorization:", ignoreCase = true) &&
                                    h.contains("Basic ")
                                ) authed = true
                            }
                            val body = ByteArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val n = ins.read(body, read, contentLength - read)
                                if (n < 0) break
                                read += n
                            }
                            val out = sock.getOutputStream()
                            if (!authed) {
                                out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                            } else if (method == "PUT") {
                                stored[path] = body.copyOf(read)
                                out.write("HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                            } else {
                                val data = stored[path]
                                if (data == null) {
                                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                                } else {
                                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + data.size + "\r\n\r\n").toByteArray(StandardCharsets.UTF_8))
                                    out.write(data)
                                }
                            }
                            out.flush()
                        } catch (ignored: Exception) {
                        } finally {
                            try { sock.close() } catch (ignored: Exception) { }
                        }
                    }
                } catch (ignored: Exception) {
                }
            }
            serverThread.isDaemon = true
            serverThread.start()
            val base = "http://127.0.0.1:" + port
            // 注意：这里直接测 HttpTransport，不走 WebdavSync.upload/download——
            // 后者要求 https（SyncShare.validateWebdav），回环测试服务器没有 TLS；
            // 真机上的同步只走用户填的 https 地址。
            val transport = WebdavSync.HttpTransport()
            val url = base + "/" + SyncShare.SYNC_FILE
            val code = transport.put(
                url,
                SyncShare.encryptPayload(syncJson, syncPass).toByteArray(Charsets.UTF_8),
                "u", "p"
            )
            if (code != 201) return false
            val got = transport.get(url, "u", "p") ?: return false
            val plain = SyncShare.decryptPayload(String(got, Charsets.UTF_8), syncPass)
            plain == syncJson
        } catch (e: Exception) {
            println("loopback error: " + (e.message ?: e.toString()))
            false
        } finally {
            try { server?.close() } catch (ignored: Exception) { }
        }
    }
}
