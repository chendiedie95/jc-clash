package com.jcclash

import java.util.Base64

/**
 * 同步与分享（v2.3.4，纯逻辑）：
 * - 规则订阅自动更新：geosite / geoip（复用 GeoData 的文件校验），
 *   每天检查一次 meta-rules-dat 的最新版，有新版才下载；
 *   下载任务见 RuleUpdate（v2.3.5 已接线：RuleUpdateService 跑），
 *   本文件只留“该不该查 / 版本比较”的判定。
 * - 配置云同步：WebDAV，用户自备服务器，App 里填地址/账号/密码；
 *   密码加密存（复用 BackupCrypto），同步订阅 + 设置，不走第三方中转；
 *   上传/下载走 WebdavSync（v2.3.5 已接线：WebdavSyncRunner 跑），
 *   上传前校验、下载后校验，本文件只留校验与加解密。
 * - 诊断包一键导出：日志、配置、测速结果打一个包，可分享；
 *   打包前脱敏（UUID / 密码 / token 一律打码）
 * - 扫码分享单个节点：把一个节点生成二维码内容发给朋友
 *   （QrScan / ZXing 已有，这里只负责拼分享文本）
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class SyncShare private constructor() {

    companion object {
        // ---- 规则订阅自动更新 ----
        const val GEO_RULES_REPO = "MetaCubeX/meta-rules-dat"
        const val GEO_CHECK_INTERVAL_HOURS = 24
        const val GEOSITE_FILE = "geosite.dat"
        const val GEOIP_FILE = "geoip.metadb"

        @JvmStatic
        fun geoReleaseUrl(tag: String, file: String): String {
            return "https://github.com/" + GEO_RULES_REPO + "/releases/download/" +
                tag + "/" + file
        }

        /** 该不该检查规则更新：距上次超过 24 小时才查。 */
        @JvmStatic
        fun shouldCheckGeo(lastCheckMs: Long, nowMs: Long): Boolean {
            if (lastCheckMs <= 0L) return true
            return nowMs - lastCheckMs >= GEO_CHECK_INTERVAL_HOURS.toLong() * 3600 * 1000
        }

        /** 版本比较：remote 比 local 新才更新（形如 20261221）。 */
        @JvmStatic
        fun geoNeedsUpdate(localTag: String?, remoteTag: String?): Boolean {
            if (remoteTag.isNullOrBlank()) return false
            if (localTag.isNullOrBlank()) return true
            return remoteTag.trim() > localTag.trim()
        }

        // ---- WebDAV 云同步 ----
        /** WebDAV 地址必须是 https，防明文传密码。 */
        @JvmStatic
        fun validateWebdav(url: String?, user: String?, password: String?): List<String> {
            val errs = ArrayList<String>()
            if (url.isNullOrBlank()) errs.add("请填 WebDAV 地址")
            else if (!url.trim().startsWith("https://")) errs.add("WebDAV 地址必须是 https:// 开头")
            if (user.isNullOrBlank()) errs.add("请填 WebDAV 账号")
            if (password.isNullOrBlank()) errs.add("请填 WebDAV 密码")
            return errs
        }

        /** 同步文件名：固定一个，云端只存这一份。 */
        const val SYNC_FILE = "jcgo-sync.json"

        /** 拼同步地址：地址 + 文件名（地址末尾斜杠多一个少一个都行）。 */
        @JvmStatic
        fun syncUrl(base: String?): String? {
            if (base.isNullOrBlank()) return null
            val b = base.trim().trimEnd('/')
            return b + "/" + SYNC_FILE
        }

        /** 同步内容加密：整份 JSON 用用户设的同步密码加密后上传（复用备份的加密）。 */
        @JvmStatic
        fun encryptPayload(json: String, password: String): String {
            return BackupCrypto.encrypt(json, password)
        }

        @JvmStatic
        fun decryptPayload(encoded: String, password: String): String? {
            return BackupCrypto.decrypt(encoded, password)
        }

        /** 同步 JSON 的最小结构校验：必须含订阅与设置两段。 */
        @JvmStatic
        fun looksLikeSyncJson(json: String?): Boolean {
            if (json.isNullOrBlank()) return false
            return json.contains("\"subs\"") && json.contains("\"settings\"")
        }

        // ---- 诊断包 ----
        val DIAG_ENTRIES: List<String> = listOf(
            "config.yaml（已脱敏）", "parse.log", "测速结果", "流量统计", "应用版本"
        )

        /** 脱敏：UUID、密码、token、订阅链接里的账号密码一律打码。 */
        @JvmStatic
        fun redact(text: String?): String {
            if (text.isNullOrBlank()) return ""
            var out = text
            // UUID
            out = out.replace(
                Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"),
                "********-****-****-****-************"
            )
            // password: xxx / "password": "xxx"
            out = out.replace(Regex("(?i)(password[\"']?\\s*[:=]\\s*[\"']?)[^\"'\\s,}]+"), "$1******")
            // token: xxx
            out = out.replace(Regex("(?i)(token[\"']?\\s*[:=]\\s*[\"']?)[^\"'\\s,}]+"), "$1******")
            // 订阅链接里的 userinfo（https://user:pass@host）
            out = out.replace(Regex("(https?://)[^/@\\s]+:[^/@\\s]+@"), "$1***:***@")
            return out
        }

        @JvmStatic
        fun diagManifest(appVersion: String, entryCount: Int): String {
            return "JCGo 诊断包\n版本：" + appVersion + "\n内容：" + entryCount +
                " 项（日志、配置、测速结果）\n注意：配置里的 UUID 与密码已打码，可放心分享"
        }

        // ---- 扫码分享单个节点 ----
        /** 节点 map 拼分享 URI（vless / vmess / trojan / ss / hy2 / tuic）。 */
        @JvmStatic
        fun nodeShareUri(proxy: Map<String, Any?>?): String? {
            if (proxy == null) return null
            val type = (proxy["type"] as? String)?.lowercase() ?: return null
            val name = (proxy["name"] as? String) ?: ""
            val server = proxy["server"] as? String ?: return null
            val port = proxy["port"] ?: return null
            val frag = "#" + urlEncode(name)
            return when (type) {
                "vless" -> {
                    val uuid = proxy["uuid"] as? String ?: return null
                    "vless://" + uuid + "@" + server + ":" + port + frag
                }
                "trojan" -> {
                    val pw = proxy["password"] as? String ?: return null
                    "trojan://" + urlEncode(pw) + "@" + server + ":" + port + frag
                }
                "ss" -> {
                    val cipher = proxy["cipher"] as? String ?: return null
                    val pw = proxy["password"] as? String ?: return null
                    val raw = cipher + ":" + pw + "@" + server + ":" + port
                    "ss://" + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(raw.toByteArray(Charsets.UTF_8)) + frag
                }
                "vmess" -> {
                    val uuid = proxy["uuid"] as? String ?: return null
                    val json = "{\"v\":\"2\",\"ps\":\"" + name.replace("\"", "") +
                        "\",\"add\":\"" + server + "\",\"port\":\"" + port +
                        "\",\"id\":\"" + uuid + "\",\"aid\":\"0\",\"net\":\"tcp\",\"type\":\"none\",\"host\":\"\",\"path\":\"\",\"tls\":\"\"}"
                    "vmess://" + Base64.getEncoder().withoutPadding()
                        .encodeToString(json.toByteArray(Charsets.UTF_8))
                }
                else -> null // hy2 / tuic 等：分享码格式各家不一，暂不生成，免得发出去对方导不进
            }
        }

        /** 二维码内容太长扫不出来：超过 2000 字符就提示改用订阅分享。 */
        @JvmStatic
        fun qrTooLong(uri: String?): Boolean = (uri?.length ?: 0) > 2000

        private fun urlEncode(s: String): String {
            return try {
                java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
            } catch (ignored: Exception) {
                s
            }
        }
    }
}
