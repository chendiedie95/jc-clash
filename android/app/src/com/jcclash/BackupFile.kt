package com.jcclash

import java.security.MessageDigest

/**
 * 配置一键备份（纯逻辑；导出/恢复的界面在 MoreActivity）。
 *
 * 设置 + 订阅 + 收藏节点打包成一个 .jcgo 文件（就是个 JSON），
 * 一键导出、一键恢复。
 * - 订阅链接里的账号密码不许明文躺在文件里：整条订阅链接用用户
 *   密码加密（BackupCrypto，AES-256），文件里只剩密文；
 * - 恢复前先校验文件完整：格式头、版本号、SHA-256 校验和、每条
 *   订阅链接能解密，任何一项不对都不恢复、提示用户（坏文件、
 *   密码不对都按这个处理）。
 * 文件结构：
 *   {"format":"jcgo-backup","version":1,"created":<毫秒>,
 *    "checksum":"<data 的 SHA-256>","data":{
 *      "settings":{"键":"值",…},
 *      "subs":[{"name":"订阅名","url":"<加密后的订阅链接>"},…]}}
 * 校验和是对 data 的规范 JSON 算的（settings 按键排序、字段顺序
 * 固定），恢复时按同样规则重建再比对。
 * settings 的值统一存字符串（调用方按各键的类型自己转）；
 * 收藏节点与按应用设置都在 settings 里（fav_nodes 等键）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class BackupFile private constructor() {

    /** 一条订阅（恢复后）。 */
    class Sub(
        @JvmField val name: String,
        @JvmField val url: String
    )

    /** 解析出的备份内容。 */
    class Parsed(
        @JvmField val settings: Map<String, String>,
        @JvmField val subs: List<Sub>
    )

    companion object {
        /** 文件格式头。 */
        const val FORMAT = "jcgo-backup"

        /** 文件格式版本。 */
        const val VERSION = 1

        /** 备份文件后缀。 */
        const val EXT = ".jcgo"

        /**
         * 打包成备份文件文本。settings 是“键 → 字符串值”，subs 是
         * 订阅（链接原文，导出时这里加密）。
         */
        @JvmStatic
        fun build(
            settings: Map<String, String>,
            subs: List<Sub>,
            password: String,
            nowMs: Long
        ): String {
            val encSubs = subs.map {
                Sub(it.name, BackupCrypto.encrypt(it.url, password))
            }
            val dataJson = canonicalDataJson(settings, encSubs)
            val checksum = sha256Hex(dataJson.toByteArray(Charsets.UTF_8)) ?: ""
            return "{\"format\":\"" + FORMAT + "\",\"version\":" + VERSION +
                ",\"created\":" + nowMs +
                ",\"checksum\":\"" + checksum + "\",\"data\":" + dataJson + "}"
        }

        /**
         * 解析并校验备份文件：格式头、版本号、校验和、每条订阅链接
         * 解密，任何一项不对就抛异常（调用方按异常信息提示用户，
         * 不恢复任何内容）。
         */
        @JvmStatic
        @Throws(Exception::class)
        fun parse(text: String, password: String): Parsed {
            if (text.length > 1_000_000) throw Exception("文件太大，不是有效的备份文件")
            val root = Json.obj(Json.parse(text)) ?: throw Exception("文件损坏：不是有效的备份文件")
            if (Json.str(root, "format", "") != FORMAT) {
                throw Exception("文件损坏：不是 JCGo 备份文件")
            }
            if (Json.num(root, "version", 0) != VERSION.toLong()) {
                throw Exception("文件版本不对，无法恢复")
            }
            val checksum = Json.str(root, "checksum", "")
            if (checksum.isEmpty()) throw Exception("文件损坏：没有校验和")
            val data = Json.obj(root["data"]) ?: throw Exception("文件损坏：没有备份内容")
            val settings = LinkedHashMap<String, String>()
            val settingsObj = Json.obj(data["settings"])
            if (settingsObj != null) {
                for ((k, v) in settingsObj) {
                    if (v is String) settings[k] = v
                }
            }
            val encSubs = ArrayList<Sub>()
            val subsArr = Json.arr(data["subs"])
            if (subsArr != null) {
                for (o in subsArr) {
                    val m = Json.obj(o) ?: continue
                    encSubs.add(Sub(Json.str(m, "name", ""), Json.str(m, "url", "")))
                }
            }
            val rebuilt = canonicalDataJson(settings, encSubs)
            val actual = sha256Hex(rebuilt.toByteArray(Charsets.UTF_8)) ?: ""
            if (actual != checksum) throw Exception("文件损坏：校验和不对")
            val subs = ArrayList<Sub>()
            for (s in encSubs) {
                val url = BackupCrypto.decrypt(s.url, password)
                    ?: throw Exception("密码不对或文件损坏，订阅链接解不开")
                if (url.isBlank()) throw Exception("密码不对或文件损坏，订阅链接解不开")
                subs.add(Sub(s.name, url))
            }
            return Parsed(settings, subs)
        }

        /** data 的规范 JSON（settings 按键排序，字段顺序固定）。 */
        private fun canonicalDataJson(
            settings: Map<String, String>,
            subs: List<Sub>
        ): String {
            val sb = StringBuilder()
            sb.append("{\"settings\":{")
            var first = true
            for (k in settings.keys.sorted()) {
                if (!first) sb.append(",")
                first = false
                sb.append(ConfigGen.jsonQuote(k)).append(":")
                    .append(ConfigGen.jsonQuote(settings[k]))
            }
            sb.append("},\"subs\":[")
            for (i in subs.indices) {
                if (i > 0) sb.append(",")
                sb.append("{\"name\":").append(ConfigGen.jsonQuote(subs[i].name))
                    .append(",\"url\":").append(ConfigGen.jsonQuote(subs[i].url))
                    .append("}")
            }
            sb.append("]}")
            return sb.toString()
        }

        /** SHA-256（小写十六进制）。 */
        @JvmStatic
        fun sha256Hex(bytes: ByteArray): String? {
            return try {
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                val sb = StringBuilder()
                for (b in digest) sb.append("%02x".format(b.toInt() and 0xff))
                sb.toString()
            } catch (e: Exception) {
                null
            }
        }
    }
}
