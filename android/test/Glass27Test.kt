package com.jcclash

/**
 * 2.7 苹果液态玻璃单测：GlassKit 纯 Kotlin 部分（档位填充、高光、
 * 弹簧时长与回弹参数）。用法：java -cp ... com.jcclash.Glass27Test
 */
object Glass27Test {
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

    private fun alphaOf(color: Int): Int = (color ushr 24) and 0xFF

    @JvmStatic
    fun main(args: Array<String>) {
        val light = GlassKit.Mode.LIGHT
        val full = GlassKit.Mode.FULL
        val off = GlassKit.Mode.OFF

        // 档位解析不变
        check("玻璃默认轻量", GlassKit.modeFrom(null) == light)
        check("玻璃完整档", GlassKit.modeFrom("full") == full)
        check("玻璃关", GlassKit.modeFrom("off") == off)

        // 完整档比轻量档更透（alpha 更小），关了就是不透明
        check("完整档浅色更透", alphaOf(GlassKit.cardFill(false, full)) < alphaOf(GlassKit.cardFill(false, light)))
        check("完整档深色更透", alphaOf(GlassKit.cardFill(true, full)) < alphaOf(GlassKit.cardFill(true, light)))
        check("轻量档浅色 0x8C", alphaOf(GlassKit.cardFill(false, light)) == 0x8C)
        check("轻量档深色 0x8C", alphaOf(GlassKit.cardFill(true, light)) == 0x8C)
        check("完整档浅色 0x66", alphaOf(GlassKit.cardFill(false, full)) == 0x66)
        check("关了浅色不透明", alphaOf(GlassKit.cardFill(false, off)) == 0xFF)
        check("关了深色不透明", alphaOf(GlassKit.cardFill(true, off)) == 0xFF)
        check("旧 cardFill(dark) 仍是轻量", GlassKit.cardFill(false) == GlassKit.CARD_LIGHT)

        // 顶部高光：完整档最亮，轻量次之，关了没有
        check("高光完整大于轻量", GlassKit.highlightAlpha(full) > GlassKit.highlightAlpha(light))
        check("高光轻量 0.30", GlassKit.highlightAlpha(light) == 0.30f)
        check("高光完整 0.45", GlassKit.highlightAlpha(full) == 0.45f)
        check("高光关了为 0", GlassKit.highlightAlpha(off) == 0f)
        check("高光色是白色", (GlassKit.highlightColor(light) and 0x00FFFFFF) == 0x00FFFFFF)
        check("高光色 alpha 与档位一致",
            alphaOf(GlassKit.highlightColor(full)) == (0.45f * 255).toInt())

        // 弹簧动效：时长落在 0.3–0.5s，关了不播动画
        check("弹簧轻量 300ms", GlassKit.springDurationMs(light) == 300)
        check("弹簧完整 400ms", GlassKit.springDurationMs(full) == 400)
        check("弹簧关了 0ms", GlassKit.springDurationMs(off) == 0)
        check("菜单弹出 350ms", GlassKit.MENU_MS == 350)
        check("按下 90ms", GlassKit.PRESS_MS == 90)
        check("松手回弹 300ms", GlassKit.RELEASE_MS == 300)
        check("按下缩放小于 1", GlassKit.PRESS_SCALE < 1f && GlassKit.PRESS_SCALE > 0.9f)
        check("行按压缩放 0.97", GlassKit.ROW_PRESS_SCALE == 0.97f)
        check("果冻挤压横向拉长", GlassKit.SQUASH_X > 1f)
        check("果冻挤压纵向压扁", GlassKit.SQUASH_Y < 1f)
        check("回弹张力 2.0", GlassKit.OVERSHOOT_TENSION == 2.0f)

        // 圆角：卡片 16dp，菜单/弹窗 20dp
        check("卡片圆角 16dp", GlassKit.CORNER_DP == 16)
        check("菜单圆角 20dp", GlassKit.MENU_CORNER_DP == 20)

        println("Glass27Test: passed=$passed failed=$failed")
        if (failed > 0) throw AssertionError("Glass27Test failed: $failed")
    }
}
