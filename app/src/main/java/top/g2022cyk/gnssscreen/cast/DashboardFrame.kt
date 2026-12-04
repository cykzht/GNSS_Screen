package top.g2022cyk.gnssscreen.cast

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import top.g2022cyk.gnssscreen.BatteryBarView
import top.g2022cyk.gnssscreen.Prefs
import top.g2022cyk.gnssscreen.SpeedGaugeView
import top.g2022cyk.gnssscreen.cards.CardHub
import top.g2022cyk.gnssscreen.cards.CardPainter
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * 把首页那套视觉离屏画成一张 Bitmap，专门按仪表的像素尺寸排版。
 *
 * 直接复用 [SpeedGaugeView] 和 [BatteryBarView]（两者都按自身尺寸等比绘制），所以仪表上的表盘
 * 和手机上长得一模一样，不用维护第二套绘制代码。
 *
 * 这里所有尺寸都是**像素**而不是 dp：渲染目标固定是 848×480 这类仪表物理分辨率，
 * 用 dp 会随手机密度漂移，投出去大小就不对了。
 */
class DashboardFrame(private val context: Context, private val width: Int, private val height: Int) {

    private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)

    private val gauge = SpeedGaugeView(context)
    private val bar = BatteryBarView(context)

    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.TERTIARY
        textSize = height * 0.026f
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.PRIMARY
        textSize = height * 0.088f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isSubpixelText = true
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.TERTIARY
        textSize = height * 0.032f
    }
    private val socPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.ACCENT
        textSize = height * 0.096f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isSubpixelText = true
    }
    private val footPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.TERTIARY
        textSize = height * 0.028f
    }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x14FFFFFF }
    private val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.PRIMARY
        textSize = height * 0.062f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        isSubpixelText = true
        alpha = 235
    }
    private val panelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0x1FFFFFFF
    }
    private val scrimPaint = Paint()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val panelRect = RectF()
    private val cardRect = RectF()
    private val bgSrc = Rect()
    private val bgDst = RectF()

    private var bgBitmap: Bitmap? = null
    private var bgPath: String? = null

    private var speedKmh = 0f
    private var soc = -1
    private var bound = false
    private var rangeText = "--"
    private var rangeValid = false
    private var tripText = "小计 0.00 km"
    private var limitKmh = 60
    private var limitEnabled = true
    private var holdAtLimit = true
    private var moto = false
    private var clock = ""

    /** 时间位置偏移，按画面宽/高的比例：用户可以自己调，避开表盘和背景里的图案。 */
    private var clockDx = 0f
    private var clockDy = 0f

    fun update(
        speedKmh: Float,
        soc: Int,
        bound: Boolean,
        rangeText: String,
        rangeValid: Boolean,
        tripText: String,
        limitKmh: Int,
        limitEnabled: Boolean,
        holdAtLimit: Boolean,
        moto: Boolean,
        clock: String,
        clockDx: Float,
        clockDy: Float,
    ) {
        this.speedKmh = speedKmh
        this.soc = soc
        this.bound = bound
        this.rangeText = rangeText
        this.rangeValid = rangeValid
        this.tripText = tripText
        this.limitKmh = limitKmh
        this.limitEnabled = limitEnabled
        this.holdAtLimit = holdAtLimit
        this.moto = moto
        this.clock = clock
        this.clockDx = clockDx
        this.clockDy = clockDy

        gauge.setTargetSpeed(speedKmh)
        gauge.setGauge(limitKmh, limitEnabled, holdAtLimit, moto)
        bar.setLevel(if (soc < 0) 0f else soc.toFloat())
    }

    fun render(): Bitmap {
        val pad = height * 0.028f
        val panelHeight = height * 0.235f

        // 底部那条（剩余里程 / 电量条 / 剩余电量 / 小计）可以在「信息展示 → 电量」里关掉。
        //
        // 关掉之后**不改尺寸，只把整块往下平移**：表盘和左边卡片保持和"有电量条"时
        // 一模一样的大小，空出来的那条高度对半分给上下两侧。
        // 早先的做法是把排版下边界直接顶到画面底部，结果表盘撑满全屏、
        // 卡片被拉成一根细长条——尺寸一变大，比例就全废了。
        val showBattery = Prefs.dashBattery()
        val blockTop = pad
        val blockBottom = height - pad - panelHeight

        // 表盘：正方形，水平居中。边长只看 blockBottom（与电量条开关无关），
        // 这样开关来回拨，表盘大小不会变。
        val gaugeSide = min(width - 2 * pad, blockBottom - 2 * pad).coerceAtLeast(64f)
        val gaugeLeft = (width - gaugeSide) / 2f
        val gaugeTopRel = blockTop + (blockBottom - 2 * pad - gaugeSide) / 2f
        val contentBottomRel = gaugeTopRel + gaugeSide

        // 关掉电量条：上下留白取等分，整块正好落在画面中间
        val shift = if (showBattery) 0f
        else (height - contentBottomRel - blockTop) / 2f

        canvas.drawColor(Color.BACKGROUND)
        drawBackground()
        scrimPaint.color = Color.BACKGROUND
        scrimPaint.alpha = (Prefs.overlay() * 2.55f).toInt().coerceIn(0, 255)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        val gaugeTop = gaugeTopRel + shift
        layoutExact(gauge, gaugeSide.toInt(), gaugeSide.toInt())
        canvas.save()
        canvas.translate(gaugeLeft, gaugeTop)
        gauge.draw(canvas)
        canvas.restore()

        drawCardArea(pad, gaugeLeft, blockBottom, shift)
        if (showBattery) {
            drawPanel(pad, blockBottom, width - pad, height - pad, panelHeight)
        }
        drawClock(pad, shift)
        return bitmap
    }

    /**
     * 表盘左边那块圆角卡片。
     *
     * 位置是从表盘位置反推出来的：卡片右边缘贴着表盘左边缘，而不是写死比例——
     * 换分辨率（848×480 / 1024×600）时卡片不会压到表盘上。
     *
     * 高度**不写死**：左上角开了时间就往下让一行，否则卡片会往上涨一点把这块空间吃掉。
     * 时间开关每帧现读，所以拖动开关仪表上立刻就变。
     *
     * @param blockBottom 内容块的下边界（电量条面板的上沿），不含 [shift]
     * @param shift 关掉电量条时的整体下移量
     */
    private fun drawCardArea(pad: Float, gaugeLeft: Float, blockBottom: Float, shift: Float) {
        if (!CardHub.isEnabled()) return

        val left = pad
        val right = gaugeLeft - pad * 0.7f
        val top = pad + shift + if (clock.isNotBlank()) clockPaint.textSize * 1.55f else 0f
        // 留出 pad 的余量：堆叠的影子卡会往下错开几个像素，别让它压到里程面板上
        val bottom = blockBottom - pad + shift

        if (right - left < width * 0.16f) return
        if (bottom - top < height * 0.30f) return

        cardRect.set(left, top, right, bottom)
        CardPainter.draw(canvas, cardRect, context)
    }

    /**
     * 左上角时间：信息展示里的开关打开时才画。
     *
     * 默认位置贴左上角会和表盘、背景里的图案挤在一起，所以支持按画面比例偏移；
     * 偏移量由用户调（控制台里点「时间」进去），这里只负责夹住边界，别让字跑出画面。
     *
     * [shift] 是关掉电量条时整块下移的量，时间跟着一起走，不然它会和下面的卡片脱开。
     */
    private fun drawClock(pad: Float, shift: Float) {
        if (clock.isBlank()) return
        val textWidth = clockPaint.measureText(clock)
        val maxX = (width - pad - textWidth).coerceAtLeast(pad)
        val x = (pad + width * clockDx).coerceIn(pad, maxX)
        val y = pad + clockPaint.textSize + height * clockDy + shift
        canvas.drawText(clock, x, y, clockPaint)
    }

    private fun layoutExact(view: View, w: Int, h: Int) {
        val specW = View.MeasureSpec.makeMeasureSpec(w.coerceAtLeast(1), View.MeasureSpec.EXACTLY)
        val specH = View.MeasureSpec.makeMeasureSpec(h.coerceAtLeast(1), View.MeasureSpec.EXACTLY)
        view.measure(specW, specH)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun drawPanel(left: Float, top: Float, right: Float, bottom: Float, panelHeight: Float) {
        panelRect.set(left, top, right, bottom)
        val radius = panelHeight * 0.16f
        canvas.drawRoundRect(panelRect, radius, radius, panelPaint)
        canvas.drawRoundRect(panelRect, radius, radius, panelStroke)

        val inset = panelHeight * 0.14f
        val contentLeft = left + inset
        val contentRight = right - inset
        val captionBaseline = top + panelHeight * 0.29f
        val valueBaseline = top + panelHeight * 0.73f

        // 左块：剩余里程
        canvas.drawText("剩余里程", contentLeft, captionBaseline, captionPaint)
        valuePaint.color = Color.PRIMARY
        canvas.drawText(rangeText, contentLeft, valueBaseline, valuePaint)
        if (rangeValid) {
            val valueWidth = valuePaint.measureText(rangeText)
            canvas.drawText(
                "km",
                contentLeft + valueWidth + height * 0.010f,
                valueBaseline,
                unitPaint
            )
        }

        // 右块：剩余电量（右对齐）
        val socText = if (soc < 0) "--" else "$soc%"
        socPaint.color = when {
            soc < 0 -> 0xFF8A8A8A.toInt()
            soc < 12 -> 0xFFFF5F5F.toInt()
            soc < 30 -> 0xFFFFB74D.toInt()
            else -> Color.ACCENT
        }
        val socWidth = socPaint.measureText(socText)
        val capWidth = captionPaint.measureText("剩余电量")
        canvas.drawText(socText, contentRight - socWidth, valueBaseline, socPaint)
        canvas.drawText("剩余电量", contentRight - capWidth, captionBaseline, captionPaint)

        // 中间：电量条，夹在左右两块之间
        val leftBlock = max(
            valuePaint.measureText("888.8") + height * 0.012f,
            captionPaint.measureText("剩余里程")
        )
        val rightBlock = max(socWidth, capWidth)
        val barLeft = contentLeft + leftBlock + panelHeight * 0.16f
        val barRight = contentRight - rightBlock - panelHeight * 0.22f
        if (barRight - barLeft > 60f) {
            val barHeight = (panelHeight * 0.13f).toInt().coerceAtLeast(4)
            layoutExact(bar, (barRight - barLeft).toInt(), barHeight)
            canvas.save()
            canvas.translate(barLeft, top + panelHeight * 0.60f)
            bar.draw(canvas)
            canvas.restore()
        }

        // 底行：小计里程 / 电池状态
        val footBaseline = bottom - panelHeight * 0.14f
        canvas.drawText(tripText, contentLeft, footBaseline, footPaint)
        val tag = when {
            !bound -> "未绑定电池"
            soc < 0 -> "电池无信号"
            else -> "电池已连接"
        }
        canvas.drawText(tag, contentRight - footPaint.measureText(tag), footBaseline, footPaint)
    }

    private fun drawBackground() {
        val path = Prefs.bgPath()
        if (path.isNullOrBlank()) {
            bgBitmap = null
            bgPath = null
            return
        }
        if (path != bgPath || bgBitmap == null) {
            bgPath = path
            bgBitmap = loadBackground(path)
        }
        val image = bgBitmap ?: return
        val srcRatio = image.width.toFloat() / image.height
        val dstRatio = width.toFloat() / height
        if (srcRatio > dstRatio) {
            val cropWidth = (image.height * dstRatio).toInt().coerceAtMost(image.width)
            val srcLeft = (image.width - cropWidth) / 2
            bgSrc.set(srcLeft, 0, srcLeft + cropWidth, image.height)
        } else {
            val cropHeight = (image.width / dstRatio).toInt().coerceAtMost(image.height)
            val srcTop = (image.height - cropHeight) / 2
            bgSrc.set(0, srcTop, image.width, srcTop + cropHeight)
        }
        bgDst.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawBitmap(image, bgSrc, bgDst, bitmapPaint)
    }

    private fun loadBackground(path: String): Bitmap? {
        if (!File(path).exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > max(width, height)) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return runCatching { BitmapFactory.decodeFile(path, options) }.getOrNull()
    }

    private object Color {
        const val BACKGROUND = 0xFF000000.toInt()
        const val PRIMARY = 0xFFF1F3F2.toInt()
        const val TERTIARY = 0xFF6E7472.toInt()
        const val ACCENT = 0xFF35E0A1.toInt()
    }
}
