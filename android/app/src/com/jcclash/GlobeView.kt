package com.jcclash

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * 3D 地球选节点（v2.3.4 视觉层，按 jcgo-globe-2.3.4.html 效果图，
 * 纯 Canvas 画，没有 OpenGL，不吃 GPU）。
 *
 * 效果图要素：
 * - 深色星空底：渐变 #0A1120→#0D1420→#12233D + 星点；
 * - 地球 330px 圆：径向渐变（#5B9BFF 半透明 → 深蓝 → 近黑）+
 *   经纬椭圆线 + 虚线弧；
 * - 节点光点带光晕 + 标签（选中 16px 蓝、其余 12px 绿/黄/紫）；
 * - 外两圈光环；下方选中节点玻璃卡；地区 chips。
 *
 * 交互：拖动旋转（左右转 rotY、上下倾斜 ±30°），点节点切换。
 * 性能：只在拖动/点选时 invalidate，静止不重绘；星点预生成一次；
 * 经纬线按 15° 采样画折线，节点一般几十个，V20 也能扛。
 */
class GlobeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 地球上的一个节点光点。 */
    class NodeDot(
        @JvmField val name: String,
        @JvmField val lat: Double,
        @JvmField val lon: Double,
        @JvmField val color: Int,
        @JvmField var selected: Boolean = false
    )

    /** 点了节点后的回调（名字）。 */
    var onNodeTap: ((String) -> Unit)? = null

    var nodes: List<NodeDot> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    /** 当前绕 Y 轴旋转角（度），拖动改。 */
    var rotY = 0.0
        private set

    /** 倾斜角（度），-30–30，拖动改。 */
    var tilt = 0.0
        private set

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var bgShader: Shader? = null
    private var earthShader: Shader? = null
    private var centerX = 0f
    private var centerY = 0f
    private var radius = 0f

    /** 预生成的星点（x/y 0–1 比例 + 亮度）。 */
    private val stars: List<Triple<Float, Float, Float>> = run {
        val rnd = java.util.Random(20261221L)
        List(90) {
            Triple(rnd.nextFloat(), rnd.nextFloat(), 0.3f + rnd.nextFloat() * 0.7f)
        }
    }

    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bgShader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xFF0A1120.toInt(), 0xFF0D1420.toInt(), 0xFF12233D.toInt()),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        centerX = w / 2f
        centerY = h * 0.40f
        radius = minOf(w, h) * 0.36f
        earthShader = RadialGradient(
            centerX - radius * 0.3f, centerY - radius * 0.3f, radius * 1.1f,
            intArrayOf(
                0x805B9BFF.toInt(), 0xFF1B2F52.toInt(), 0xFF0A1120.toInt()
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    /** 经纬度 → 屏幕坐标（带旋转与倾斜），返回 Triple(x, y, 正面)。 */
    private fun projectScreen(lat: Double, lon: Double): Triple<Float, Float, Boolean> {
        val p = GlobeMath.project(lat, lon, rotY)
        val tiltRad = tilt * Math.PI / 180.0
        val c = cos(tiltRad)
        val s = sin(tiltRad)
        val y2 = p.y * c - p.z * s
        val z2 = p.y * s + p.z * c
        val x = (centerX + p.px * radius).toFloat()
        val y = (centerY - y2 * radius).toFloat()
        return Triple(x, y, z2 > 0)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        // 星空底
        val bg = bgShader
        if (bg != null) {
            paint.shader = bg
            canvas.drawRect(0f, 0f, w, h, paint)
            paint.shader = null
        } else {
            canvas.drawColor(0xFF0D1420.toInt())
        }
        paint.style = Paint.Style.FILL
        for ((sx, sy, a) in stars) {
            paint.color = Color.argb((a * 255).toInt(), 255, 255, 255)
            canvas.drawCircle(sx * w, sy * h, 1.5f, paint)
        }
        if (radius <= 0f) return
        // 地球本体
        val es = earthShader
        if (es != null) {
            paint.shader = es
            canvas.drawCircle(centerX, centerY, radius, paint)
            paint.shader = null
        }
        // 经纬线（只画正面一段，背面不画）
        paint.style = Paint.Style.STROKE
        paint.color = 0x40FFFFFF
        paint.strokeWidth = 1.5f
        val path = Path()
        for (lat in -60..60 step 30) {
            path.reset()
            var started = false
            for (lon in -180..180 step 15) {
                val (x, y, front) = projectScreen(lat.toDouble(), lon.toDouble())
                if (!front) {
                    started = false
                    continue
                }
                if (!started) {
                    path.moveTo(x, y)
                    started = true
                } else {
                    path.lineTo(x, y)
                }
            }
            canvas.drawPath(path, paint)
        }
        for (lon in 0..150 step 30) {
            path.reset()
            var started = false
            for (lat in -90..90 step 15) {
                val (x, y, front) = projectScreen(lat.toDouble(), lon.toDouble())
                if (!front) {
                    started = false
                    continue
                }
                if (!started) {
                    path.moveTo(x, y)
                    started = true
                } else {
                    path.lineTo(x, y)
                }
            }
            canvas.drawPath(path, paint)
        }
        // 外两圈光环 + 虚线弧
        paint.color = 0x335B9BFF
        paint.strokeWidth = 2f
        canvas.drawCircle(centerX, centerY, radius * 1.12f, paint)
        canvas.drawCircle(centerX, centerY, radius * 1.28f, paint)
        paint.pathEffect = DashPathEffect(floatArrayOf(14f, 10f), 0f)
        paint.color = 0x665B9BFF
        canvas.drawCircle(centerX, centerY, radius * 1.12f, paint)
        paint.pathEffect = null
        // 节点光点 + 标签
        for (dot in nodes) {
            val (x, y, front) = projectScreen(dot.lat, dot.lon)
            if (!front) {
                // 背面：小暗点
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(70, 255, 255, 255)
                canvas.drawCircle(x, y, 3f, paint)
                continue
            }
            // 光晕
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(60, Color.red(dot.color), Color.green(dot.color), Color.blue(dot.color))
            canvas.drawCircle(x, y, if (dot.selected) 16f else 11f, paint)
            paint.color = dot.color
            canvas.drawCircle(x, y, if (dot.selected) 7f else 5f, paint)
            // 标签
            textPaint.color = if (dot.selected) 0xFF5B9BFF.toInt() else Color.WHITE
            textPaint.textSize = if (dot.selected) 16f * resources.displayMetrics.scaledDensity
            else 12f * resources.displayMetrics.scaledDensity
            textPaint.isFakeBoldText = dot.selected
            canvas.drawText(dot.name, x + 12f, y + 5f, textPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                downX = event.x
                downY = event.y
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - lastX
                val dy = event.y - lastY
                if (Math.abs(event.x - downX) + Math.abs(event.y - downY) > 10) {
                    moved = true
                }
                rotY = (rotY + dx * 0.5) % 360.0
                tilt = (tilt + dy * 0.3).coerceIn(-30.0, 30.0)
                lastX = event.x
                lastY = event.y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) {
                    // 点选：找最近的正面节点（40px 内）
                    var best: NodeDot? = null
                    var bestDist = Float.MAX_VALUE
                    for (dot in nodes) {
                        val (x, y, front) = projectScreen(dot.lat, dot.lon)
                        if (!front) continue
                        val d = (event.x - x) * (event.x - x) + (event.y - y) * (event.y - y)
                        if (d < bestDist) {
                            bestDist = d
                            best = dot
                        }
                    }
                    if (best != null && bestDist < 40 * 40 * resources.displayMetrics.density) {
                        onNodeTap?.invoke(best.name)
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
