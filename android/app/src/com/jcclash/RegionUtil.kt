package com.jcclash

/**
 * 按节点名识别地区（显示国旗 / 按地区筛选）。
 *
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 匹配顺序：先中文关键词（机场节点名大多是中文），再两字母国家码
 * （要求前后不是字母数字，避免 US 匹配到 MUSIC 这类误伤）。
 * 认不出来返回 null，界面不显示旗帜、不参与地区筛选。
 *
 * 由 RegionUtil.java 迁移而来：类名、包名、公开接口不变。
 * Region 的字段加了 @JvmField：Java 调用方直接读 r.code / r.flag / r.label。
 */
class RegionUtil private constructor() {

    class Region(
        /** 两字母国家码，如 US。 */
        @JvmField val code: String,
        /** 国旗 emoji，如 🇺🇸。 */
        @JvmField val flag: String,
        /** 中文名，如 美国。 */
        @JvmField val label: String
    )

    companion object {
        private val REGIONS = arrayOf(
            Region("HK", "🇭🇰", "香港"),
            Region("TW", "🇹🇼", "台湾"),
            Region("JP", "🇯🇵", "日本"),
            Region("KR", "🇰🇷", "韩国"),
            Region("US", "🇺🇸", "美国"),
            Region("SG", "🇸🇬", "新加坡"),
            Region("GB", "🇬🇧", "英国"),
            Region("DE", "🇩🇪", "德国"),
            Region("FR", "🇫🇷", "法国"),
            Region("CA", "🇨🇦", "加拿大"),
            Region("AU", "🇦🇺", "澳大利亚"),
            Region("RU", "🇷🇺", "俄罗斯"),
            Region("NL", "🇳🇱", "荷兰"),
            Region("TR", "🇹🇷", "土耳其"),
            Region("IN", "🇮🇳", "印度"),
            Region("MY", "🇲🇾", "马来西亚"),
            Region("TH", "🇹🇭", "泰国"),
            Region("VN", "🇻🇳", "越南"),
            Region("ID", "🇮🇩", "印尼"),
            Region("PH", "🇵🇭", "菲律宾"),
            Region("BR", "🇧🇷", "巴西"),
            Region("CH", "🇨🇭", "瑞士"),
            Region("SE", "🇸🇪", "瑞典"),
            Region("NO", "🇳🇴", "挪威"),
            Region("FI", "🇫🇮", "芬兰"),
            Region("IT", "🇮🇹", "意大利"),
            Region("ES", "🇪🇸", "西班牙"),
            Region("PL", "🇵🇱", "波兰"),
            Region("UA", "🇺🇦", "乌克兰"),
            Region("ZA", "🇿🇦", "南非"),
            Region("AE", "🇦🇪", "阿联酋"),
            Region("IL", "🇮🇱", "以色列")
        )

        /** 每个地区对应的中文关键词（与 REGIONS 一一对应）。 */
        private val KEYWORDS = arrayOf(
            arrayOf("香港"),
            arrayOf("台湾"),
            arrayOf("日本"),
            arrayOf("韩国"),
            arrayOf("美国"),
            arrayOf("新加坡"),
            arrayOf("英国", "伦敦"),
            arrayOf("德国"),
            arrayOf("法国"),
            arrayOf("加拿大"),
            arrayOf("澳大利亚", "澳洲"),
            arrayOf("俄罗斯"),
            arrayOf("荷兰"),
            arrayOf("土耳其"),
            arrayOf("印度"),
            arrayOf("马来西亚"),
            arrayOf("泰国"),
            arrayOf("越南"),
            arrayOf("印尼"),
            arrayOf("菲律宾"),
            arrayOf("巴西"),
            arrayOf("瑞士"),
            arrayOf("瑞典"),
            arrayOf("挪威"),
            arrayOf("芬兰"),
            arrayOf("意大利"),
            arrayOf("西班牙"),
            arrayOf("波兰"),
            arrayOf("乌克兰"),
            arrayOf("南非"),
            arrayOf("阿联酋", "迪拜"),
            arrayOf("以色列")
        )

        /** 识别节点名对应的地区，认不出来返回 null。 */
        @JvmStatic
        /**
         * 地区识别缓存（v2.7.2）：节点名 → 识别结果。订阅加载时每个
         * 节点名要算一次，每秒轮询的服务器卡片也要算一次，都是重复
         * 算同一批名字；detect 是纯函数，结果与调用次数无关，缓存
         * 不改变行为。上限 512 条（订阅一般几百节点），满了整批清
         * 掉重算（极少发生，清掉也只是下次再算一遍）。
         */
        private val detectCache = LinkedHashMap<String, Region?>()
        private const val DETECT_CACHE_MAX = 512

        @JvmStatic
        fun detect(nodeName: String?): Region? {
            if (nodeName == null) return null
            synchronized(detectCache) {
                if (detectCache.containsKey(nodeName)) return detectCache[nodeName]
            }
            val r = detectUncached(nodeName)
            synchronized(detectCache) {
                if (detectCache.size >= DETECT_CACHE_MAX) detectCache.clear()
                detectCache[nodeName] = r
            }
            return r
        }

        private fun detectUncached(nodeName: String): Region? {
            for (i in REGIONS.indices) {
                for (kw in KEYWORDS[i]) {
                    if (nodeName.contains(kw)) return REGIONS[i]
                }
            }
            val upper = nodeName.uppercase()
            for (i in REGIONS.indices) {
                if (hasCodeToken(upper, REGIONS[i].code)) return REGIONS[i]
            }
            // UK 是英国的常用写法
            if (hasCodeToken(upper, "UK")) return REGIONS[6]
            return null
        }

        /** 国旗 emoji，认不出来返回空字符串。 */
        @JvmStatic
        fun flagFor(nodeName: String?): String {
            val r = detect(nodeName)
            return r?.flag ?: ""
        }

        /** 两字母国家码，认不出来返回空字符串。 */
        @JvmStatic
        fun codeFor(nodeName: String?): String {
            val r = detect(nodeName)
            return r?.code ?: ""
        }

        /** 国家码是否以独立词元出现（前后不是字母数字）。 */
        private fun hasCodeToken(upper: String, code: String): Boolean {
            var idx = upper.indexOf(code)
            while (idx >= 0) {
                val leftOk = idx == 0 || !isAsciiAlnum(upper[idx - 1])
                val end = idx + code.length
                val rightOk = end >= upper.length || !isAsciiAlnum(upper[end])
                if (leftOk && rightOk) return true
                idx = upper.indexOf(code, idx + 1)
            }
            return false
        }

        private fun isAsciiAlnum(c: Char): Boolean {
            return (c in 'A'..'Z') || (c in '0'..'9')
        }
    }
}
