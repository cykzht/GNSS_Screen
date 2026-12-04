package top.g2022cyk.gnssscreen

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 定位 + 惯导 → 融合车速。
 *
 * ## 数据流
 *
 * ```
 * GNSS (1 Hz)  ──┐
 *                ├─→ SpeedFusionEngine ─→ onSpeed(10 Hz 节流)
 * 惯导 (50 Hz) ──┘
 * ```
 *
 * 速度的原始来源是 `Location.getSpeed()`（多普勒频移），系统没给时才退化成
 * 两点位移/时间——位移法在低速下噪声很大，只能兜底。
 *
 * 光有 GPS 会有 1~1.5 秒的固有延迟（解算 + 调度），表盘上就是"拧了油门数字还在爬、
 * 停下数字还在掉"。所以把 50 Hz 的线性加速度也喂进 [SpeedFusionEngine]，用
 * Smith Predictor 把这段延迟补回来，再用 ZUPT 在停车时锁零。算法细节看那个类。
 *
 * ## 降级
 *
 * 没有 `TYPE_LINEAR_ACCELERATION` 或 `TYPE_GRAVITY` 的设备（少数廉价车机）会
 * 自动退回纯 GPS：位置照常更新，只是没有延迟补偿，靠显示层弹簧抹平 1 Hz 台阶。
 *
 * ## 线程
 *
 * 全部跑在主线程。50 Hz 每帧只是几十次浮点运算 + 一次 ArrayList.add，微秒级；
 * 换来的是不用给 [SpeedFusionEngine]、[TripTracker]、[Prefs] 加锁。
 *
 * 卫星数由 `GnssStatus` 给，"已定位"则由"最近一次有效定位是否在 6 秒内"推出来——
 * 比直接看卫星数准，因为搜到 10 颗但还没解算时并没有可用位置。
 */
class GnssMonitor(
    private val context: Context,
    private val onSpeed: (kmh: Float, accuracyM: Float) -> Unit,
) : SensorEventListener {

    private val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val fusion = SpeedFusionEngine()

    var usedSats: Int = 0
        private set

    var visibleSats: Int = 0
        private set

    /** 惯导是否在跑。false 表示这台设备只能用纯 GPS。 */
    var imuActive: Boolean = false
        private set

    private var lastFixAt = 0L
    private var lastLocation: Location? = null
    private var running = false

    // 传感器缓存：GRAVITY 和 LINEAR_ACCELERATION 是两条独立回调，
    // 只能各自到达，所以重力单独存一份（它变化很慢，用旧值没问题）
    private val gravityVec = FloatArray(3)
    private var hasGravity = false
    private var gyroMag = 0.0

    // 输出节流：50 Hz 全转发给 DashHub 会让它每 20 ms 拼一次仪表快照，没必要
    private var lastEmitMs = 0L
    private var lastEmitKmh = -1f
    private var lastDiagMs = 0L

    private companion object {
        const val TAG = "SpeedFusion"
        const val TAG_TRACE = "SpeedTrace"
    }

    private val statusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            var used = 0
            for (i in 0 until status.satelliteCount) {
                if (status.usedInFix(i)) used++
            }
            usedSats = used
            visibleSats = status.satelliteCount
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = handle(location)

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

        override fun onProviderEnabled(provider: String) = Unit

        override fun onProviderDisabled(provider: String) = Unit
    }

    fun hasPermission(): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    /** 有些平板/车机没有 GNSS 硬件，这时整机 provider 列表里都没有 gps。 */
    fun gpsAvailable(): Boolean = runCatching {
        lm.allProviders.contains(LocationManager.GPS_PROVIDER)
    }.getOrDefault(false)

    fun gpsEnabled(): Boolean = gpsAvailable() && runCatching {
        lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
    }.getOrDefault(false)

    /** 没有 GPS 硬件时退到 fused（手机热点/网络定位），至少在界面上不是死的。 */
    private fun activeProvider(): String? {
        if (gpsEnabled()) return LocationManager.GPS_PROVIDER
        if (!gpsAvailable() && runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }
                .getOrDefault(false)
        ) {
            return LocationManager.FUSED_PROVIDER
        }
        return null
    }

    /** 最近 [windowMs] 内有没有拿到过定位。 */
    fun hasRecentFix(windowMs: Long = 6_000L): Boolean =
        lastFixAt > 0 && SystemClock.elapsedRealtime() - lastFixAt <= windowMs

    fun start() {
        if (running || !hasPermission()) return
        running = true

        val provider = activeProvider() ?: return
        runCatching {
            lm.registerGnssStatusCallback(context.mainExecutor, statusCallback)
        }
        runCatching {
            lm.requestLocationUpdates(provider, 500L, 0f, locationListener, Looper.getMainLooper())
        }
        startImu()
        runCatching {
            lm.getLastKnownLocation(provider)?.let { handle(it, countDistance = false) }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { lm.removeUpdates(locationListener) }
        runCatching { lm.unregisterGnssStatusCallback(statusCallback) }
        stopImu()
        fusion.reset()
        lastLocation = null
        lastEmitMs = 0L
        lastEmitKmh = -1f
        onSpeed(0f, 0f)
    }

    // ---- 惯导 -------------------------------------------------------------

    private fun startImu() {
        val manager = sm ?: return
        val linear = manager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val gravity = manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        if (linear == null || gravity == null) {
            imuActive = false
            return
        }
        val periodUs = 20_000 // 50 Hz
        val ok = runCatching {
            manager.registerListener(this, gravity, periodUs) and
                manager.registerListener(this, linear, periodUs)
        }.getOrDefault(false)
        // 陀螺仪只是用来做转弯门控，没有也能跑，只是过弯时纵向会略微虚高
        manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            runCatching { manager.registerListener(this, it, periodUs) }
        }
        imuActive = ok
    }

    private fun stopImu() {
        runCatching { sm?.unregisterListener(this) }
        imuActive = false
        hasGravity = false
        gyroMag = 0.0
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY -> {
                System.arraycopy(event.values, 0, gravityVec, 0, 3)
                hasGravity = true
            }

            Sensor.TYPE_GYROSCOPE -> {
                val gx = event.values[0].toDouble()
                val gy = event.values[1].toDouble()
                val gz = event.values[2].toDouble()
                gyroMag = sqrt(gx * gx + gy * gy + gz * gz)
            }

            Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (!hasGravity) return
                // 把线性加速度里垂直于重力的部分留下来——那就是"水平面内的加速度"。
                // 重力方向是设备系里的单位向量，减掉它的投影分量即可，
                // 不需要建立世界坐标系，也就不需要航向/磁力计。
                val gl = sqrt(
                    (gravityVec[0] * gravityVec[0] + gravityVec[1] * gravityVec[1] +
                        gravityVec[2] * gravityVec[2]).toDouble()
                )
                if (gl < 0.1) return
                val ux = gravityVec[0] / gl
                val uy = gravityVec[1] / gl
                val uz = gravityVec[2] / gl

                val ax = event.values[0].toDouble()
                val ay = event.values[1].toDouble()
                val az = event.values[2].toDouble()
                val dot = ax * ux + ay * uy + az * uz

                fusion.ingestImu(
                    ax = ax - ux * dot,
                    ay = ay - uy * dot,
                    az = az - uz * dot,
                    rotMag = gyroMag,
                    uptime = event.timestamp / 1_000_000_000.0,
                )
                emit()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // ---- GNSS -------------------------------------------------------------

    private fun handle(location: Location, countDistance: Boolean = true) {
        val previous = lastLocation
        var dtMs = 0L
        var rawMps = if (location.hasSpeed()) location.speed else 0f

        if (previous != null) {
            dtMs = (location.elapsedRealtimeNanos - previous.elapsedRealtimeNanos) / 1_000_000L
            if (!location.hasSpeed() && dtMs in 100..5_000) {
                rawMps = previous.distanceTo(location) * 1000f / dtMs
            }
        }

        // 明显不合理的解算（精度极差）不参与显示，避免数字乱跳
        val accuracy = if (location.hasAccuracy()) location.accuracy else 0f
        val usable = accuracy <= 60f || !hasRecentFix(1_500L)

        if (usable) {
            lastFixAt = SystemClock.elapsedRealtime()

            // fixAge：这条定位从"卫星解算完"到"回调里拿到"过了多久。
            // 这是延迟补偿里唯一能实测出来的那部分，其余靠 gpsInternalLagSeconds 估
            val fixAge = ((SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) /
                1_000_000_000.0).coerceIn(0.0, 3.0)
            val speedAcc =
                if (location.hasSpeedAccuracy()) location.speedAccuracyMetersPerSecond.toDouble()
                else 1.0

            // 「更多 → 融合测速」：每收到一条定位读一次（SharedPreferences 在内存里，
            // 1 Hz 读一次的开销可以忽略），用户在设置里关掉之后下一个定位周期就生效
            fusion.fusionEnabled = Prefs.fusionOn()

            fusion.ingestGps(
                speedMps = rawMps.toDouble(),
                speedAcc = speedAcc,
                fixAgeSec = fixAge,
                uptime = SystemClock.elapsedRealtimeNanos() / 1_000_000_000.0,
            )
            emit(accuracy)
            logDiag(rawMps.toDouble() * 3.6, fixAge, accuracy)
        }

        if (countDistance && dtMs in 1..5_000) {
            TripTracker.onMove(rawMps, dtMs)
        }
        lastLocation = location
    }

    /** 把融合结果节流到 ~10 Hz 再交给上层，避免 DashHub 被 50 Hz 事件淹没。 */
    private fun emit(accuracy: Float = lastLocation?.accuracy ?: 0f) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastEmitMs < 100L) return
        val kmh = fusion.speedKmh.toFloat()
        // 读数没变就别惊动上层；但静止时也要定期发一次，让"最后更新时间"的判定不断刷新
        if (abs(kmh - lastEmitKmh) < 0.02f && now - lastEmitMs < 1_000L) return
        lastEmitMs = now
        lastEmitKmh = kmh
        trace(now, kmh)
        onSpeed(kmh, accuracy)
    }

    /**
     * 10 Hz 融合输出轨迹，用来**量**抖动，不是给人读的。
     *
     * ```
     * adb shell setprop log.tag.SpeedTrace DEBUG
     * adb logcat -s SpeedTrace
     * ```
     *
     * 默认不打（`isLoggable` 返回 false），发布包里零开销。
     */
    private fun trace(nowMs: Long, kmh: Float) {
        if (!Log.isLoggable(TAG_TRACE, Log.DEBUG)) return
        Log.d(TAG_TRACE, String.format(Locale.US, "t=%d v=%.2f", nowMs, kmh))
    }

    fun lastAccuracy(): Float = lastLocation?.accuracy ?: 0f

    /**
     * 每 2 秒一条诊断。默认不打（`isLoggable` 对 DEBUG 返回 false）。
     *
     * 要标定 [SpeedFusionEngine.gpsInternalLagSeconds] 或排查"表慢半拍"时：
     * ```
     * adb shell setprop log.tag.SpeedFusion DEBUG
     * adb logcat -s SpeedFusion
     * ```
     * 然后边骑边看 `raw` 和 `fused` 差多少、`fixAge` 是多少。`fixAge` 长期在 1 秒以上
     * 说明系统调度重，`gpsInternalLagSeconds` 就得跟着调大。
     */
    private fun logDiag(rawKmh: Double, fixAge: Double, accuracy: Float) {
        if (!Log.isLoggable(TAG, Log.DEBUG)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastDiagMs < 2_000L) return
        lastDiagMs = now
        Log.d(
            TAG,
            String.format(
                Locale.US,
                "raw=%.1f fused=%.1f km/h | fixAge=%.0fms acc=±%.0fm | imu=%s zupt=%s",
                rawKmh, fusion.speedKmh, fixAge * 1000.0, accuracy,
                imuTag(),
                if (fusion.zuptLocked) "锁0" else "-",
            )
        )
    }

    /**
     * 惯导当前状态，一行字说清楚融合为什么没生效：
     * `off` 没装传感器｜`wait` 还没收到数据｜`stale` 被系统掐了｜`reject` 自检判死。
     */
    private fun imuTag(): String = when {
        !imuActive -> "off"
        !fusion.imuReady -> "wait"
        fusion.imuRejected -> "reject"
        !fusion.imuFresh -> "stale"
        else -> "50Hz"
    }
}
