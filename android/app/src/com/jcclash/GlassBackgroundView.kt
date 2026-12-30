package com.jcclash

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * 液态玻璃背景（v2.3.4 视觉层）：一层静态渐变 + 三团光斑。
 *
 * 按效果图画：
 * - 底：160° 渐变（浅色 #DCEBFF→#F4F8FF→#E9F6FF；深色 #0D1420 纯色；
 *   换肤时走皮肤的底渐变）；
 * - 光斑：右上蓝、左中紫、右下绿，三团 RadialGradient（不模糊，
 *   渐变边缘本身就是柔和的），位置与效果图一致。
 *
 * 只在 onDraw 里画一次静态内容，不开动画、不每帧重绘；
 * 尺寸变了才重算渐变（onSizeChanged 里建 shader）。
 * 关了（Mode.OFF）就画纯底色，不画光斑。
 */
class GlassBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 底渐变三色（默认清新蓝浅色）。 */
    var bgColors: IntArray = intArrayOf(
        0xFFDCEBFF.toInt(), 0xFFF4F8FF.toInt(), 0xFFE9F6FF.toInt()
    )

    /** 光斑档位（默认轻量）。 */
    var mode: GlassKit.Mode = GlassKit.Mode.LIGHT

    /** 深色底（光斑颜色不变，只底变深）。 */
    var dark: Boolean = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var bgShader: Shader? = null
    private var sheenShader: Shader? = null
    private var blobShaders: Array<Shader?> = arrayOfNulls(3)
    /** 光斑圆心与半径（cx, cy, r）：画圆不用矩形，见 onDraw。 */
    private var blobCircles: Array<FloatArray> = arrayOf(
        floatArrayOf(0f, 0f, 0f),
        floatArrayOf(0f, 0f, 0f),
        floatArrayOf(0f, 0f, 0f)
    )

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bgShader = if (dark) {
            null // 深色画纯色
        } else {
            LinearGradient(
                0f, 0f, w * 0.4f, h.toFloat(),
                bgColors, floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        // 2.7 顶部柔光（液态玻璃的光影折射感）：白光从顶边向下淡出，
        // 只占上 1/4 高，静态一次画好，不每帧重算；关了玻璃就不画
        val sheenAlpha = if (dark) 0x0D else 0x1A
        sheenShader = LinearGradient(
            0f, 0f, 0f, h * 0.25f,
            intArrayOf(
                (sheenAlpha shl 24) or 0x00FFFFFF,
                0x00000000
            ),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        // 光斑位置（按效果图比例）：右上蓝、左中紫、右下绿
        val blobs = arrayOf(
            Triple(w * 0.85f, -h * 0.05f, w * 0.34f), // 右上
            Triple(-w * 0.12f, h * 0.36f, w * 0.28f), // 左中
            Triple(w * 0.88f, h * 1.02f, w * 0.26f) // 右下
        )
        val colors = intArrayOf(
            0xFF5B9BFF.toInt(), 0xFFA78BFA.toInt(), 0xFF34D399.toInt()
        )
        val alphas = GlassKit.blobAlphas(mode)
        for (i in 0..2) {
            val (cx, cy, r) = blobs[i]
            val c = colors[i]
            val a = (alphas[i] * 255).toInt().coerceIn(0, 255)
            val center = (a shl 24) or (c and 0x00FFFFFF)
            blobShaders[i] = RadialGradient(
                cx, cy, r,
                intArrayOf(center, 0x00000000),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
            blobCircles[i] = floatArrayOf(cx, cy, r)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dark) {
            canvas.drawColor(0xFF0D1420.toInt())
        } else {
            val shader = bgShader
            if (shader != null) {
                paint.shader = shader
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                paint.shader = null
            } else {
                canvas.drawColor(bgColors[1])
            }
        }
        if (mode == GlassKit.Mode.OFF) return
        val sheen = sheenShader
        if (sheen != null) {
            paint.shader = sheen
            canvas.drawRect(0f, 0f, width.toFloat(), height * 0.25f, paint)
            paint.shader = null
        }
        // v2.7.1：光斑画圆，不画矩形。RadialGradient 配 drawRect
        // 时矩形四角在圆外、按 CLAMP 该全透明，但个别 GPU 会在
        // 矩形边与透明区交界留一条淡淡的硬边；光斑矩形一半在屏外，
        // 硬边可能落在屏边。画圆只画渐变圆本身，没有矩形边。
        for (i in 0..2) {
            val shader = blobShaders[i] ?: continue
            paint.shader = shader
            val c = blobCircles[i]
            canvas.drawCircle(c[0], c[1], c[2], paint)
            paint.shader = null
        }
    }
}
