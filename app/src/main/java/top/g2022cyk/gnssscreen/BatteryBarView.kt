package top.g2022cyk.gnssscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.max

class BatteryBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val rect = RectF()
    private var level = 0f

    fun setLevel(percent: Float) {
        val v = if (percent.isNaN()) 0f else percent.coerceIn(0f, 100f)
        if (abs(v - level) < 0.1f) return
        level = v
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = h / 2f

        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, trackPaint)
        if (level <= 0f) return

        val color = when {
            level < 12f -> 0xFFFF5F5F.toInt()
            level < 30f -> 0xFFFFB74D.toInt()
            else -> 0xFF35E0A1.toInt()
        }
        val fillWidth = max(w * level / 100f, h)
        rect.set(0f, 0f, fillWidth, h)

        fillPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(lift(color), color), null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
    }

    private fun lift(color: Int): Int {
        val r = ((color shr 16 and 0xFF) + (255 - (color shr 16 and 0xFF)) * 0.28f).toInt()
        val g = ((color shr 8 and 0xFF) + (255 - (color shr 8 and 0xFF)) * 0.28f).toInt()
        val b = ((color and 0xFF) + (255 - (color and 0xFF)) * 0.28f).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
