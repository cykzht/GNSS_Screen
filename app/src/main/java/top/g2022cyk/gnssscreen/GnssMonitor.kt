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

    var imuActive: Boolean = false
        private set

    private var lastFixAt = 0L
    private var lastLocation: Location? = null
    private var running = false

    private val gravityVec = FloatArray(3)
    private var hasGravity = false
    private var gyroMag = 0.0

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

    fun gpsAvailable(): Boolean = runCatching {
        lm.allProviders.contains(LocationManager.GPS_PROVIDER)
    }.getOrDefault(false)

    fun gpsEnabled(): Boolean = gpsAvailable() && runCatching {
        lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
    }.getOrDefault(false)

    private fun activeProvider(): String? {
        if (gpsEnabled()) return LocationManager.GPS_PROVIDER
        if (!gpsAvailable() && runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }
                .getOrDefault(false)
        ) {
            return LocationManager.FUSED_PROVIDER
        }
        return null
    }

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

    private fun startImu() {
        val manager = sm ?: return
        val linear = manager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val gravity = manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        if (linear == null || gravity == null) {
            imuActive = false
            return
        }
        val periodUs = 20_000
        val ok = runCatching {
            manager.registerListener(this, gravity, periodUs) and
                manager.registerListener(this, linear, periodUs)
        }.getOrDefault(false)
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

        val accuracy = if (location.hasAccuracy()) location.accuracy else 0f
        val usable = accuracy <= 60f || !hasRecentFix(1_500L)

        if (usable) {
            lastFixAt = SystemClock.elapsedRealtime()

            val fixAge = ((SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) /
                1_000_000_000.0).coerceIn(0.0, 3.0)
            val speedAcc =
                if (location.hasSpeedAccuracy()) location.speedAccuracyMetersPerSecond.toDouble()
                else 1.0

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

    private fun emit(accuracy: Float = lastLocation?.accuracy ?: 0f) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastEmitMs < 100L) return
        val kmh = fusion.speedKmh.toFloat()
        if (abs(kmh - lastEmitKmh) < 0.02f && now - lastEmitMs < 1_000L) return
        lastEmitMs = now
        lastEmitKmh = kmh
        trace(now, kmh)
        onSpeed(kmh, accuracy)
    }

    private fun trace(nowMs: Long, kmh: Float) {
        if (!Log.isLoggable(TAG_TRACE, Log.DEBUG)) return
        Log.d(TAG_TRACE, String.format(Locale.US, "t=%d v=%.2f", nowMs, kmh))
    }

    fun lastAccuracy(): Float = lastLocation?.accuracy ?: 0f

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

    private fun imuTag(): String = when {
        !imuActive -> "off"
        !fusion.imuReady -> "wait"
        fusion.imuRejected -> "reject"
        !fusion.imuFresh -> "stale"
        else -> "50Hz"
    }
}
