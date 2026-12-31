package com.jcclash

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/**
 * 主题换肤 + 液态玻璃的应用层（v2.3.4 视觉层，按 jcgo-themes-2.3.4.html
 * 与 jcgo-glass-light/dark-2.3.4.html 效果图）。
 *
 * 换肤三套（色值已落 res/colors，也进 BeautyKit.Skin 全量色板）：
 * - 清新蓝（默认）：底 #DCEBFF→#F4F8FF→#E9F6FF，主色 #2F7CF6；
 * - 樱花粉：底 #FFE9F1→#FFF5F7→#FFE4EE，主色 #EC4899；
 * - 墨绿：底 #0B1F18→#0E1F1A→#123527，主色 #34D399（深色皮肤）；
 * - 暗夜紫：底 #241645→#1A1033→#2D1B4E，主色 #A78BFA（深色皮肤）。
 *
 * 应用方式（运行时换，不用重启 Activity 就生效大半；皮肤/玻璃档位
 * 变了 MainActivity 在 onResume 里 recreate 一次，保证全量生效）：
 * - 主界面：GlassBackgroundView 画底渐变 + 三团光斑（轻量默认）；
 *   标题 “Go” 一词、状态行、选中节点描边、开关渐变都走皮肤主色；
 * - “更多”页：底渐变 + 光斑走 GlassBackgroundView，卡片按档位换玻璃
 *   （2.7：更多页与连接页也统一成液态玻璃）。
 * - 弹窗：窗口背景换玻璃卡片（圆角 20）+ 弹出果冻回弹（showGlassDialog）。
 * - 动效：按下 0.93 缩放回弹、开关翻转液态挤压、菜单 350ms 弹簧弹出，
 *   时长 0.3–0.5s，Overshoot 2.0（对标 iOS 26 spring damping 0.78 的回弹感）。
 *
 * currentAccent 是静态当前主色，NodeAdapter 读它画选中描边与徽章字色。
 */
object SkinApplier {

    /** 当前主色（默认品牌蓝），NodeAdapter 读。 */
    @JvmStatic
    var currentAccent: Int = 0xFF2F7CF6.toInt()
        private set

    @JvmStatic
    fun currentSkin(prefs: SharedPreferences): BeautyKit.Skin {
        val id = prefs.getString("skin", "blue")
        return BeautyKit.skinOrDefault(id)
    }

    @JvmStatic
    fun currentGlassMode(prefs: SharedPreferences): GlassKit.Mode {
        return GlassKit.modeFrom(prefs.getString(GlassKit.PREF_GLASS, "light"))
    }

    /** 皮肤是不是深色（墨绿/暗夜紫底是深的，文字要走亮色）。 */
    @JvmStatic
    fun skinIsDark(skin: BeautyKit.Skin): Boolean {
        return skin.id == "green" || skin.id == "purple"
    }

    /**
     * 背景用的皮肤（v2.7.2 深浅收敛）：深浅只由主题档（ThemeMode.isNight）
     * 定，皮肤只管主色。浅色档下深色皮肤（墨绿/暗夜紫）的深底渐变与
     * 深色次字不能再用，改走清新蓝的浅底渐变与浅色次字；主色
     * （accent）仍用用户选的皮肤，不动。
     */
    @JvmStatic
    fun backgroundSkin(skin: BeautyKit.Skin, dark: Boolean): BeautyKit.Skin {
        return if (!dark && skinIsDark(skin)) BeautyKit.skinOrDefault("blue") else skin
    }

    /** 底渐变 drawable（160°，三色）。 */
    @JvmStatic
    fun bgGradient(skin: BeautyKit.Skin): GradientDrawable {
        val d = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                GlassKit.parseColor(skin.bgTop, 0xFFF4F8FF.toInt()),
                GlassKit.parseColor(skin.bgMid, 0xFFF4F8FF.toInt()),
                GlassKit.parseColor(skin.bgBottom, 0xFFF4F8FF.toInt())
            )
        )
        d.gradientType = GradientDrawable.LINEAR_GRADIENT
        return d
    }

    /** 玻璃卡片 drawable（半透明填充 + 亮边 + 顶部高光 + 圆角 16，默认轻量档）。 */
    @JvmStatic
    fun glassCard(dark: Boolean): GradientDrawable {
        return glassCardBase(dark, GlassKit.Mode.LIGHT, GlassKit.CORNER_DP)
    }

    /**
     * 2.7 苹果液态玻璃卡片：底（半透明填充 + 细边）+ 顶（白高光，
     *  中部淡出），两层叠成一个 LayerDrawable；完整档更透、高光更亮，
     *  关了就是不透明素卡。圆角默认 16dp，菜单/弹窗传 20dp。
     *  不用 RenderEffect 做实时模糊（V20 老机器会掉帧），静态两层
     *  绘制就是毛玻璃，成本只是一层透明绘制。
     */
    @JvmStatic
    fun glassCard(dark: Boolean, mode: GlassKit.Mode, cornerDp: Int): android.graphics.drawable.LayerDrawable {
        val base = glassCardBase(dark, mode, cornerDp)
        val hl = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                GlassKit.highlightColor(mode),
                0x00000000,
                0x00000000
            )
        )
        hl.shape = GradientDrawable.RECTANGLE
        hl.cornerRadius = dpToPx(cornerDp.toFloat())
        val layers = android.graphics.drawable.LayerDrawable(arrayOf(base, hl))
        return layers
    }

    /** 玻璃卡片底（填充 + 细边 + 圆角），不带高光层。 */
    @JvmStatic
    fun glassCardBase(dark: Boolean, mode: GlassKit.Mode, cornerDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dpToPx(cornerDp.toFloat())
        d.setColor(GlassKit.cardFill(dark, mode))
        if (mode != GlassKit.Mode.OFF) {
            d.setStroke(dpToPx(1f).toInt(), GlassKit.cardBorder(dark))
        }
        return d
    }

    /** 关了玻璃时的素卡（不透明底 + 圆角，无高光无细边）。 */
    @JvmStatic
    fun plainCard(dark: Boolean, cornerDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dpToPx(cornerDp.toFloat())
        d.setColor(if (dark) 0xFF1A2338.toInt() else 0xFFFFFFFF.toInt())
        return d
    }

    /**
     * 给布局里打了 android:tag="glass_card" / "glass_menu" 的卡片
     * 按当前档位换背景：关 → 素卡，轻量/完整 → 对应玻璃卡片
     * （深色走深色填充，浅色走浅色填充）。XML drawable 只给了
     * 浅色玻璃，深色皮肤与完整档靠这里在运行时覆盖。
     */
    @JvmStatic
    fun applyGlassBackgrounds(root: View, dark: Boolean, mode: GlassKit.Mode) {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                applyGlassBackgrounds(root.getChildAt(i), dark, mode)
            }
        }
        when (root.tag) {
            "glass_card" -> root.background =
                if (mode == GlassKit.Mode.OFF) plainCard(dark, GlassKit.CORNER_DP)
                else glassCard(dark, mode, GlassKit.CORNER_DP)
            "glass_menu" -> root.background =
                if (mode == GlassKit.Mode.OFF) plainCard(dark, GlassKit.MENU_CORNER_DP)
                else glassCard(dark, mode, GlassKit.MENU_CORNER_DP)
        }
    }

    /**
     * 弹窗玻璃化：窗口背景换成玻璃卡片（圆角 20dp）+ 弹出时
     * 0.96→1.0 果冻回弹（300ms，Overshoot 2.0）。只改视觉，
     * 按钮、文案、回调一概不动。须在 show() 之前调（create 出
     * 来的 dialog 上调完再 show，onShow 动画才赶得上）。
     */
    @JvmStatic
    fun styleDialog(
        context: Context,
        prefs: SharedPreferences,
        dialog: android.app.AlertDialog
    ): android.app.AlertDialog {
        // v2.7.2：弹窗深浅只跟主题档走（ThemeMode.isNight），不再
        // 因为选了墨绿/暗夜紫皮肤就出深色弹窗。
        val dark = ThemeMode.isNight(context)
        val mode = currentGlassMode(prefs)
        val w = dialog.window
        if (w != null) {
            w.setBackgroundDrawable(glassCard(dark, mode, GlassKit.MENU_CORNER_DP))
            val lp = w.attributes
            lp.dimAmount = 0.4f
            w.attributes = lp
        }
        if (mode != GlassKit.Mode.OFF) {
            dialog.setOnShowListener {
                val decor = dialog.window?.decorView ?: return@setOnShowListener
                decor.scaleX = 0.96f
                decor.scaleY = 0.96f
                decor.alpha = 0f
                decor.animate()
                    .scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(GlassKit.RELEASE_MS.toLong())
                    .setInterpolator(
                        android.view.animation.OvershootInterpolator(
                            GlassKit.OVERSHOOT_TENSION
                        )
                    )
                    .start()
            }
        }
        return dialog
    }

    /** 建一个玻璃弹窗：create → 换玻璃背景 → show，一步到位。 */
    @JvmStatic
    fun showGlassDialog(
        context: Context,
        prefs: SharedPreferences,
        builder: android.app.AlertDialog.Builder
    ): android.app.AlertDialog {
        val d = builder.create()
        styleDialog(context, prefs, d)
        d.show()
        return d
    }

    /** 系统是不是深色模式（跟随系统主题时用；与 ThemeMode.isNight 同义）。 */
    @JvmStatic
    fun isSystemDark(context: Context): Boolean {
        return ThemeMode.isNight(context)
    }

    /**
     * 按下去的弹簧回弹（0.93→1.0，90ms 压下 + 300ms Overshoot 回弹，
     * 对标 union-tab-view 的 bouncy spring）。视觉反馈，不动点击逻辑。
     */
    @JvmStatic
    fun springPress(view: View) {
        view.animate().cancel()
        view.animate()
            .scaleX(GlassKit.PRESS_SCALE).scaleY(GlassKit.PRESS_SCALE)
            .setDuration(GlassKit.PRESS_MS.toLong())
            .withEndAction {
                view.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(GlassKit.RELEASE_MS.toLong())
                    .setInterpolator(
                        android.view.animation.OvershootInterpolator(
                            GlassKit.OVERSHOOT_TENSION
                        )
                    )
                    .start()
            }
            .start()
    }

    /**
     * 液态果冻挤压（开关翻转时）：先横向拉长 6% 纵向压扁 6%
     * （形变中段的液态感），再用 Overshoot 弹簧弹回 1.0。
     * 只做视觉，开关本身的状态切换不等动画。
     */
    @JvmStatic
    fun liquidSquash(view: View) {
        view.animate()
            .scaleX(GlassKit.SQUASH_X).scaleY(GlassKit.SQUASH_Y)
            .setDuration(120)
            .withEndAction {
                view.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(GlassKit.RELEASE_MS.toLong())
                    .setInterpolator(
                        android.view.animation.OvershootInterpolator(
                            GlassKit.OVERSHOOT_TENSION
                        )
                    )
                    .start()
            }
            .start()
    }

    /** 大开关开启态（椭圆渐变，主色亮→主色）。 */
    @JvmStatic
    fun switchOnDrawable(skin: BeautyKit.Skin): GradientDrawable {
        val d = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                GlassKit.parseColor(skin.accentLight, 0xFF3B8BFF.toInt()),
                GlassKit.parseColor(skin.accent, 0xFF2F7CF6.toInt())
            )
        )
        d.shape = GradientDrawable.OVAL
        d.gradientType = GradientDrawable.LINEAR_GRADIENT
        return d
    }

    /** 选中节点卡片（白底/深卡底 + 2px 主色描边 + 圆角 14，默认轻量档）。 */
    @JvmStatic
    fun selectedNodeCard(skin: BeautyKit.Skin, dark: Boolean): android.graphics.drawable.Drawable {
        return selectedNodeCard(skin, dark, GlassKit.Mode.LIGHT)
    }

    /** 选中节点卡片（玻璃档：半透明填充 + 2px 主色描边 + 顶部高光；关了：素卡 + 主色描边）。 */
    @JvmStatic
    fun selectedNodeCard(
        skin: BeautyKit.Skin,
        dark: Boolean,
        mode: GlassKit.Mode
    ): android.graphics.drawable.Drawable {
        val accent = GlassKit.parseColor(skin.accent, 0xFF2F7CF6.toInt())
        val base = GradientDrawable()
        base.shape = GradientDrawable.RECTANGLE
        base.cornerRadius = dpToPx(14f)
        base.setColor(
            if (mode == GlassKit.Mode.OFF) {
                if (dark) 0xFF1A2338.toInt()
                else GlassKit.parseColor(skin.cardBg, 0xFFFFFFFF.toInt())
            } else {
                GlassKit.cardFill(dark, mode)
            }
        )
        base.setStroke(dpToPx(2f).toInt(), accent)
        if (mode == GlassKit.Mode.OFF) return base
        val hl = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(GlassKit.highlightColor(mode), 0x00000000, 0x00000000)
        )
        hl.shape = GradientDrawable.RECTANGLE
        hl.cornerRadius = dpToPx(14f)
        return android.graphics.drawable.LayerDrawable(arrayOf(base, hl))
    }

    /** 普通节点卡片（玻璃模式下半透明，普通模式下白底/深卡底）。 */
    @JvmStatic
    fun nodeCard(skin: BeautyKit.Skin, dark: Boolean, glass: Boolean): GradientDrawable {
        return nodeCardBase(skin, dark, glass, if (glass) GlassKit.Mode.LIGHT else GlassKit.Mode.OFF)
    }

    /** 普通节点卡片（按档位：玻璃档半透明 + 细边 + 高光，关了素卡 + 浅灰边）。 */
    @JvmStatic
    fun nodeCard(
        skin: BeautyKit.Skin,
        dark: Boolean,
        glass: Boolean,
        mode: GlassKit.Mode
    ): android.graphics.drawable.Drawable {
        val base = nodeCardBase(skin, dark, glass, mode)
        if (!glass || mode == GlassKit.Mode.OFF) return base
        val hl = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(GlassKit.highlightColor(mode), 0x00000000, 0x00000000)
        )
        hl.shape = GradientDrawable.RECTANGLE
        hl.cornerRadius = dpToPx(14f)
        return android.graphics.drawable.LayerDrawable(arrayOf(base, hl))
    }

    private fun nodeCardBase(
        skin: BeautyKit.Skin,
        dark: Boolean,
        glass: Boolean,
        mode: GlassKit.Mode
    ): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dpToPx(14f)
        d.setColor(
            if (glass) GlassKit.cardFill(dark, mode)
            else if (dark) 0xFF1A2338.toInt()
            else GlassKit.parseColor(skin.cardBg, 0xFFFFFFFF.toInt())
        )
        if (glass) d.setStroke(dpToPx(1f).toInt(), GlassKit.cardBorder(dark))
        else d.setStroke(dpToPx(1f).toInt(), 0xFFEEF2F9.toInt())
        return d
    }

    private var density = 0f

    private fun dpToPx(dp: Float): Float {
        if (density <= 0f) density = 2.5f // 兜底密度，未设时按 2.5 估
        return dp * density
    }

    /**
     * 主界面应用皮肤 + 玻璃。
     * @param root 主界面根 FrameLayout（第一个子 View 应是 GlassBackgroundView）
     * @param titleGo 标题 “Go” 一词的 TextView
     * @param subtitle 副标题 TextView
     * @param switchView 大开关容器（开启态背景在 refreshState 里刷，
     *   这里只记皮肤，真正换背景由 MainActivity 在 setSwitchOn 时调用
     *   [switchOnDrawable]）
     */
    @JvmStatic
    fun applyMain(
        context: Context,
        prefs: SharedPreferences,
        root: ViewGroup,
        titleGo: TextView?,
        subtitle: TextView?,
        darkMode: Boolean
    ) {
        density = context.resources.displayMetrics.density
        val skin = currentSkin(prefs)
        val glass = currentGlassMode(prefs)
        // v2.7.2：深浅只由调用方传进来的主题档（darkMode）定，皮肤不再
        // 参与深浅判定；底渐变与次字色走 backgroundSkin（浅色档 + 深色
        // 皮肤时改走清新蓝浅底），主色仍用用户选的皮肤。
        val dark = darkMode
        val bgSkin = backgroundSkin(skin, dark)
        currentAccent = GlassKit.parseColor(skin.accent, 0xFF2F7CF6.toInt())
        // 背景层：玻璃开时画渐变 + 光斑，关时画纯底色
        val bg = root.getChildAt(0)
        if (bg is GlassBackgroundView) {
            bg.mode = glass
            bg.dark = dark
            bg.bgColors = intArrayOf(
                GlassKit.parseColor(bgSkin.bgTop, 0xFFDCEBFF.toInt()),
                GlassKit.parseColor(bgSkin.bgMid, 0xFFF4F8FF.toInt()),
                GlassKit.parseColor(bgSkin.bgBottom, 0xFFE9F6FF.toInt())
            )
            bg.invalidate()
        } else {
            root.background = bgGradient(bgSkin)
        }
        // 标题 “Go” 一词走主色，副标题走次字色
        titleGo?.setTextColor(currentAccent)
        subtitle?.setTextColor(
            GlassKit.parseColor(bgSkin.secondary, 0xFF5A6B85.toInt())
        )
        // 2.7：打了 glass_card / glass_menu tag 的卡片（流量卡片、订阅菜单、
        // 更新横幅）按档位换玻璃背景；XML 只给了浅色玻璃，深色与完整档靠这里覆盖
        applyGlassBackgrounds(root, dark, glass)
    }

    /** “更多”页：底渐变 + 光斑走 GlassBackgroundView，卡片按档位换玻璃。 */
    @JvmStatic
    fun applyMore(context: Context, prefs: SharedPreferences, root: View) {
        density = context.resources.displayMetrics.density
        val skin = currentSkin(prefs)
        val glass = currentGlassMode(prefs)
        // v2.7.2：深浅只跟主题档走（ThemeMode.isNight），皮肤不再参与；
        // 底渐变走 backgroundSkin（浅色档 + 深色皮肤时改走清新蓝浅底）。
        val dark = ThemeMode.isNight(context)
        val bgSkin = backgroundSkin(skin, dark)
        currentAccent = GlassKit.parseColor(skin.accent, 0xFF2F7CF6.toInt())
        // root 是 android.R.id.content，第一层子 View 是布局根 FrameLayout
        val frame = (root as? ViewGroup)?.getChildAt(0) as? ViewGroup
        val bg = frame?.getChildAt(0)
        if (bg is GlassBackgroundView) {
            bg.mode = glass
            bg.dark = dark
            bg.bgColors = intArrayOf(
                GlassKit.parseColor(bgSkin.bgTop, 0xFFDCEBFF.toInt()),
                GlassKit.parseColor(bgSkin.bgMid, 0xFFF4F8FF.toInt()),
                GlassKit.parseColor(bgSkin.bgBottom, 0xFFE9F6FF.toInt())
            )
            bg.invalidate()
            applyGlassBackgrounds(frame, dark, glass)
        } else {
            root.background = bgGradient(bgSkin)
        }
    }

    /** 连接记录页：与更多页同一套（底渐变 + 光斑 + 玻璃卡片）。 */
    @JvmStatic
    fun applyConnections(context: Context, prefs: SharedPreferences, root: View) {
        applyMore(context, prefs, root)
    }
}
