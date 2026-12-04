package top.g2022cyk.gnssscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import top.g2022cyk.gnssscreen.cast.CastPreset
import top.g2022cyk.gnssscreen.cast.DashboardFrame
import kotlin.math.min

/**
 * 仪表模拟窗口：把 [DashboardFrame] 按当前预设离屏渲染出来，等比铺在本控件里。
 *
 * 和投屏走的是**同一套绘制代码**（同一个 [DashboardFrame]），所以这里看到什么，
 * 仪表上就是什么；配色、背景、限速标记不会有第二套实现跑偏。
 *
 * 重绘节拍跟着「更多 → 画面与传输」里选的帧率走（[Prefs.castProfile]），
 * 不再写死 66 ms：在手机上判断"跟不跟手"才有意义——预览比仪表慢，
 * 就会把一台正常的仪表看成反应迟钝。改帧率不用重进页面，下一拍自己换挡。
 */
class DashboardPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private companion object {
        /** 读不到配置时的兜底节拍：五寸默认 20 fps。 */
        const val FALLBACK_FRAME_MS = 50L
    }

    /** 双击回调，用来进全屏。 */
    var onDoubleTap: (() -> Unit)? = null

    /** 单击回调，全屏页用来退出。 */
    var onTap: (() -> Unit)? = null

    /** 小窗里裁圆角，全屏页要方的。 */
    var rounded = true
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val clipPath = Path()
    private val dst = RectF()
    private val cornerPx = 18f * resources.displayMetrics.density

    private var frame: DashboardFrame? = null
    private var framePreset: CastPreset? = null
    private var ticking = false

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            onTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            onDoubleTap?.invoke()
            return true
        }
    })

    private val ticker = object : Runnable {
        override fun run() {
            if (!ticking) return
            invalidate()
            postDelayed(this, frameIntervalMs())
        }
    }

    /**
     * 这一拍该等多久。每拍现算，用户在「更多」里把帧率从 20 改成 15 之后
     * 回到首页立刻就是新节拍，不用退出重进。
     */
    private fun frameIntervalMs(): Long = runCatching {
        Prefs.castProfile().frameIntervalMs
    }.getOrDefault(FALLBACK_FRAME_MS)

    init {
        isClickable = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (ticking) return
        ticking = true
        post(ticker)
    }

    override fun onDetachedFromWindow() {
        ticking = false
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = resolveSize(suggestedMinimumWidth, widthMeasureSpec)
        val preset = Prefs.castPreset()
        val desired = (width * preset.height / preset.width.toFloat()).toInt().coerceAtLeast(1)
        val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            resolveSize(desired, heightMeasureSpec)
        }
        setMeasuredDimension(width, height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 预设变了高度就变，必须重建渲染目标
        ensureFrame(force = true)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestures.onTouchEvent(event)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        // 这个版本没有 CarLife，模拟窗永远是仪表本体
        val bitmap = ensureFrame()?.render() ?: return

        val scale = min(
            width.toFloat() / bitmap.width,
            height.toFloat() / bitmap.height,
        )
        val drawWidth = bitmap.width * scale
        val drawHeight = bitmap.height * scale
        val left = (width - drawWidth) / 2f
        val top = (height - drawHeight) / 2f
        dst.set(left, top, left + drawWidth, top + drawHeight)

        if (rounded) {
            canvas.save()
            clipPath.reset()
            clipPath.addRoundRect(dst, cornerPx, cornerPx, Path.Direction.CW)
            canvas.clipPath(clipPath)
            canvas.drawBitmap(bitmap, null, dst, paint)
            canvas.restore()
        } else {
            canvas.drawBitmap(bitmap, null, dst, paint)
        }
    }

    private fun ensureFrame(force: Boolean = false): DashboardFrame? {
        if (width <= 0 || height <= 0) return frame
        val preset = Prefs.castPreset()
        if (!force && frame != null && framePreset == preset) {
            syncFrame(frame!!)
            return frame
        }
        val created = DashboardFrame(context.applicationContext, preset.width, preset.height)
        frame = created
        framePreset = preset
        syncFrame(created)
        return created
    }

    private fun syncFrame(target: DashboardFrame) {
        val s = DashState.current
        target.update(
            speedKmh = s.speedKmh,
            soc = s.soc,
            bound = s.bound,
            rangeText = s.rangeText,
            rangeValid = s.rangeValid,
            tripText = s.tripText,
            limitKmh = s.limitKmh,
            limitEnabled = s.limitEnabled,
            holdAtLimit = s.holdAtLimit,
            moto = s.moto,
            clock = s.clock,
            clockDx = s.clockDx,
            clockDy = s.clockDy,
        )
    }
}
