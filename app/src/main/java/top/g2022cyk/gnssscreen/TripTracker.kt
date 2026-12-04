package top.g2022cyk.gnssscreen

import android.os.SystemClock
import android.util.Log
import kotlin.math.roundToInt

/**
 * 小计里程 + 剩余里程估算。
 *
 * 里程用 **速度积分** 而不是相邻两点求距离：手机 GPS 的位置噪声有几米，1 Hz 采样下
 * 两点距离会把噪声放大成每秒好几米的假位移；而多普勒测速（`Location.getSpeed()`）
 * 精度在 0.1 m/s 量级，积分出来的里程更稳。
 *
 * 剩余里程 = 已行驶里程 / 已耗电量 × 当前电量。
 * 掉电量只累加"下降"，充电（上升）只是把基线抬高，不会产生负的消耗，
 * 所以中途补电之后估算是把两段路平均，属于偏保守的结果。
 */
object TripTracker {

    /** 低于这个速度当作静止，避免 GPS 噪声把里程一点点堆起来。 */
    private const val MOVE_DEADBAND_MPS = 0.5f

    /** 掉电量太少时算不出可信的平均电耗，先不给剩余里程。 */
    private const val MIN_CONSUMED_PERCENT = 3

    private const val MIN_METERS_FOR_RANGE = 300.0

    private const val SAVE_INTERVAL_MS = 4_000L

    private var meters: Double = 0.0
    private var consumed: Int = 0
    private var lastSoc: Int = -1
    private var lastSaveAt = 0L

    /**
     * 是否正在累计。只有**投屏真正跑起来**之后才置 true —— 小计里程统计的是"这趟出车"，
     * 而不是"App 开着的时长"：在屋里拿着手机走来走去、或者没投屏时骑车，都不该算进去。
     */
    @Volatile
    private var recording = false

    fun load() {
        meters = Prefs.tripMeters().toDouble()
        consumed = Prefs.tripConsumed()
        lastSoc = Prefs.tripLastSoc()
    }

    fun km(): Double = meters / 1000.0

    /** 投屏连上/断开时由 [DashHub] 切换。停止时先把数据落盘，别丢最后一段。 */
    fun setRecording(on: Boolean) {
        if (recording == on) return
        recording = on
        Log.i("TripTracker", if (on) "投屏成功，开始累计小计里程" else "投屏结束，暂停累计小计里程")
        if (!on) flush()
    }

    fun isRecording(): Boolean = recording

    /** 每次定位回调喂一次（速度 m/s，与上一次定位的间隔 ms）。 */
    fun onMove(speedMps: Float, dtMs: Long) {
        if (!recording) return
        if (dtMs <= 0L || dtMs > 5_000L) return
        if (speedMps < MOVE_DEADBAND_MPS) return
        meters += speedMps.toDouble() * dtMs / 1000.0
        saveThrottled()
    }

    /** 每次拿到可信的电池电量喂一次。 */
    fun onSoc(soc: Int) {
        if (soc !in 1..100) return
        if (!recording) {
            // 没在投屏：只跟上当前电量当基线，不累计耗电。
            // 否则停车时掉的那几个百分点会在下次开投时被算进"这段路"的能耗里。
            if (lastSoc != soc) {
                lastSoc = soc
                flush()
            }
            return
        }
        if (lastSoc < 0) {
            lastSoc = soc
            flush()
            return
        }
        if (soc < lastSoc) consumed += lastSoc - soc
        if (soc != lastSoc) {
            lastSoc = soc
            flush()
        }
    }

    /**
     * 当前电量还能跑多远（km）。数据不足时返回 NaN，界面显示 `--`。
     */
    fun rangeKm(soc: Int): Double {
        if (soc <= 0) return Double.NaN
        if (consumed < MIN_CONSUMED_PERCENT) return Double.NaN
        if (meters < MIN_METERS_FOR_RANGE) return Double.NaN
        val perPercent = meters / consumed
        return (perPercent * soc / 1000.0).coerceAtMost(400.0)
    }

    /**
     * 换电池后调用：里程保留，但电耗平均作废（不同电池的放电曲线不一样），
     * 等新电池再掉够 3% 才重新给剩余里程。
     */
    fun resetBaseline() {
        consumed = 0
        lastSoc = -1
        flush()
    }

    /** 清除：里程、耗电量、电量基线一起归零，下一帧重新统计。 */
    fun clear() {
        meters = 0.0
        consumed = 0
        lastSoc = -1
        flush()
    }

    fun flush() {
        Prefs.setTripMeters(meters.toFloat())
        Prefs.setTripConsumed(consumed)
        Prefs.setTripLastSoc(lastSoc)
        lastSaveAt = SystemClock.elapsedRealtime()
    }

    private fun saveThrottled() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSaveAt >= SAVE_INTERVAL_MS) flush()
    }

    /** 给设置页展示用：平均每 1% 电量能跑多少 km。 */
    fun kmPerPercent(): Double =
        if (consumed <= 0 || meters <= 0.0) Double.NaN else meters / consumed / 1000.0

    fun consumedPercent(): Int = consumed

    fun distanceText(): String {
        val kmv = km()
        return if (kmv >= 100) String.format("%.0f", kmv) else String.format("%.2f", kmv)
    }

    fun socPercentText(soc: Int): String = "${soc.coerceIn(0, 100)}%"

    fun roundedKm(): Int = km().roundToInt()
}
