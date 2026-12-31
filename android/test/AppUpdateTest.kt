package com.jcclash

/**
 * JVM 单测：应用内自动更新（v2.2 新功能，v2.3 加下载源与进度）。
 * 不依赖 Android API。
 * 覆盖：版本号比较、/releases/latest 跳转取 tag、APK 下载地址拼装、
 * 签名证书 SHA-256、签名一致性判定、下载源顺序与回落、下载进度。
 * 联网与安装流程（AppUpdateRunner）在真机上验证，JVM 上只测纯逻辑。
 */
object AppUpdateTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testVersionCompare()
        testIsSameVersion()
        testLatestTag()
        testApkUrl()
        testCertSha256()
        testSignaturesMatch()
        testUpdateAction()
        testCheckResultText()
        testDownloadSources()
        testDownloadWithFallback()
        testProgress()
        println("TOTAL PASSED: $passed")
    }

    // ---- 版本号比较（App 版本两段或三段） ----

    private fun testVersionCompare() {
        check(AppUpdate.isNewer("v2.3", "2.2"), "应用更新：v2.3 比 2.2 新")
        check(!AppUpdate.isNewer("v2.2", "2.2"), "应用更新：同版不算新")
        check(!AppUpdate.isNewer("v2.1", "2.2"), "应用更新：旧版不算新")
        check(AppUpdate.isNewer("v2.10", "2.9"), "应用更新：v2.10 比 v2.9 新（按数字比）")
        check(AppUpdate.isNewer("v2.2.1", "2.2"), "应用更新：v2.2.1 比 2.2 新（三段比两段）")
        check(!AppUpdate.isNewer("v2.2-rc.1", "2.2"), "应用更新：同号预发布不算新")
        check(AppUpdate.isNewer("v3.0.0", "2.2"), "应用更新：大版本算新")
        check(AppUpdate.isNewer("2.3", "2.2"), "应用更新：不带 v 前缀也能比")
        check(!AppUpdate.isNewer("vX", "2.2"), "应用更新：非法版本号不算新")
    }

    // ---- 同一版本号判定（v2.3.6：下载的 APK 版本必须与要升的 tag 对得上） ----

    private fun testIsSameVersion() {
        check(AppUpdate.isSameVersion("v2.3.6", "2.3.6"), "应用更新：v2.3.6 与 2.3.6 是同一版")
        check(AppUpdate.isSameVersion("2.3.6", "v2.3.6"), "应用更新：v 前缀有没有都一样")
        check(!AppUpdate.isSameVersion("v2.3.5", "v2.3.6"), "应用更新：旧版与新版不是同一版")
        check(!AppUpdate.isSameVersion("v2.3", "v2.3.6"), "应用更新：两段与三段不是同一版")
        check(!AppUpdate.isSameVersion("v2.3.6-rc.1", "v2.3.6"), "应用更新：预发布与正式版不是同一版")
        check(!AppUpdate.isSameVersion("vX", "v2.3.6"), "应用更新：非法版本号不算同一版")
        check(!AppUpdate.isSameVersion("", "v2.3.6"), "应用更新：空版本号不算同一版")
    }

    // ---- /releases/latest 跳转取 tag ----

    private fun testLatestTag() {
        check(
            AppUpdate.tagFromLatestLocation(
                "https://github.com/chendiedie95/jc-clash/releases/tag/v2.3"
            ) == "v2.3",
            "应用更新：从 /releases/latest 跳转取 tag"
        )
        check(
            AppUpdate.tagFromLatestLocation(
                "https://github.com/chendiedie95/jc-clash/releases/tag/v2.3.1"
            ) == "v2.3.1",
            "应用更新：三段版本号也能取 tag"
        )
        check(AppUpdate.tagFromLatestLocation(null) == null, "应用更新：跳转为空返回 null")
        check(
            AppUpdate.tagFromLatestLocation("https://example.com/x") == null,
            "应用更新：非 release 跳转返回 null"
        )
    }

    // ---- 地址拼装 ----

    private fun testApkUrl() {
        check(
            AppUpdate.latestRedirectUrl() ==
                "https://github.com/chendiedie95/jc-clash/releases/latest",
            "应用更新：最新版跳转地址"
        )
        check(
            AppUpdate.apkUrl("v2.3") ==
                "https://github.com/chendiedie95/jc-clash/releases/download/v2.3/JCGO.apk",
            "应用更新：APK 下载地址"
        )
        check(AppUpdate.APK_NAME == "JCGO.apk", "应用更新：APK 文件名")
    }

    // ---- 签名证书 SHA-256（已知向量） ----

    private fun testCertSha256() {
        check(
            AppUpdate.certSha256(ByteArray(0)) ==
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "应用更新：空字节的 SHA-256"
        )
        check(
            AppUpdate.certSha256("abc".toByteArray(Charsets.UTF_8)) ==
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            "应用更新：abc 的 SHA-256"
        )
        check(AppUpdate.certSha256(null) == null, "应用更新：null 证书返回 null")
    }

    // ---- 签名一致性判定 ----

    private fun testSignaturesMatch() {
        val a = setOf("aa11", "bb22")
        val b = setOf("bb22", "aa11")
        check(AppUpdate.signaturesMatch(a, b), "应用更新：签名相同（顺序不同）也算一致")
        check(
            AppUpdate.signaturesMatch(setOf("AA11"), setOf("aa11")),
            "应用更新：签名大小写不同也算一致"
        )
        check(
            !AppUpdate.signaturesMatch(setOf("aa11"), setOf("cc33")),
            "应用更新：签名不同拒绝安装"
        )
        check(
            !AppUpdate.signaturesMatch(emptySet(), setOf("aa11")),
            "应用更新：已装签名为空拒绝安装"
        )
        check(
            !AppUpdate.signaturesMatch(setOf("aa11"), emptySet()),
            "应用更新：下载签名为空拒绝安装"
        )
        check(
            !AppUpdate.signaturesMatch(null, setOf("aa11")),
            "应用更新：已装签名读不到拒绝安装"
        )
        check(
            !AppUpdate.signaturesMatch(setOf("aa11"), null),
            "应用更新：下载签名读不到拒绝安装"
        )
    }

    // ---- 更新横幅决策（v2.2.1：Wi-Fi 自动下好，装时再问） ----

    private fun testUpdateAction() {
        // 没新版 / 已点以后再说 → 什么都不显示
        check(
            AppUpdate.updateAction(false, false, false, true, null) == "none",
            "更新横幅：没新版不显示"
        )
        check(
            AppUpdate.updateAction(true, true, false, true, null) == "none",
            "更新横幅：点了以后再说不再问"
        )
        check(
            AppUpdate.updateAction(true, true, true, true, null) == "none",
            "更新横幅：以后再说优先于已下好"
        )
        // 已下好且验过签 → 横幅“已下好，点一下安装”（流量下也不重下）
        check(
            AppUpdate.updateAction(true, false, true, true, null) == "ready",
            "更新横幅：Wi-Fi 下已下好弹安装横幅"
        )
        check(
            AppUpdate.updateAction(true, false, true, false, null) == "ready",
            "更新横幅：流量下已下好也弹安装横幅，不重下"
        )
        // Wi-Fi 且非计费 → 后台自动下；流量/计费 → 弹窗问
        check(
            AppUpdate.updateAction(true, false, false, true, null) == "auto",
            "更新横幅：Wi-Fi 非计费自动下载"
        )
        check(
            AppUpdate.updateAction(true, false, false, false, null) == "ask",
            "更新横幅：流量下先弹窗问，不自动下"
        )
        // 下载/验签失败 → 横幅明说原因，不提示安装
        check(
            AppUpdate.updateAction(
                true, false, false, true, "下载的 APK 签名与已装 App 不一致，已拒绝安装"
            ) == "fail:下载的 APK 签名与已装 App 不一致，已拒绝安装",
            "更新横幅：验签失败不提示安装，只显示原因"
        )
        check(
            AppUpdate.updateAction(true, false, false, true, "下载失败，HTTP 404")
                .startsWith("fail:"),
            "更新横幅：下载失败不提示安装，只显示原因"
        )
        check(
            AppUpdate.updateAction(true, false, false, false, "下载失败，HTTP 404")
                .startsWith("fail:"),
            "更新横幅：流量下下载失败也不提示安装"
        )
        // 已下好优先于失败（失败是上一版的残留）
        check(
            AppUpdate.updateAction(true, false, true, true, "下载失败，HTTP 404") == "ready",
            "更新横幅：已下好优先于失败原因"
        )
    }

    // ---- 检查结果文案（v2.7.1：手动检查必须每次给明确结果） ----

    private fun testCheckResultText() {
        check(
            AppUpdate.checkResultText("latest", "v2.7.2", null) == "已是最新版 v2.7.2",
            "更新检查：已是最新版要带版本号明说"
        )
        check(
            AppUpdate.checkResultText("new", "v2.7.2", null) == "发现新版本 v2.7.2",
            "更新检查：有新版要带 tag 明说"
        )
        check(
            AppUpdate.checkResultText("new", null, null) == "发现新版本",
            "更新检查：有新版但没拿到 tag 也不许空着"
        )
        check(
            AppUpdate.checkResultText("error", null, "没拿到最新版本号") ==
                "检查更新失败：没拿到最新版本号",
            "更新检查：失败要明说原因"
        )
        check(
            AppUpdate.checkResultText("error", null, null) == "检查更新失败：未知原因",
            "更新检查：失败没原因也要给一句话"
        )
        check(
            AppUpdate.checkResultText("weird", null, "超时") == "检查更新失败：超时",
            "更新检查：未知状态按失败处理"
        )
    }

    // ---- 下载源：jsDelivr @master → jsDelivr @tag → 自己域名 → GitHub（v2.3.1） ----

    private fun testDownloadSources() {
        check(
            AppUpdate.jsdelivrUrl("v2.3") ==
                "https://cdn.jsdelivr.net/gh/chendiedie95/jc-clash-releases@v2.3/JCGO.apk",
            "应用更新：jsDelivr APK 地址（tag 进版本号）"
        )
        check(AppUpdate.JSDELIVR_HOST == "cdn.jsdelivr.net", "应用更新：jsDelivr host")
        check(
            AppUpdate.OWN_APK_URL == "https://jian.loc.cc/JCGO.apk",
            "应用更新：自己域名 APK 直链"
        )
        check(AppUpdate.OWN_HOST == "jian.loc.cc", "应用更新：自己域名 host")
        val sources = AppUpdate.downloadSources("v2.3")
        check(sources.size == 4, "应用更新：下载源共四个")
        check(
            sources[0] == AppUpdate.jsdelivrUrl("master"),
            "应用更新：下载源先走 jsDelivr @master（新标签同步慢时它先顶上）"
        )
        check(
            sources[1] == AppUpdate.jsdelivrUrl("v2.3"),
            "应用更新：下载源第二是 jsDelivr @tag"
        )
        check(
            sources[2] == AppUpdate.OWN_APK_URL,
            "应用更新：下载源第三是自己域名"
        )
        check(
            sources[3] == AppUpdate.apkUrl("v2.3"),
            "应用更新：下载源最后是 GitHub"
        )
        check(
            AppUpdate.sourceLabel(AppUpdate.jsdelivrUrl("v2.3")) == "jsDelivr",
            "应用更新：jsDelivr 地址认得出"
        )
        check(
            AppUpdate.sourceLabel(AppUpdate.OWN_APK_URL) == "自己域名",
            "应用更新：自己域名地址认得出"
        )
        check(
            AppUpdate.sourceLabel(AppUpdate.apkUrl("v2.3")) == "GitHub",
            "应用更新：GitHub 地址认得出"
        )
    }

    // ---- 下载回落：按顺序试，失败才试下一个（v2.3） ----

    private fun testDownloadWithFallback() {
        // jsDelivr @master 成功：只下一次，不回落
        val tried1 = ArrayList<String>()
        AppUpdate.downloadWithFallback(AppUpdate.downloadSources("v2.3")) { url ->
            tried1.add(url)
        }
        check(
            tried1.size == 1 && tried1[0] == AppUpdate.jsdelivrUrl("master"),
            "应用更新：jsDelivr @master 成功就不回落"
        )
        // jsDelivr 失败：回落自己域名，自己域名成功
        val tried2 = ArrayList<String>()
        AppUpdate.downloadWithFallback(listOf("jsdelivr", "own", "github")) { url ->
            tried2.add(url)
            if (url == "jsdelivr") throw Exception("下载失败，HTTP 404")
        }
        check(
            tried2 == listOf("jsdelivr", "own"),
            "应用更新：jsDelivr 失败回落自己域名"
        )
        // 前两个失败：回落 GitHub，GitHub 成功
        val tried3 = ArrayList<String>()
        AppUpdate.downloadWithFallback(listOf("jsdelivr", "own", "github")) { url ->
            tried3.add(url)
            if (url != "github") throw Exception("下载失败，HTTP 500")
        }
        check(
            tried3 == listOf("jsdelivr", "own", "github"),
            "应用更新：前两个失败回落 GitHub"
        )
        // 三个都失败：抛错，原因里三个源都写明
        val tried4 = ArrayList<String>()
        var msg4: String? = null
        try {
            AppUpdate.downloadWithFallback(
                listOf(
                    AppUpdate.jsdelivrUrl("v2.3"),
                    AppUpdate.OWN_APK_URL,
                    AppUpdate.apkUrl("v2.3")
                )
            ) { url ->
                tried4.add(url)
                throw Exception("HTTP 500")
            }
        } catch (e: Exception) {
            msg4 = e.message
        }
        check(
            tried4.size == 3,
            "应用更新：三个源都试过才报错"
        )
        check(
            msg4 != null && msg4.contains("全部下载源都失败") &&
                msg4.contains("jsDelivr") && msg4.contains("自己域名") &&
                msg4.contains("GitHub"),
            "应用更新：三个源都失败时原因写清每个源"
        )
        // 白名单拦截不回落（fail-closed）
        val tried5 = ArrayList<String>()
        var blocked: Exception? = null
        try {
            AppUpdate.downloadWithFallback(listOf("own", "github")) { url ->
                tried5.add(url)
                throw NetGuard.BlockedException(url)
            }
        } catch (e: Exception) {
            blocked = e
        }
        check(tried5.size == 1, "应用更新：白名单拦截不回落 GitHub")
        check(
            blocked is NetGuard.BlockedException,
            "应用更新：白名单拦截原样抛出"
        )
        // v2.3.6：验签/版本号校验失败也算这个源失败、回落下一个源
        // （Runner 里校验在 download 动作内做，这里用抛异常模拟）
        val tried6 = ArrayList<String>()
        AppUpdate.downloadWithFallback(listOf("jsdelivr", "own", "github")) { url ->
            tried6.add(url)
            if (url == "jsdelivr") {
                throw Exception("下载的 APK 签名与已装 App 不一致，已拒绝安装")
            }
            if (url == "own") {
                throw Exception("下载的 APK 版本是 2.3.5，与要升的 v2.3.6 对不上，已拒绝安装")
            }
        }
        check(
            tried6 == listOf("jsdelivr", "own", "github"),
            "应用更新：验签失败、版本号对不上都回落下一个源"
        )
        // v2.3.6：每个源各坏一种，全部试过才报错，原因里每个源都写明
        val tried7 = ArrayList<String>()
        var msg7: String? = null
        try {
            AppUpdate.downloadWithFallback(listOf("jsdelivr", "own", "github")) { url ->
                tried7.add(url)
                when (url) {
                    "jsdelivr" -> throw Exception("下载失败，HTTP 404")
                    "own" -> throw Exception("下载的 APK 签名与已装 App 不一致，已拒绝安装")
                    else -> throw Exception("下载的 APK 版本是 2.3.5，与要升的 v2.3.6 对不上，已拒绝安装")
                }
            }
        } catch (e: Exception) {
            msg7 = e.message
        }
        check(tried7.size == 3, "应用更新：验签/版本失败也三个源都试过才报错")
        check(
            msg7 != null && msg7.contains("全部下载源都失败") &&
                msg7.contains("签名与已装 App 不一致") &&
                msg7.contains("版本是 2.3.5"),
            "应用更新：全部失败时验签与版本原因都写进报错"
        )
    }

    // ---- 下载进度：百分比与 MB 文案（v2.3） ----

    private fun testProgress() {
        check(
            AppUpdate.progressPercent(0, 20_971_520) == 0,
            "应用更新：进度 0 字节是 0%"
        )
        check(
            AppUpdate.progressPercent(10_485_760, 20_971_520) == 50,
            "应用更新：进度一半是 50%"
        )
        check(
            AppUpdate.progressPercent(9_437_184, 20_971_520) == 45,
            "应用更新：进度 9MB/20MB 是 45%"
        )
        check(
            AppUpdate.progressPercent(20_971_520, 20_971_520) == 100,
            "应用更新：进度下完是 100%"
        )
        check(
            AppUpdate.progressPercent(30_000_000, 20_971_520) == 100,
            "应用更新：进度超 100% 按 100 算"
        )
        check(
            AppUpdate.progressPercent(1_000, -1) == -1,
            "应用更新：没总大小时百分比算不出"
        )
        check(
            AppUpdate.progressPercent(1_000, 0) == -1,
            "应用更新：总大小为 0 时百分比算不出"
        )
        check(AppUpdate.formatMb(0) == "0.0 MB", "应用更新：0 字节是 0.0 MB")
        check(
            AppUpdate.formatMb(1_048_576) == "1.0 MB",
            "应用更新：1MB 格式化"
        )
        check(
            AppUpdate.formatMb(1_572_864) == "1.5 MB",
            "应用更新：1.5MB 格式化"
        )
        check(
            AppUpdate.formatMb(20_971_520) == "20.0 MB",
            "应用更新：20MB 格式化"
        )
        check(
            AppUpdate.formatProgress(9_437_184, 20_971_520) ==
                "45%（9.0 MB / 20.0 MB）",
            "应用更新：有总大小时进度文案带百分比和 MB"
        )
        check(
            AppUpdate.formatProgress(9_437_184, -1) == "已下 9.0 MB",
            "应用更新：没总大小时进度文案只显示已下多少"
        )
        check(
            AppUpdate.formatProgress(20_971_520, 20_971_520) ==
                "100%（20.0 MB / 20.0 MB）",
            "应用更新：下完时进度文案是 100%"
        )
    }
}
