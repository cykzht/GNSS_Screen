package top.g2022cyk.gnssscreen

import android.content.Context
import android.os.Handler
import android.os.Looper
import top.g2022cyk.gnssscreen.cast.CastEngine
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 数据中枢：定位 + 蓝牙电量 + 里程 → [DashState]。
 *
 * 谁需要数据谁"持有"它，用 token 计数：控制台在前台时是 `ui`，后台投屏服务活着时是 `cast`。
 * 两个都放手了才真正停下 GPS 和 BLE，所以切到后台、锁屏都不会断流。
 *
 * 两个节拍：定时器 1 Hz 负责电量/里程/时间这类慢变量；速度由 [GnssMonitor] 以
 * ~10 Hz 推过来（GPS + 惯导融合后的值），来一次就重发一次快照，表盘才跟得上手。
 */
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

    /**
     * 占住数据流。[token] 相同重复调用无副作用；第一个持有者会启动 GPS。
     */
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

    /** 配置改了（限速、绑定电池、开关时间…）立刻重算一次，别等下一个整秒。 */
    fun refresh() {
        if (running) tick()
    }

    /** 定位权限刚拿到时补一次启动。 */
    fun restartLocationIfNeeded() {
        val gnss = monitor ?: return
        if (gnss.hasPermission()) gnss.start()
    }

    /**
     * 投屏是否已经真正跑起来：还在连接阶段不算，必须有帧发出去或者收到了仪表的 pong。
     * 小计里程、"省电锁屏"入口都以这个为准。
     */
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
        // 熄屏后系统会把 BLE 扫描压到几乎不出结果，拿不到新广播就用最后一次读数兜底，
        // 否则仪表上的电量会在锁屏几分钟后掉成 0 / `--`，解锁才恢复。
        val fresh = if (serial == null) -1 else BatteryBle.freshSoc(serial)
        val soc = if (fresh >= 0) fresh else BatteryBle.heldSoc(serial)
        if (soc > 0) TripTracker.onSoc(soc)

        // 小计里程只在投屏跑起来之后累计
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
