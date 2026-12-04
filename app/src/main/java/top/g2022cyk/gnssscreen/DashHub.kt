package top.g2022cyk.gnssscreen

import android.content.Context
import android.os.Handler
import android.os.Looper
import top.g2022cyk.gnssscreen.cast.CastEngine
import java.time.LocalTime
import java.time.format.DateTimeFormatter

object DashHub {

    private const val TICK_MS = 1_000L

    private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")

    private val handler = Handler(Looper.getMainLooper())
    private val holders = mutableSetOf<String>()

    private var appContext: Context? = null
    private var monitor: GnssMonitor? = null
    private var running = false

    private var speedKmh = 0f

    private val bleListener = object : BatteryBle.Listener {
        override fun onReadings() = tick()
    }

    fun hold(token: String, context: Context) {
        appContext = context.applicationContext
        if (!holders.add(token)) return
        if (running) return
        running = true
        val ctx = appContext ?: return
        val gnss = GnssMonitor(ctx) { kmh, _ ->
            speedKmh = kmh
            tick()
        }
        monitor = gnss
        BatteryBle.addListener(bleListener)
        if (gnss.hasPermission()) gnss.start()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        tick()
    }

    fun release(token: String) {
        if (!holders.remove(token)) return
        if (holders.isNotEmpty()) return
        running = false
        handler.removeCallbacks(ticker)
        BatteryBle.removeListener(bleListener)
        monitor?.stop()
        monitor = null
        speedKmh = 0f
    }

    fun refresh() {
        if (running) tick()
    }

    fun restartLocationIfNeeded() {
        val gnss = monitor ?: return
        if (gnss.hasPermission()) gnss.start()
    }

    fun isCastLive(): Boolean {
        val status = CastEngine.status()
        return status.running && (status.pong || status.fps > 0f)
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            tick()
            handler.postDelayed(this, TICK_MS)
        }
    }

    private fun tick() {
        val ctx = appContext ?: return
        val mon = monitor

        val serial = Prefs.batterySerial()
        val fresh = if (serial == null) -1 else BatteryBle.freshSoc(serial)
        val soc = if (fresh >= 0) fresh else BatteryBle.heldSoc(serial)
        if (soc > 0) TripTracker.onSoc(soc)

        TripTracker.setRecording(isCastLive())

        val shownSoc = soc.coerceAtLeast(0)
        val range = TripTracker.rangeKm(shownSoc)
        val rangeText = when {
            range.isNaN() -> "--"
            range >= 100 -> String.format("%.0f", range)
            else -> String.format("%.1f", range)
        }

        val satUsed = when {
            mon == null || !mon.hasPermission() || !mon.gpsAvailable() || !mon.gpsEnabled() -> -1
            else -> mon.usedSats
        }
        val satState = when {
            mon == null -> ctx.getString(R.string.sat_need_permission)
            !mon.hasPermission() -> ctx.getString(R.string.sat_need_permission)
            !mon.gpsAvailable() -> ctx.getString(R.string.sat_no_gnss)
            !mon.gpsEnabled() -> ctx.getString(R.string.sat_gps_off)
            mon.hasRecentFix() -> ctx.getString(R.string.sat_fixed)
            else -> ctx.getString(R.string.sat_searching)
        }

        DashState.publish(
            DashState.Snapshot(
                speedKmh = speedKmh,
                soc = soc,
                bound = serial != null,
                rangeText = rangeText,
                rangeValid = !range.isNaN(),
                tripText = "小计 ${TripTracker.distanceText()} km",
                limitKmh = Prefs.limitKmh(),
                limitEnabled = Prefs.limitEnabled(),
                holdAtLimit = Prefs.limitHold(),
                moto = RideMode.isMoto(),
                clock = if (Prefs.dashClock()) LocalTime.now().format(clockFormat) else "",
                clockDx = Prefs.dashClockDx() / 100f,
                clockDy = Prefs.dashClockDy() / 100f,
                satUsed = satUsed,
                satState = satState,
            )
        )
    }
}
