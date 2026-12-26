package com.jcclash

/**
 * 美化优化（v2.3.4，纯逻辑）：
 * - 主题换肤：樱花粉、墨绿、暗夜紫，在清新蓝之外
 * - 自定义 App 图标：猫娘不同表情（icon-options/ 里已有蓝/黑/橙/粉四张）
 * - 卡片毛玻璃效果
 * - 流量数字滚动动画
 * - 空状态插画（没节点、没订阅时）
 * - 开关动画再加样式（光晕扩散之外再加几个可选）
 * - 深色模式跟日出日落（天黑自动切深色，天亮切回来）
 * - 字体大小调节
 * - 横屏 / 平板适配
 * - 无障碍支持（TalkBack 读屏、大字体）
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 * 注意：颜色值只给逻辑层用，界面实际取色仍走 res/colors.xml。
 */
class BeautyKit private constructor() {

    /** 布局桶：手机 / 平板 / 横屏。 */
    enum class LayoutBucket { PHONE, TABLET, LANDSCAPE }

    /** 一套皮肤的完整色板（底渐变三色、主字/次字、主色/亮色、卡底）。 */
    class Skin(
        val id: String, val label: String, val primary: String, val accent: String,
        /** 底渐变（上/中/下，按效果图）。 */
        val bgTop: String = "#F4F8FF",
        val bgMid: String = "#F4F8FF",
        val bgBottom: String = "#F4F8FF",
        /** 主字 / 次字。 */
        val text: String = "#222222",
        val secondary: String = "#5A6B85",
        /** 浅色主色（开关渐变上端）。 */
        val accentLight: String = "#3B8BFF",
        /** 卡片底色（不透明时用；玻璃模式下用半透明）。 */
        val cardBg: String = "#FFFFFF"
    )

    companion object {
        // ---- 主题换肤 ----

        val SKINS: List<Skin> = listOf(
            Skin("blue", "清新蓝", "#60B9ED", "#2F7CF6",
                "#DCEBFF", "#F4F8FF", "#E9F6FF", "#1F2A3D", "#5A6B85", "#3B8BFF", "#FFFFFF"),
            Skin("pink", "樱花粉", "#F7A8C4", "#EC4899",
                "#FFE9F1", "#FFF5F7", "#FFE4EE", "#4A2B3A", "#9B7B8C", "#F472B6", "#FFFFFF"),
            Skin("green", "墨绿", "#3E7C5B", "#34D399",
                "#0B1F18", "#0E1F1A", "#123527", "#E6F4EC", "#8AB5A1", "#6EE7B7", "#1A2338"),
            Skin("purple", "暗夜紫", "#9B7EDE", "#A78BFA",
                "#241645", "#1A1033", "#2D1B4E", "#EDE9FE", "#A99BC7", "#C4B5FD", "#1A2338")
        )

        @JvmStatic
        fun skinById(id: String?): Skin? {
            for (s in SKINS) if (s.id == id) return s
            return null
        }

        @JvmStatic
        fun skinOrDefault(id: String?): Skin = skinById(id) ?: SKINS[0]

        // ---- 自定义 App 图标 ----
        class IconOption(val id: String, val label: String, val file: String)

        val ICONS: List<IconOption> = listOf(
            IconOption("blue", "蓝色猫娘（默认）", "jc-icon-blue-chosen.webp"),
            IconOption("pink", "粉色猫娘", "jc-icon-pink-0-a5ec5f94-6163-4b89-8de0-3c021a97afa7.webp"),
            IconOption("orange", "橙色猫娘", "jc-icon-orange-0-aedaacbb-571c-4083-b929-7618db7b3d6c.webp"),
            IconOption("black", "黑色猫娘", "jc-icon-black-0-31e06a58-b99e-4882-9054-f6bcd20915dc.webp")
        )

        @JvmStatic
        fun iconById(id: String?): IconOption? {
            for (o in ICONS) if (o.id == id) return o
            return null
        }

        // ---- 卡片毛玻璃 ----
        class Glass(val alpha: Float, val blurPx: Int, val label: String)

        /** 轻量（默认）：半透明 + 小模糊，老机器也不卡；重度：更透 + 大模糊。 */
        @JvmStatic
        fun glassParams(heavy: Boolean): Glass {
            return if (heavy) Glass(0.35f, 24, "重度毛玻璃")
            else Glass(0.55f, 12, "轻量毛玻璃")
        }

        /** 老机器（内存 < 3GB）强制轻量，重度也不开。 */
        @JvmStatic
        fun glassEffective(heavy: Boolean, ramMb: Int): Glass {
            return glassParams(heavy && ramMb >= 3072)
        }

        // ---- 流量数字滚动动画 ----
        /** 从 from 滚到 to 的中间帧（steps 步），最后一位一定是 to。 */
        @JvmStatic
        fun rollingFrames(from: Long, to: Long, steps: Int): List<Long> {
            if (steps <= 1) return listOf(to)
            val out = ArrayList<Long>()
            for (i in 1..steps) {
                out.add(from + (to - from) * i / steps)
            }
            return out
        }

        @JvmStatic
        fun rollingText(bytes: Long): String = TrafficStats.formatBytes(bytes)

        // ---- 空状态插画 ----
        class EmptyState(val title: String, val hint: String, val art: String)

        @JvmStatic
        fun emptyState(kind: String?): EmptyState = when (kind) {
            "no_subs" -> EmptyState(
                "还没有订阅", "粘贴一条订阅链接，节点就会出现在这里", "art_empty_sub"
            )
            else -> EmptyState(
                "还没有节点", "先导入订阅，或者检查订阅是不是空的", "art_empty_nodes"
            )
        }

        // ---- 开关动画样式 ----
        val TOGGLE_ANIMS: List<String> = listOf("halo", "ripple", "scale", "none")
        val TOGGLE_ANIM_LABELS: Map<String, String> = mapOf(
            "halo" to "光晕扩散", "ripple" to "水波纹", "scale" to "缩放弹跳", "none" to "无动画"
        )

        @JvmStatic
        fun toggleAnimLabel(id: String?): String {
            return TOGGLE_ANIM_LABELS[id] ?: "光晕扩散"
        }

        @JvmStatic
        fun validToggleAnim(id: String?): Boolean = TOGGLE_ANIMS.contains(id)

        // ---- 深色模式跟日出日落 ----
        /** 天黑（< 日出或 >= 日落）返回 true 用深色；默认日出 6:00、日落 18:30。 */
        @JvmStatic
        fun shouldBeDark(nowMin: Int, sunriseMin: Int, sunsetMin: Int): Boolean {
            return nowMin < sunriseMin || nowMin >= sunsetMin
        }

        /** 按纬度粗算日出/日落（分钟）：纬度越高昼越长是夏天的近似，误差 ±30 分钟内接受。 */
        @JvmStatic
        fun approxSunTimes(lat: Double): Pair<Int, Int> {
            val adj = ((lat - 30.0) * 2.0).toInt()
            val sunrise = 360 - adj
            val sunset = 1110 + adj
            return Pair(sunrise, sunset)
        }

        // ---- 字体大小 ----
        val FONT_SCALES: Map<String, Float> = mapOf(
            "small" to 0.85f, "normal" to 1.0f, "large" to 1.15f, "xlarge" to 1.3f
        )
        val FONT_LABELS: Map<String, String> = mapOf(
            "small" to "小", "normal" to "标准", "large" to "大", "xlarge" to "特大"
        )

        @JvmStatic
        fun fontScale(id: String?): Float = FONT_SCALES[id] ?: 1.0f

        // ---- 横屏 / 平板适配 ----
        @JvmStatic
        fun layoutBucket(widthDp: Int, heightDp: Int): LayoutBucket {
            return when {
                widthDp >= 600 && heightDp >= 600 -> LayoutBucket.TABLET
                widthDp > heightDp -> LayoutBucket.LANDSCAPE
                else -> LayoutBucket.PHONE
            }
        }

        /** 节点列表列数：手机 1 列，平板 2 列，横屏 2 列。 */
        @JvmStatic
        fun nodeColumns(bucket: LayoutBucket?): Int = when (bucket) {
            LayoutBucket.TABLET, LayoutBucket.LANDSCAPE -> 2
            else -> 1
        }

        // ---- 无障碍 ----
        /** TalkBack 读屏文案：节点名 + 延迟 + 选中状态，一句话读完。 */
        @JvmStatic
        fun nodeContentDesc(name: String, delayText: String?, selected: Boolean): String {
            val d = delayText ?: "未测速"
            val sel = if (selected) "，已选中" else ""
            return "节点 " + name + "，延迟 " + d + sel
        }

        /** 最小触摸目标 48dp：小于 48 的按钮要垫大。 */
        const val MIN_TOUCH_DP = 48

        @JvmStatic
        fun touchOk(sizeDp: Int): Boolean = sizeDp >= MIN_TOUCH_DP

        /** 大字体下布局是否会溢出：字号放大 1.3 倍时，固定高度的行要能换行。 */
        @JvmStatic
        fun largeFontNeedsWrap(scale: Float): Boolean = scale >= 1.3f
    }
}
