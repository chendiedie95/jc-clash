package com.jcclash

/**
 * JVM 单测：核心自动更新多源回落（v2.3.8）。
 * 不依赖 Android API。
 * 覆盖：metadata 与 AAR 的源列表顺序与地址、第一源 404 回落第二源、
 * AAR 哈希对不上回落下一源、全部源失败时错误含各源原因、
 * 白名单拦截不回落、metadata 格式校验、NetGuard 新 host 放行。
 * 联网流程（CoreUpdateRunner 里逐个源真下）在真机上验证，
 * JVM 上只测纯逻辑——回落循环本身在 CoreUpdate.downloadWithFallback，
 * Runner 直接调它（与 AppUpdateRunner 调 AppUpdate.downloadWithFallback
 * 同一套写法）。
 */
object CoreUpdateTest {
    private var passed = 0

    private fun check(cond: Boolean, name: String) {
        if (!cond) throw AssertionError("FAIL: $name")
        passed++
        println("PASS: $name")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        testMetadataSources()
        testAarSources()
        testDownloadWithFallback()
        testParseMetadata()
        testNetGuardHosts()
        println("TOTAL PASSED: $passed")
    }

    // ---- metadata.json 的源：GitHub Pages → GitHub 官方 → Vercel ----

    private fun testMetadataSources() {
        val sources = CoreUpdate.metadataSources("v0.3.23")
        check(sources.size == 3, "核心更新：metadata 下载源共三个")
        check(sources[0].label == "GitHub Pages", "核心更新：metadata 第一源是 GitHub Pages")
        check(
            sources[0].url ==
                "https://chendiedie95.github.io/jcgo-downloads/" +
                "libmihomo-android-v0.3.23.metadata.json",
            "核心更新：metadata 的 GitHub Pages 地址"
        )
        check(sources[1].label == "GitHub", "核心更新：metadata 第二源是 GitHub 官方")
        check(
            sources[1].url == CoreUpdate.metadataUrl("v0.3.23"),
            "核心更新：metadata 的 GitHub 官方地址保持现有构造不变"
        )
        check(
            sources[1].url ==
                "https://github.com/oviron/libmihomo-android/releases/download/" +
                "v0.3.23/libmihomo-android-v0.3.23.metadata.json",
            "核心更新：metadata 的 GitHub 官方地址拼对了"
        )
        check(sources[2].label == "Vercel", "核心更新：metadata 第三源是 Vercel")
        check(
            sources[2].url ==
                "https://jcgo-downloads.vercel.app/" +
                "libmihomo-android-v0.3.23.metadata.json",
            "核心更新：metadata 的 Vercel 地址"
        )
        check(
            CoreUpdate.PAGES_HOST == "chendiedie95.github.io",
            "核心更新：GitHub Pages host"
        )
        check(
            CoreUpdate.VERCEL_HOST == "jcgo-downloads.vercel.app",
            "核心更新：Vercel host"
        )
        // jian.loc.cc 不进这条回落链（AAR 约 46MB，超 Pages 25MB 上限）
        check(
            sources.none { it.url.contains("jian.loc.cc") },
            "核心更新：metadata 源里没有 jian.loc.cc"
        )
    }

    // ---- AAR 的源：GitHub Pages → GitHub 官方 → Vercel ----

    private fun testAarSources() {
        val sources = CoreUpdate.aarSources("v0.3.23")
        check(sources.size == 3, "核心更新：AAR 下载源共三个")
        check(sources[0].label == "GitHub Pages", "核心更新：AAR 第一源是 GitHub Pages")
        check(
            sources[0].url ==
                "https://chendiedie95.github.io/jcgo-downloads/" +
                "libmihomo-android-v0.3.23.aar",
            "核心更新：AAR 的 GitHub Pages 地址"
        )
        check(sources[1].label == "GitHub", "核心更新：AAR 第二源是 GitHub 官方")
        check(
            sources[1].url == CoreUpdate.aarUrl("v0.3.23"),
            "核心更新：AAR 的 GitHub 官方地址保持现有构造不变"
        )
        check(
            sources[1].url ==
                "https://github.com/oviron/libmihomo-android/releases/download/" +
                "v0.3.23/libmihomo-android-v0.3.23.aar",
            "核心更新：AAR 的 GitHub 官方地址拼对了"
        )
        check(sources[2].label == "Vercel", "核心更新：AAR 第三源是 Vercel")
        check(
            sources[2].url ==
                "https://jcgo-downloads.vercel.app/libmihomo-android-v0.3.23.aar",
            "核心更新：AAR 的 Vercel 地址"
        )
        check(
            sources.none { it.url.contains("jian.loc.cc") },
            "核心更新：AAR 源里没有 jian.loc.cc"
        )
    }

    // ---- 回落：按顺序试，失败才试下一个（与 AppUpdateTest 同一套场景） ----

    private fun testDownloadWithFallback() {
        val sources = CoreUpdate.metadataSources("v0.3.23")
        // 第一源成功：只试一次，不回落
        val tried1 = ArrayList<String>()
        CoreUpdate.downloadWithFallback(sources) { src ->
            tried1.add(src.label)
        }
        check(
            tried1 == listOf("GitHub Pages"),
            "核心更新：第一源成功就不回落"
        )
        // metadata 第一源 404：回落第二源，第二源成功
        // （Runner 里非 200 抛“下载失败，HTTP 404”，这里照原样模拟）
        val tried2 = ArrayList<String>()
        CoreUpdate.downloadWithFallback(sources) { src ->
            tried2.add(src.label)
            if (src.label == "GitHub Pages") {
                throw Exception("下载失败，HTTP 404")
            }
        }
        check(
            tried2 == listOf("GitHub Pages", "GitHub"),
            "核心更新：metadata 第一源 404 回落第二源成功"
        )
        // AAR 第一源哈希对不上：回落第二源，第二源成功
        // （Runner 里哈希对不上抛“下载的文件哈希对不上，已丢弃”）
        val tried3 = ArrayList<String>()
        CoreUpdate.downloadWithFallback(CoreUpdate.aarSources("v0.3.23")) { src ->
            tried3.add(src.label)
            if (src.label == "GitHub Pages") {
                throw Exception("下载的文件哈希对不上，已丢弃")
            }
        }
        check(
            tried3 == listOf("GitHub Pages", "GitHub"),
            "核心更新：AAR 哈希对不上回落第二源成功"
        )
        // 前两个失败：回落 Vercel，Vercel 成功
        val tried4 = ArrayList<String>()
        CoreUpdate.downloadWithFallback(sources) { src ->
            tried4.add(src.label)
            if (src.label != "Vercel") throw Exception("下载失败，HTTP 500")
        }
        check(
            tried4 == listOf("GitHub Pages", "GitHub", "Vercel"),
            "核心更新：前两个失败回落 Vercel"
        )
        // 三个都失败：抛错，原因里三个源都写明
        val tried5 = ArrayList<String>()
        var msg5: String? = null
        try {
            CoreUpdate.downloadWithFallback(sources) { src ->
                tried5.add(src.label)
                when (src.label) {
                    "GitHub Pages" -> throw Exception("下载失败，HTTP 404")
                    "GitHub" -> throw Exception("下载的文件哈希对不上，已丢弃")
                    else -> throw Exception("下载失败，HTTP 502")
                }
            }
        } catch (e: Exception) {
            msg5 = e.message
        }
        check(tried5.size == 3, "核心更新：三个源都试过才报错")
        check(
            msg5 != null && msg5.contains("全部下载源都失败") &&
                msg5.contains("GitHub Pages") && msg5.contains("HTTP 404") &&
                msg5.contains("GitHub") && msg5.contains("哈希对不上") &&
                msg5.contains("Vercel") && msg5.contains("HTTP 502"),
            "核心更新：三个源都失败时错误含各源原因"
        )
        // metadata 格式不对也算该源失败、回落下一个源
        // （Runner 里 parseMetadata 为 null 抛“新版信息格式不对”）
        val tried6 = ArrayList<String>()
        CoreUpdate.downloadWithFallback(sources) { src ->
            tried6.add(src.label)
            if (src.label == "GitHub Pages") {
                throw Exception("新版信息格式不对")
            }
        }
        check(
            tried6 == listOf("GitHub Pages", "GitHub"),
            "核心更新：metadata 格式不对回落第二源"
        )
        // 白名单拦截不回落（fail-closed）
        val tried7 = ArrayList<String>()
        var blocked: Exception? = null
        try {
            CoreUpdate.downloadWithFallback(sources) { src ->
                tried7.add(src.label)
                throw NetGuard.BlockedException(src.url)
            }
        } catch (e: Exception) {
            blocked = e
        }
        check(tried7.size == 1, "核心更新：白名单拦截不回落下一源")
        check(
            blocked is NetGuard.BlockedException,
            "核心更新：白名单拦截原样抛出"
        )
    }

    // ---- metadata.json 格式校验：字段缺了或格式不对返回 null ----

    private fun testParseMetadata() {
        val good = "{" +
            "\"wrapper\":\"v0.3.23\"," +
            "\"core\":{\"version\":\"v1.19.36\"}," +
            "\"bridgeABI\":4," +
            "\"sha256\":\"" + "a".repeat(64) + "\"" +
            "}"
        val meta = CoreUpdate.parseMetadata(good)
        check(meta != null, "核心更新：格式对的 metadata 解析得出")
        check(meta?.wrapper == "v0.3.23", "核心更新：metadata 里 wrapper 读对了")
        check(meta?.coreVersion == "v1.19.36", "核心更新：metadata 里 core 版本读对了")
        check(meta?.bridgeABI == 4, "核心更新：metadata 里 bridgeABI 读对了")
        check(meta?.sha256 == "a".repeat(64), "核心更新：metadata 里 sha256 读对了")
        check(
            CoreUpdate.parseMetadata("{\"wrapper\":\"v0.3.23\"}") == null,
            "核心更新：缺字段的 metadata 解析失败"
        )
        check(
            CoreUpdate.parseMetadata("not json") == null,
            "核心更新：不是 JSON 的 metadata 解析失败"
        )
        check(
            CoreUpdate.parseMetadata("") == null,
            "核心更新：空 metadata 解析失败"
        )
        check(
            CoreUpdate.parseMetadata(
                "{\"wrapper\":\"v0.3.23\",\"core\":{\"version\":\"v1.19.36\"}," +
                    "\"bridgeABI\":\"4\",\"sha256\":\"abc\"}"
            ) == null,
            "核心更新：bridgeABI 不是数字的 metadata 解析失败"
        )
    }

    // ---- NetGuard：新镜像 host 放行，白名单说明写清多源 ----

    private fun testNetGuardHosts() {
        check(
            NetGuard.isAllowed("chendiedie95.github.io"),
            "核心更新：GitHub Pages host 在白名单里"
        )
        check(
            NetGuard.isAllowed("jcgo-downloads.vercel.app"),
            "核心更新：Vercel host 在白名单里"
        )
        check(
            NetGuard.isAllowed("github.com"),
            "核心更新：GitHub 官方 host 还在白名单里"
        )
        check(
            NetGuard.whitelistText().contains("GitHub Pages") &&
                NetGuard.whitelistText().contains("Vercel"),
            "核心更新：白名单说明写清多源回落"
        )
    }
}
