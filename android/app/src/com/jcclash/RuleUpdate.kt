package com.jcclash

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * 规则订阅下载任务（v2.3.5，纯逻辑；网络由 Fetcher 注入，JVM 单测用假的）：
 *
 * 之前规则订阅自动更新只有源定义（RuleSources）与“该不该查”
 * （SyncShare.shouldCheckGeo），下载任务本身没接线。现在接上：
 * 每天检查一次（SyncShare.shouldCheckGeo），按当前规则源拉最新版。
 *
 * 关键点：
 * - MetaCubeX 的 release tag 恒为 "latest"，光比 tag 永远判不出
 *   有没有新版，所以用上游公布的 .sha256sum 跟本地文件哈希比对，
 *   不一样才下载；Loyalsoldier 的 tag 是时间戳（形如 202612202206），
 *   tag 没变可以直接跳过，不用再拉哈希。
 * - 每个文件：先拉 .sha256sum → 跟本地比 → 不一样才下载正文 →
 *   下载完再验一次哈希，对不上就丢弃、旧文件原样保留；
 *   任何一步失败都保留旧缓存、不动旧文件，绝不拿半截文件顶上去。
 * - Loyalsoldier 没有 geoip.metadb（只有 geoip.dat，格式与 App
 *   用的 metadb 不一样），所以该源只更新 geosite.dat，geoip
 *   仍用 MetaCubeX 的文件，不混格式。
 * - 重试：失败重试的间隔复用 AutoOps.retryDelayMs（指数退避，
 *   最多 5 次）；重试循环在调用方（RuleUpdateService），这里
 *   一次 update() 只做一轮尝试。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class RuleUpdate private constructor() {

    /** 网络接口（调用方注入；真机用 HttpURLConnection 实现）。 */
    interface Fetcher {
        /** GET 文本（拿 tag / .sha256sum 用），失败返回 null。 */
        fun getText(url: String): String?

        /** GET 二进制（下载数据文件用），失败返回 null。 */
        fun getBytes(url: String): ByteArray?
    }

    /** 一个待更新的文件：文件名 + 下载地址 + 哈希文件地址。 */
    class FilePlan(
        @JvmField val name: String,
        @JvmField val url: String,
        @JvmField val shaUrl: String
    )

    /** 一次更新的结果。 */
    class Outcome(
        /** 状态：没到检查时间 / 已是最新 / 已更新 / 失败。 */
        @JvmField val status: Status,
        /** 中文说明（给通知 / 界面显示）。 */
        @JvmField val message: String,
        /** 这次更新了哪些文件。 */
        @JvmField val updatedFiles: List<String>,
        /** 上游最新 tag（拿到了才有，供调用方存 prefs）。 */
        @JvmField val remoteTag: String?
    )

    enum class Status { SKIPPED_NOT_DUE, UP_TO_DATE, UPDATED, FAILED }

    companion object {
        /** prefs 键：上次检查规则更新的时间（毫秒）。 */
        const val PREF_LAST_CHECK = "rule_last_check_ms"

        /** prefs 键：本地规则的版本 tag（Loyalsoldier 是时间戳，meta 是 "latest"）。 */
        const val PREF_LOCAL_TAG = "rule_local_tag"

        /** GitHub API：取某仓库的最新 release（tag 在 tag_name 字段）。 */
        @JvmStatic
        fun latestTagUrl(repo: String): String {
            return "https://api.github.com/repos/" + repo + "/releases/latest"
        }

        /** 从 releases/latest 的 JSON 里取 tag_name；拿不到返回 null。 */
        @JvmStatic
        fun parseLatestTag(json: String?): String? {
            if (json.isNullOrBlank()) return null
            return try {
                val parsed = Json.parse(json)
                val obj = Json.obj(parsed)
                val tag = Json.str(obj, "tag_name", "")
                if (tag.isEmpty()) null else tag
            } catch (e: Exception) {
                null
            }
        }

        /** .sha256sum 文件内容的第一段就是哈希（后面跟文件名）。 */
        @JvmStatic
        fun parseSha256Sum(text: String?): String? {
            if (text.isNullOrBlank()) return null
            val first = text.trim().split(Regex("\\s+")).firstOrNull() ?: return null
            return if (first.matches(Regex("[0-9a-fA-F]{64}"))) first.lowercase() else null
        }

        /** 字节数组的 SHA-256（小写 hex）。 */
        @JvmStatic
        fun sha256Hex(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }

        /** 文件的 SHA-256；文件不存在或读失败返回 null。 */
        @JvmStatic
        fun sha256Hex(file: File?): String? {
            if (file == null || !file.exists()) return null
            return try {
                val md = MessageDigest.getInstance("SHA-256")
                FileInputStream(file).use { ins ->
                    val buf = ByteArray(8192)
                    var n: Int
                    while (ins.read(buf).also { n = it } >= 0) md.update(buf, 0, n)
                }
                md.digest().joinToString("") { "%02x".format(it) }
            } catch (e: Exception) {
                null
            }
        }

        /** 该源要更新的文件清单：geosite.dat 一定有；geoip 只有 meta 有 metadb。 */
        @JvmStatic
        fun plansFor(source: RuleSources.Source): List<FilePlan> {
            val out = ArrayList<FilePlan>()
            val geositeUrl = source.geositeUrl()
            out.add(
                FilePlan(
                    SyncShare.GEOSITE_FILE,
                    geositeUrl,
                    geositeUrl + ".sha256sum"
                )
            )
            val geoipFile = source.geoipFile()
            if (geoipFile != null) {
                val url = source.geoipUrl()
                if (url != null) {
                    out.add(FilePlan(geoipFile, url, url + ".sha256sum"))
                }
            }
            return out
        }

        /**
         * 跑一次规则更新（单轮尝试，不含重试循环）：
         * 没到检查时间直接跳过；拿不到上游 tag 就失败（不动本地文件）；
         * 每个文件按“哈希比对 → 下载 → 再验哈希 → 替换”的流程走，
         * 失败的文件保留旧缓存、记进结果里。
         */
        @JvmStatic
        fun update(
            source: RuleSources.Source, homeDir: File?,
            localTag: String?, lastCheckMs: Long, nowMs: Long,
            fetcher: Fetcher
        ): Outcome {
            if (!SyncShare.shouldCheckGeo(lastCheckMs, nowMs)) {
                return Outcome(
                    Status.SKIPPED_NOT_DUE, "还没到检查时间", emptyList(), null
                )
            }
            val tag = parseLatestTag(fetcher.getText(latestTagUrl(source.repo)))
            if (tag.isNullOrBlank()) {
                return Outcome(
                    Status.FAILED, "拿不到规则源的最新版本信息，请检查网络后重试",
                    emptyList(), null
                )
            }
            // Loyalsoldier 的 tag 是时间戳：没变就不用再拉哈希，直接判定最新。
            if (source.id != "meta" && !localTag.isNullOrBlank() && localTag == tag) {
                return Outcome(Status.UP_TO_DATE, "规则已是最新（" + tag + "）", emptyList(), tag)
            }
            val updated = ArrayList<String>()
            val failed = ArrayList<String>()
            for (plan in plansFor(source)) {
                val err = updateOneFile(plan, homeDir, fetcher, updated)
                if (err != null) failed.add(plan.name + "：" + err)
            }
            if (failed.isNotEmpty()) {
                val msg = if (updated.isEmpty()) {
                    "规则更新失败（旧文件已保留）：" + failed.joinToString("；")
                } else {
                    "已更新 " + updated.joinToString("、") + "，但 " +
                        failed.joinToString("；") + "（失败的旧文件已保留）"
                }
                return Outcome(Status.FAILED, msg, updated, tag)
            }
            if (updated.isEmpty()) {
                return Outcome(Status.UP_TO_DATE, "规则已是最新（" + tag + "）", updated, tag)
            }
            return Outcome(
                Status.UPDATED,
                "规则已更新到 " + tag + "：" + updated.joinToString("、"),
                updated, tag
            )
        }

        /**
         * 更新一个文件：拉上游哈希 → 跟本地比 → 一样就跳过；
         * 不一样就下载 → 验哈希 → 写临时文件再验大小 → 替换旧文件。
         * 成功时把文件名记进 updated；失败返回中文原因（旧文件不动）。
         */
        private fun updateOneFile(
            plan: FilePlan, homeDir: File?, fetcher: Fetcher,
            updated: MutableList<String>
        ): String? {
            val target = if (homeDir == null) null else File(homeDir, plan.name)
            val remoteSha = parseSha256Sum(fetcher.getText(plan.shaUrl))
            if (remoteSha == null) return "拿不到上游哈希"
            if (target != null && GeoData.isValid(target)) {
                val localSha = sha256Hex(target)
                if (localSha != null && localSha.equals(remoteSha, ignoreCase = true)) {
                    return null // 已是最新，跳过
                }
            }
            val bytes = fetcher.getBytes(plan.url) ?: return "下载失败"
            if (!sha256Hex(bytes).equals(remoteSha, ignoreCase = true)) {
                return "下载完哈希对不上，已丢弃"
            }
            if (homeDir == null) return "没有保存目录"
            try {
                if (!homeDir.exists()) homeDir.mkdirs()
                val tmp = File(homeDir, plan.name + ".tmp")
                tmp.writeBytes(bytes)
                if (!GeoData.isValid(tmp)) {
                    tmp.delete()
                    return "下载的文件太小，疑似不完整"
                }
                if (target != null && target.exists() && !target.delete()) {
                    tmp.delete()
                    return "旧文件删不掉"
                }
                if (!tmp.renameTo(File(homeDir, plan.name))) {
                    tmp.delete()
                    return "新文件换不上去"
                }
            } catch (e: Exception) {
                return "保存失败：" + (e.message ?: e.toString())
            }
            updated.add(plan.name)
            return null
        }
    }
}
