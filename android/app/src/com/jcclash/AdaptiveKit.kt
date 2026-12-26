package com.jcclash

/**
 * 自适应与液态玻璃（v2.3.4，纯逻辑）：
 * - 测速并发自适应：网好多线程并行，网差自动减少线程，不卡死
 * - 大订阅解析加速：大订阅分块解析（SubParser 的逐行解析不动，
 *   这里只算分块策略与快速路径判定）
 * - 桌面小组件：点一下换节点 / 开关（复用 ProxyWidgetProvider；
 *   锁屏小组件不做——V20 是安卓 12，系统不支持第三方锁屏组件；
 *   锁屏组件只在安卓 16+ 上条件实现，见 LockscreenWidgetProvider）
 * - iOS 27 液态玻璃风格：半透明毛玻璃、光泽折射、悬浮感、流畅形变动画。
 *   安卓上不能直接用苹果组件，用自定义绘制参数模拟；
 *   必须可开关，默认轻量，V20 老机器上卡了能关掉。
 * 纯 Kotlin，不依赖 Android API，可在 JVM 上单测。
 */
class AdaptiveKit private constructor() {

    /** 网况。 */
    enum class NetQuality { GOOD, FAIR, POOR }

    /** 液态玻璃样式。 */
    enum class GlassStyle { OFF, LIGHT, FULL }

    companion object {
        // ---- 测速并发自适应 ----
        /** 按平均延迟 + 丢包率定网况。 */
        @JvmStatic
        fun quality(avgMs: Int, lossPct: Int): NetQuality = when {
            avgMs < 0 -> NetQuality.POOR
            avgMs <= 300 && lossPct <= 5 -> NetQuality.GOOD
            avgMs <= 800 && lossPct <= 20 -> NetQuality.FAIR
            else -> NetQuality.POOR
        }

        /** 并发线程数：网好 8、一般 4、差 2；再多会把弱网测死。 */
        @JvmStatic
        fun threadsFor(q: NetQuality?): Int = when (q) {
            NetQuality.GOOD -> 8
            NetQuality.FAIR -> 4
            else -> 2
        }

        /** 单次测速超时（毫秒）：网差时放宽到 8 秒，别一超时就判不通。 */
        @JvmStatic
        fun timeoutFor(q: NetQuality?): Int = when (q) {
            NetQuality.GOOD -> 4000
            NetQuality.FAIR -> 6000
            else -> 8000
        }

        // ---- 大订阅解析加速 ----
        /** 大订阅阈值：超过 2000 行走分块解析。 */
        const val BIG_SUB_LINES = 2000
        /** 分块大小：每块 500 行。 */
        const val PARSE_CHUNK_LINES = 500

        @JvmStatic
        fun isBigSub(lineCount: Int): Boolean = lineCount > BIG_SUB_LINES

        @JvmStatic
        fun chunkCount(lineCount: Int): Int {
            if (lineCount <= 0) return 0
            return (lineCount + PARSE_CHUNK_LINES - 1) / PARSE_CHUNK_LINES
        }

        /** 快速路径：单行 base64 订阅（无换行）先走 base64 解码，不进 YAML 解析器。 */
        @JvmStatic
        fun fastPathBase64(text: String?): Boolean {
            if (text.isNullOrBlank()) return false
            val t = text.trim()
            return !t.contains("\n") && t.length > 100 &&
                t.matches(Regex("^[A-Za-z0-9+/=_-]+$"))
        }

        // ---- 桌面小组件动作 ----
        const val WIDGET_ACTION_TOGGLE = "toggle"
        const val WIDGET_ACTION_NEXT = "next_node"
        const val WIDGET_ACTION_PREV = "prev_node"

        /** 小组件按钮 id → 动作；未知按钮返回 null（不执行）。 */
        @JvmStatic
        fun widgetAction(buttonId: String?): String? = when (buttonId) {
            "widget_root", "btn_toggle" -> WIDGET_ACTION_TOGGLE
            "btn_next" -> WIDGET_ACTION_NEXT
            "btn_prev" -> WIDGET_ACTION_PREV
            else -> null
        }

        /** 下一个节点（循环）；当前不在列表里就从第一个开始。 */
        @JvmStatic
        fun nextNode(nodes: List<String>, current: String?): String? {
            if (nodes.isEmpty()) return null
            val idx = nodes.indexOf(current)
            if (idx < 0) return nodes[0]
            return nodes[(idx + 1) % nodes.size]
        }

        @JvmStatic
        fun prevNode(nodes: List<String>, current: String?): String? {
            if (nodes.isEmpty()) return null
            val idx = nodes.indexOf(current)
            if (idx < 0) return nodes[0]
            return nodes[(idx - 1 + nodes.size) % nodes.size]
        }

        /** 锁屏小组件是否可用：安卓 16（API 36）+ 才支持第三方锁屏组件。 */
        @JvmStatic
        fun lockscreenWidgetSupported(apiLevel: Int): Boolean = apiLevel >= 36

        // ---- 液态玻璃（iOS 27 风格，安卓模拟版） ----
        /** 默认轻量（LIGHT）：半透明 + 轻微光泽，老机器也不卡；FULL 是完整版。 */
        const val DEFAULT_GLASS = "light"

        @JvmStatic
        fun glassStyleFrom(raw: String?): GlassStyle = when (raw?.trim()?.lowercase()) {
            "off", "关" -> GlassStyle.OFF
            "full", "完整" -> GlassStyle.FULL
            else -> GlassStyle.LIGHT
        }

        class GlassParams(
            val alpha: Float, val blurPx: Int,
            val highlight: Float, val cornerDp: Int, val animMs: Int
        )

        /** 样式参数：LIGHT 只开半透明 + 小圆角 + 短动画；FULL 再加光泽折射与形变。 */
        @JvmStatic
        fun glassParams(style: GlassStyle?): GlassParams = when (style) {
            GlassStyle.FULL -> GlassParams(0.45f, 20, 0.35f, 24, 300)
            GlassStyle.OFF -> GlassParams(1.0f, 0, 0f, 12, 0)
            else -> GlassParams(0.75f, 8, 0.12f, 16, 180)
        }

        /** 完整版能不能开：内存 < 4GB 或 API < 26 的老机器强制降回轻量。 */
        @JvmStatic
        fun glassEffective(style: GlassStyle?, ramMb: Int, apiLevel: Int): GlassStyle {
            if (style == GlassStyle.FULL && (ramMb < 4096 || apiLevel < 26)) {
                return GlassStyle.LIGHT
            }
            return style ?: GlassStyle.LIGHT
        }
    }
}
