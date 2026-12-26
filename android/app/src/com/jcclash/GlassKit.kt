package com.jcclash

/**
 * 液态玻璃（v2.3.4，视觉层，按 jcgo-glass-light/dark-2.3.4.html 效果图）。
 *
 * 效果图要素：
 * - 底：浅色 #DCEBFF→#F4F8FF→#E9F6FF 渐变，深色 #0D1420 纯色；
 * - 背景光斑：蓝（右上）、紫（左中）、绿（右下）三团模糊色块；
 * - 卡片：半透明毛玻璃——浅色 rgba(255,255,255,.55)+白边，
 *   深色 rgba(26,35,56,.55)+白 12% 边，圆角 16，带阴影与顶部高光；
 * - 开关：122px 圆，蓝渐变 + 内高光 + 外光晕三圈。
 *
 * 性能（V20 老机器）：
 * - 不用 RenderEffect 做实时背景模糊（全屏模糊每帧都重算，
 *   老机器必掉帧）；光斑用 RadialGradient 一次画好、静态，
 *   卡片只用半透明填充——视觉上就是毛玻璃，成本只是一层
 *   透明绘制；
 * - 三档：关（plain，原样）/ 轻量（默认：光斑 + 半透明卡片）/
 *   完整（光斑更浓 + 卡片更透 + 开关光晕更亮）；卡了随时关。
 *
 * 纯 Kotlin（颜色与模式判定），可在 JVM 上单测；真正画在
 * GlassBackgroundView 里。
 */
class GlassKit private constructor() {

    enum class Mode(val id: String, val label: String) {
        OFF("off", "关"),
        LIGHT("light", "轻量（默认）"),
        FULL("full", "完整")
    }

    companion object {
        /** prefs 键：液态玻璃档位。 */
        const val PREF_GLASS = "liquid_glass"

        @JvmStatic
        fun modeFrom(raw: String?): Mode = when (raw?.trim()?.lowercase()) {
            "off" -> Mode.OFF
            "full" -> Mode.FULL
            else -> Mode.LIGHT
        }

        /** 浅色卡片填充 rgba(255,255,255,.55)。 */
        @JvmField
        val CARD_LIGHT: Int = 0x8CFFFFFF.toInt()

        /** 深色卡片填充 rgba(26,35,56,.55)。 */
        @JvmField
        val CARD_DARK: Int = 0x8C1A2338.toInt()

        /** 完整档浅色卡片填充 rgba(255,255,255,.40)：更透，光斑更浓。 */
        @JvmField
        val CARD_FULL_LIGHT: Int = 0x66FFFFFF.toInt()

        /** 完整档深色卡片填充 rgba(26,35,56,.40)。 */
        @JvmField
        val CARD_FULL_DARK: Int = 0x661A2338.toInt()

        /** 液态玻璃圆角 16dp（iOS 26 玻璃卡片同款大圆角）。 */
        const val CORNER_DP: Int = 16

        /** 浮动菜单 / 弹窗圆角 20dp。 */
        const val MENU_CORNER_DP: Int = 20

        /** 弹簧动效（对标 union-tab-view 的 spring(response: 0.5,
         *  dampingFraction: 0.78) 与 bouncy 开关 spring(duration: 0.5,
         *  extraBounce: 0.05)；安卓用 OvershootInterpolator 复现果冻回弹，
         *  时长一律落在 0.3–0.5s）：按下 90ms / 松手回弹 300ms /
         *  菜单弹出 350ms / 完整档形变 400ms。 */
        const val PRESS_MS: Int = 90
        const val RELEASE_MS: Int = 300
        const val MENU_MS: Int = 350
        const val PRESS_SCALE: Float = 0.93f
        const val ROW_PRESS_SCALE: Float = 0.97f
        const val OVERSHOOT_TENSION: Float = 2.0f
        const val SQUASH_X: Float = 1.06f
        const val SQUASH_Y: Float = 0.94f

        /** 弹簧总时长（按档位：关了就 0，不播动画）。 */
        @JvmStatic
        fun springDurationMs(mode: Mode): Int = when (mode) {
            Mode.FULL -> 400
            Mode.LIGHT -> 300
            else -> 0
        }

        /** 顶部高光不透明度（轻量 .30 / 完整 .45 / 关 0）。 */
        @JvmStatic
        fun highlightAlpha(mode: Mode): Float = when (mode) {
            Mode.FULL -> 0.45f
            Mode.LIGHT -> 0.30f
            else -> 0f
        }

        /** 顶部高光色（白 + 按档位的不透明度）。 */
        @JvmStatic
        fun highlightColor(mode: Mode): Int {
            val a = (highlightAlpha(mode) * 255).toInt().coerceIn(0, 255)
            return (a shl 24) or 0x00FFFFFF
        }

        /** 浅色卡片边 rgba(255,255,255,.75)。 */
        @JvmField
        val BORDER_LIGHT: Int = 0xBFFFFFFF.toInt()

        /** 深色卡片边 rgba(255,255,255,.12)。 */
        @JvmField
        val BORDER_DARK: Int = 0x1FFFFFFF.toInt()

        /** 光斑不透明度（轻量档：蓝 .45 / 紫 .35 / 绿 .30，与效果图一致）。 */
        @JvmStatic
        fun blobAlphas(mode: Mode): FloatArray {
            return when (mode) {
                Mode.FULL -> floatArrayOf(0.6f, 0.5f, 0.45f)
                Mode.LIGHT -> floatArrayOf(0.45f, 0.35f, 0.30f)
                else -> floatArrayOf(0f, 0f, 0f)
            }
        }

        /** 卡片填充（按深色/浅色；默认轻量档）。 */
        @JvmStatic
        fun cardFill(dark: Boolean): Int = cardFill(dark, Mode.LIGHT)

        /** 卡片填充（按深色/浅色与档位：完整档更透）。 */
        @JvmStatic
        fun cardFill(dark: Boolean, mode: Mode): Int = when (mode) {
            Mode.FULL -> if (dark) CARD_FULL_DARK else CARD_FULL_LIGHT
            Mode.OFF -> if (dark) 0xFF1A2338.toInt() else 0xFFFFFFFF.toInt()
            else -> if (dark) CARD_DARK else CARD_LIGHT
        }

        /** 卡片描边（按深色/浅色）。 */
        @JvmStatic
        fun cardBorder(dark: Boolean): Int = if (dark) BORDER_DARK else BORDER_LIGHT

        /** 解析 #RRGGBB / #AARRGGBB，解析失败返回 fallback（手写，不依赖 Android）。 */
        @JvmStatic
        fun parseColor(hex: String?, fallback: Int): Int {
            if (hex.isNullOrBlank()) return fallback
            return try {
                val h = hex.trim().removePrefix("#")
                when (h.length) {
                    6 -> (0xFF000000.toInt() or h.toInt(16))
                    8 -> h.toLong(16).toInt()
                    else -> fallback
                }
            } catch (e: Exception) {
                fallback
            }
        }
    }
}
