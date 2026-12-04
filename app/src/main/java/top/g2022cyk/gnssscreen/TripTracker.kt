package top.g2022cyk.gnssscreen

import android.os.SystemClock
import android.util.Log
import kotlin.math.roundToInt

object TripTracker {

    private const val MOVE_DEADBAND_MPS = 0.5f

    private const val MIN_CONSUMED_PERCENT = 3

    private const val MIN_METERS_FOR_RANGE = 300.0

    private const val SAVE_INTERVAL_MS = 4_000L

    private var meters: Double = 0.0
    private var consumed: Int = 0
    private var lastSoc: Int = -1
    private var lastSaveAt = 0L

    @Volatile
    private var recording = false

    fun load() {
        meters = Prefs.tripMeters().toDouble()
        consumed = Prefs.tripConsumed()
        lastSoc = Prefs.tripLastSoc()
    }

    fun km(): Double = meters / 1000.0

    fun setRecording(on: Boolean) {
        if (recording == on) return
        recording = on
        Log.i("TripTracker", if (on) "投屏成功，开始累计小计里程" else "投屏结束，暂停累计小计里程")
        if (!on) flush()
    }

    fun isRecording(): Boolean = recording

    fun onMove(speedMps: Float, dtMs: Long) {
        if (!recording) return
        if (dtMs <= 0L || dtMs > 5_000L) return
        if (speedMps < MOVE_DEADBAND_MPS) return
        meters += speedMps.toDouble() * dtMs / 1000.0
        saveThrottled()
    }

    fun onSoc(soc: Int) {
        if (soc !in 1..100) return
        if (!recording) {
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

    fun rangeKm(soc: Int): Double {
        if (soc <= 0) return Double.NaN
        if (consumed < MIN_CONSUMED_PERCENT) return Double.NaN
        if (meters < MIN_METERS_FOR_RANGE) return Double.NaN
        val perPercent = meters / consumed
        return (perPercent * soc / 1000.0).coerceAtMost(400.0)
    }

    fun resetBaseline() {
        consumed = 0
        lastSoc = -1
        flush()
    }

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
