package top.g2022cyk.gnssscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 主速度表盘：270° 开口圆弧 + 刻度 + 中央大号数字。
 *
 * 全部按自身尺寸等比绘制，所以在 5 寸手机和 10 寸平板上比例一致，不会出现
 * "小屏数字挤成一团、大屏数字缩在角落"的问题。
 *
 * 显示速度做两级平滑：传感器侧由 [GnssMonitor] 把 GPS 和惯导融成 10 Hz 的目标值，
 * 这里再按**真实 dt** 做临界阻尼弹簧。两级都是时间相关的，所以预览（[DashboardPreviewView]
 * 固定 66 ms，约 15 fps）和投屏（20~25 fps）的观感一致——早先这里写的是"每帧补 16%"，
 * 时间常数跟着帧率跑，15 fps 的预览时间常数反而比 20 fps 的投屏更长。
 */
class SpeedGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private companion object {
        const val START_ANGLE = 135f
        const val SWEEP = 270f

        /** 电自模式：刻度顶格 25，读数也停在 25。 */
        const val EBIKE_MAX = 25f

        const val ACCENT = 0xFF35E0A1.toInt()
        const val WARN = 0xFFFFB74D.toInt()
        const val TEXT = 0xFFF1F3F2.toInt()

        /** 临界阻尼弹簧的固有频率，越大越跟手。14.5 约等于 69 ms 时间常数。 */
        const val SPRING_OMEGA = 14.5f

        /** 指针上升 / 下降的速率上限，km/h 每秒。刹车允许掉得比加得快。 */
        const val SLEW_UP = 46f
        const val SLEW_DOWN = 60f
    }

    private var targetSpeed = 0f
    private var shownSpeed = 0f

    /** 上一步的速度变化率，km/h 每秒。弹簧需要它才能算成"二阶"。 */
    private var speedVel = 0f
    private var lastStepNanos = 0L
    private var limitEnabled = true
    private var limitKmh = 60
    private var scaleMax = 100f

    /** 电摩模式才允许出现限速刻度、超速染色和超速提示。 */
    private var moto = false

    /** 超速时把数字和圆弧卡在限速值上；关掉就继续涨，只染色。 */
    private var holdAtLimit = true

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val notchPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowRadiusPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backingPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val arcRect = RectF()
    private var cx = 0f
    private var cy = 0f
    private var arcR = 0f
    private var strokeW = 0f
    private var tickInnerR = 0f
    private var tickMajorLen = 0f
    private var tickMinorLen = 0f
    private var scaleLabelR = 0f
    private var numberSize = 0f

    init {
        trackPaint.style = Paint.Style.STROKE
        trackPaint.color = 0x1FFFFFFF
        trackPaint.strokeCap = Paint.Cap.ROUND

        arcPaint.style = Paint.Style.STROKE
        arcPaint.strokeCap = Paint.Cap.ROUND
        arcPaint.color = ACCENT

        glowPaint.style = Paint.Style.STROKE
        glowPaint.strokeCap = Paint.Cap.ROUND
        glowPaint.color = ACCENT

        tickPaint.style = Paint.Style.STROKE
        tickPaint.strokeCap = Paint.Cap.ROUND

        notchPaint.style = Paint.Style.STROKE
        notchPaint.strokeCap = Paint.Cap.ROUND
        notchPaint.color = 0xCCFFB74D.toInt()

        numberPaint.textAlign = Paint.Align.CENTER
        numberPaint.color = TEXT
        numberPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

        unitPaint.textAlign = Paint.Align.CENTER
        unitPaint.color = 0x99FFFFFF.toInt()
        unitPaint.letterSpacing = 0.12f

        labelPaint.textAlign = Paint.Align.CENTER
        labelPaint.color = 0x73FFFFFF.toInt()
        labelPaint.letterSpacing = 0.18f

        scalePaint.textAlign = Paint.Align.CENTER
        scalePaint.color = 0x8AFFFFFF.toInt()

        badgePaint.textAlign = Paint.Align.CENTER
        badgePaint.color = 0xCCFFB74D.toInt()
        badgePaint.letterSpacing = 0.1f
        badgePaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun setTargetSpeed(kmh: Float) {
        val value = if (kmh.isNaN() || kmh < 0f) 0f else kmh
        if (abs(value - targetSpeed) < 0.01f) return
        targetSpeed = value
        postInvalidateOnAnimation()
    }

    /**
     * 一次把表盘的全部显示参数喂进来。
     *
     * @param moto 电摩模式。false 时按电自出图：刻度 0~25，读数封顶 25，不变色、无超速提示。
     * @param holdAtLimit 电摩模式下超速时是否把数字和圆弧卡在限速值上。
     *
     * 电摩模式的刻度上限取「限速的 1.2 倍」再向上取整到 20 的倍数，限速黄线不会贴在圆弧
     * 尽头，超速时圆弧还有一段能走。
     */
    fun setGauge(limitKmh: Int, limitEnabled: Boolean, holdAtLimit: Boolean, moto: Boolean) {
        this.limitKmh = limitKmh.coerceIn(10, 150)
        this.limitEnabled = limitEnabled
        this.holdAtLimit = holdAtLimit
        this.moto = moto
        scaleMax = when {
            !moto -> EBIKE_MAX
            !limitEnabled -> 100f
            else -> (ceil(this.limitKmh * 1.2f / 20f) * 20f).coerceIn(40f, 200f)
        }
        postInvalidate()
    }

    /** 实际速度超过限速时用琥珀色提示。电自模式永远不超速——读数本身就到不了 25 以上。 */
    private fun isCapped(): Boolean = moto && limitEnabled && targetSpeed > limitKmh + 0.6f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cx = w / 2f
        cy = h / 2f
        val half = minOf(w, h) / 2f
        strokeW = half * 0.062f
        arcR = half - strokeW * 0.62f
        arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)

        tickInnerR = arcR - strokeW * 0.95f
        tickMajorLen = half * 0.085f
        tickMinorLen = half * 0.045f
        scaleLabelR = tickInnerR - tickMajorLen - half * 0.085f

        numberSize = half * 0.62f
        numberPaint.textSize = numberSize
        unitPaint.textSize = half * 0.095f
        labelPaint.textSize = half * 0.072f
        scalePaint.textSize = half * 0.068f
        badgePaint.textSize = half * 0.072f

        glowRadiusPaint.shader = RadialGradient(
            cx, cy, arcR * 0.78f,
            intArrayOf(0x12FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP
        )
        // 有背景图时给表盘垫一层暗角，任何照片上数字都读得清；纯黑底上这层看不见
        backingPaint.shader = RadialGradient(
            cx, cy, arcR * 1.06f,
            intArrayOf(0xB0000000.toInt(), 0x70000000, 0x00000000),
            floatArrayOf(0f, 0.66f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (arcR <= 0f) return

        animateSpeed()

        // 显示值：电自一律封顶 25；电摩按「是否卡住」决定停在限速还是跟着涨
        val effSpeed = when {
            !moto -> shownSpeed.coerceAtMost(EBIKE_MAX)
            limitEnabled && holdAtLimit && shownSpeed > limitKmh -> limitKmh.toFloat()
            else -> shownSpeed
        }
        val progress = (effSpeed / scaleMax).coerceIn(0f, 1f)
        val capped = isCapped()
        // 电自不变色：读数到 25 是正常状态，不是超速
        val accent = when {
            capped -> WARN
            !moto -> ACCENT
            progress > 0.92f -> WARN
            else -> ACCENT
        }

        canvas.drawCircle(cx, cy, arcR * 1.06f, backingPaint)

        // 中央柔光，让纯黑底不那么"死"
        canvas.drawCircle(cx, cy, arcR * 0.78f, glowRadiusPaint)

        trackPaint.strokeWidth = strokeW
        canvas.drawArc(arcRect, START_ANGLE, SWEEP, false, trackPaint)

        drawTicks(canvas)

        if (moto && limitEnabled) drawLimitNotch(canvas)

        if (progress > 0.002f) {
            glowPaint.strokeWidth = strokeW * 1.9f
            glowPaint.color = accent
            glowPaint.alpha = 30
            canvas.drawArc(arcRect, START_ANGLE, SWEEP * progress, false, glowPaint)

            arcPaint.strokeWidth = strokeW
            arcPaint.color = accent
            canvas.drawArc(arcRect, START_ANGLE, SWEEP * progress, false, arcPaint)

            val endAngle = Math.toRadians((START_ANGLE + SWEEP * progress).toDouble())
            dotPaint.color = accent
            canvas.drawCircle(
                (cx + cos(endAngle) * arcR).toFloat(),
                (cy + sin(endAngle) * arcR).toFloat(),
                strokeW * 0.52f,
                dotPaint
            )
        }

        drawCenter(canvas, effSpeed, accent, capped)
    }

    /**
     * 按**真实经过时间**做临界阻尼弹簧。
     *
     * 原来写的是"每帧补 16%"，看起来平滑，实际上时间常数跟着帧率跑：
     * 手机预览 60 fps 时 τ≈96 ms，投屏 20 fps（FIVE_INCH 预设）时 τ≈287 ms——
     * 同一份数据，仪表上比手机上慢 3 倍，而且改投屏帧率观感就变一次。改成用 dt 算就没有这个问题。
     *
     * 弹簧之外再叠一层速率上限（上升 46 / 下降 60 km/h/s）：
     * 纯弹簧在阶跃输入下会冲过头，限速以后读数不会先越过目标再退回来。
     */
    private fun animateSpeed() {
        val now = System.nanoTime()
        val dt = if (lastStepNanos == 0L) 0f
        else ((now - lastStepNanos) / 1_000_000_000f).coerceIn(0.004f, 0.12f)
        lastStepNanos = now

        if (dt <= 0f) {
            // 第一帧直接对齐，别让仪表在开机时从 0 弹到当前速度
            shownSpeed = targetSpeed
            speedVel = 0f
            return
        }

        val error = targetSpeed - shownSpeed
        if (abs(error) < 0.02f && abs(speedVel) < 0.02f) {
            shownSpeed = targetSpeed
            speedVel = 0f
            return
        }

        val w = SPRING_OMEGA
        val decay = exp(-w * dt)
        val c1 = -error
        val c2 = speedVel - w * error

        var next = targetSpeed + (c1 + c2 * dt) * decay
        var vel = (c2 - w * (c1 + c2 * dt)) * decay

        val delta = next - shownSpeed
        val maxUp = SLEW_UP * dt
        val maxDown = SLEW_DOWN * dt
        when {
            delta > maxUp -> {
                next = shownSpeed + maxUp
                vel = SLEW_UP
            }
            delta < -maxDown -> {
                next = shownSpeed - maxDown
                vel = -SLEW_DOWN
            }
        }

        shownSpeed = max(0f, next)
        speedVel = vel

        // 到位就钉死在 0，免得残差在 0 附近抖出 "-0"
        if (targetSpeed < 0.6f && shownSpeed < 0.9f) {
            shownSpeed = 0f
            speedVel = 0f
        }

        postInvalidateOnAnimation()
    }

    private fun drawTicks(canvas: Canvas) {
        // 电自刻度只有 0~25，5 一格才标得清；电摩按量程走 10 / 20
        val step = when {
            !moto -> 5f
            scaleMax <= 120f -> 10f
            else -> 20f
        }
        val majorEvery = if (!moto) 5 else (step * 2).toInt()
        var v = 0f
        while (v <= scaleMax + 0.01f) {
            val angle = Math.toRadians((START_ANGLE + SWEEP * (v / scaleMax)).toDouble())
            val cosA = cos(angle).toFloat()
            val sinA = sin(angle).toFloat()
            val major = v.roundToInt() % majorEvery == 0

            tickPaint.color = if (major) 0x7AFFFFFF else 0x33FFFFFF
            tickPaint.strokeWidth = if (major) strokeW * 0.26f else strokeW * 0.16f
            val inner = tickInnerR - (if (major) tickMajorLen else tickMinorLen)
            canvas.drawLine(
                cx + cosA * tickInnerR, cy + sinA * tickInnerR,
                cx + cosA * inner, cy + sinA * inner,
                tickPaint
            )

            if (major) {
                val tx = cx + cosA * scaleLabelR
                val ty = cy + sinA * scaleLabelR + scalePaint.textSize * 0.36f
                canvas.drawText(v.roundToInt().toString(), tx, ty, scalePaint)
            }
            v += step
        }
    }

    private fun drawLimitNotch(canvas: Canvas) {
        val ratio = (limitKmh / scaleMax).coerceIn(0f, 1f)
        val angle = Math.toRadians((START_ANGLE + SWEEP * ratio).toDouble())
        val cosA = cos(angle).toFloat()
        val sinA = sin(angle).toFloat()
        notchPaint.strokeWidth = strokeW * 0.42f
        canvas.drawLine(
            cx + cosA * (arcR - strokeW * 0.85f), cy + sinA * (arcR - strokeW * 0.85f),
            cx + cosA * (arcR + strokeW * 0.85f), cy + sinA * (arcR + strokeW * 0.85f),
            notchPaint
        )
    }

    private fun drawCenter(canvas: Canvas, speed: Float, accent: Int, capped: Boolean) {
        labelPaint.color = if (capped) 0x99FFB74D.toInt() else 0x73FFFFFF.toInt()
        canvas.drawText("当前速度", cx, cy - arcR * 0.30f, labelPaint)

        numberPaint.color = if (capped) WARN else TEXT
        canvas.drawText(speed.roundToInt().toString(), cx, cy + numberPaint.textSize * 0.32f, numberPaint)

        unitPaint.color = if (capped) accent else 0x99FFFFFF.toInt()
        canvas.drawText("km/h", cx, cy + arcR * 0.33f, unitPaint)

        // 超速时在刻度缺口里补一行提示，不挤占单位的位置
        if (capped) {
            badgePaint.color = 0xCCFFB74D.toInt()
            val badge = if (holdAtLimit) {
                context.getString(R.string.gauge_badge_limit, limitKmh)
            } else {
                context.getString(R.string.gauge_badge_over)
            }
            canvas.drawText(badge, cx, cy + arcR * 0.62f, badgePaint)
        }
    }
}
