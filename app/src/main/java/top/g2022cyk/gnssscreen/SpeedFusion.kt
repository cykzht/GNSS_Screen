package top.g2022cyk.gnssscreen

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class SpeedFusionEngine {

    var speedKmh = 0.0
        private set

    var forwardG = 0.0
        private set

    var zuptLocked = false
        private set

    var rawGpsKmh = -1.0
        private set

    val imuReady: Boolean get() = lastImuT > 0.0

    var imuRejected = false
        private set

    val imuFresh: Boolean
        get() = lastImuT > 0.0 && lastGpsT > 0.0 && lastImuT >= lastGpsT - IMU_STALE_SEC

    var gpsInternalLagSeconds = 0.6

    var fusionEnabled = false

    private var v = 0.0
    private var pendingCorr = 0.0
    private var lastGpsT = 0.0
    private var lastGpsSpeed = 0.0
    private var prevGpsSpeed = 0.0
    private var hasGps = false

    private var gx = 0.0
    private var gy = 0.0
    private var gz = 0.0
    private var hasGravity = false

    private var fwdX = 0.0
    private var fwdY = 0.0
    private var fwdZ = 0.0
    private var fwdKnown = false

    private var lastImuT = 0.0
    private var filtAx = 0.0
    private var filtAy = 0.0
    private var filtAz = 0.0
    private var biasX = 0.0
    private var biasY = 0.0
    private var biasZ = 0.0
    private var lastFwdAccel = 0.0

    private var lowMotionSince: Double? = null
    private var calmSince: Double? = null

    private var oppositeStreak = 0
    private var oppositeCheckedAt = 0.0

    private var healthGpsDelta = 0.0
    private var healthImuDelta = 0.0
    private var healthSamples = 0

    private class Sample(val t: Double, val a: Double)

    private val accelTrace = ArrayList<Sample>(300)

    fun reset() {
        speedKmh = 0.0
        forwardG = 0.0
        zuptLocked = false
        rawGpsKmh = -1.0
        v = 0.0
        pendingCorr = 0.0
        lastGpsT = 0.0
        lastGpsSpeed = 0.0
        prevGpsSpeed = 0.0
        hasGps = false
        lastImuT = 0.0
        filtAx = 0.0
        filtAy = 0.0
        filtAz = 0.0
        biasX = 0.0
        biasY = 0.0
        biasZ = 0.0
        lastFwdAccel = 0.0
        lowMotionSince = null
        calmSince = null
        oppositeStreak = 0
        oppositeCheckedAt = 0.0
        healthGpsDelta = 0.0
        healthImuDelta = 0.0
        healthSamples = 0
        accelTrace.clear()
    }

    fun ingestGps(
        speedMps: Double,
        speedAcc: Double,
        fixAgeSec: Double,
        uptime: Double,
    ) {
        val gps = max(0.0, speedMps)
        rawGpsKmh = gps * 3.6

        if (!hasGps) {
            v = if (gps < 0.28) 0.0 else gps
            pendingCorr = 0.0
            hasGps = true
            prevGpsSpeed = gps
            lastGpsSpeed = gps
            lastGpsT = uptime
            publish()
            return
        }

        val stillFor = lowMotionSince?.let { uptime - it } ?: 0.0
        val gpsQuiet = gps < 1.5 && gps <= lastGpsSpeed + 0.35

        if (stillFor > 0.65 && v < 0.35 && gpsQuiet) {
            v = 0.0
            pendingCorr = 0.0
            prevGpsSpeed = lastGpsSpeed
            lastGpsSpeed = gps
            lastGpsT = uptime
            publish()
            return
        }

        val imuUsable = lastImuT > 0.0 &&
            (uptime - lastImuT) <= IMU_STALE_SEC &&
            !imuRejected

        if (!fusionEnabled || !imuUsable) {
            val target = if (gps < 0.28) 0.0 else gps
            val dt = (uptime - lastGpsT).coerceIn(0.05, 5.0)
            val alpha = 1.0 - exp(-dt / 0.9)
            v += (target - v) * alpha
            if (v < 0.22 && target <= 0.0) v = 0.0
            pendingCorr = 0.0
            prevGpsSpeed = lastGpsSpeed
            lastGpsSpeed = gps
            lastGpsT = uptime
            publish()
            return
        }

        checkImuHealth(gps, uptime)

        val tau = effectiveLag(fixAgeSec)
        val rawDelta = integrateForward(uptime - tau, uptime)

        val maxAccelDelta = min(7.5, 4.6 * tau)
        val maxBrakeDelta = min(9.5, 6.2 * tau)

        val calmFor = calmSince?.let { uptime - it } ?: 0.0
        var deltaV = if (calmFor > 1.6) {
            0.0
        } else {
            rawDelta.coerceIn(-maxBrakeDelta, maxAccelDelta)
        }

        if (gps - lastGpsSpeed >= 1.0 && deltaV < 0.0 && lastFwdAccel > -1.5) {
            deltaV = 0.0
        }

        val target = if (gps < 0.30 && stillFor > 0.40 && abs(lastFwdAccel) < 0.45) {
            0.0
        } else {
            max(0.0, gps + deltaV)
        }

        var gain = when {
            abs(target - v) >= 2.2 -> 0.88
            calmFor > 1.5 -> 0.85
            abs(lastFwdAccel) > 0.65 -> 0.55
            else -> 0.70
        }
        if (speedAcc > 2.5) gain *= 0.78

        pendingCorr = (target - v) * gain

        prevGpsSpeed = lastGpsSpeed
        lastGpsSpeed = gps
        lastGpsT = uptime
        publish()
    }

    fun ingestImu(
        ax: Double,
        ay: Double,
        az: Double,
        rotMag: Double,
        uptime: Double,
    ) {
        val dt = if (lastImuT > 0.0) (uptime - lastImuT).coerceIn(0.0, 0.12) else 0.0
        lastImuT = uptime
        if (dt <= 0.0) return

        val lp = dt / (0.07 + dt)
        filtAx += (ax - filtAx) * lp
        filtAy += (ay - filtAy) * lp
        filtAz += (az - filtAz) * lp

        val cx = filtAx - biasX
        val cy = filtAy - biasY
        val cz = filtAz - biasZ
        val mag = sqrt(cx * cx + cy * cy + cz * cz)

        val stillSample = mag < 0.34 && rotMag < 0.22
        if (stillSample) {
            if (lowMotionSince == null) lowMotionSince = uptime
        } else {
            lowMotionSince = null
        }
        if (mag < 0.42 && rotMag < 0.65) {
            if (calmSince == null) calmSince = uptime
        } else {
            calmSince = null
        }

        val stillFor = lowMotionSince?.let { uptime - it } ?: 0.0

        if (stillFor > 0.60 && v < 0.6 && lastGpsSpeed < 1.2) {
            val rate = min(0.06, dt * 0.6)
            biasX += (filtAx - biasX) * rate
            biasY += (filtAy - biasY) * rate
            biasZ += (filtAz - biasZ) * rate
            biasX = biasX.coerceIn(-1.2, 1.2)
            biasY = biasY.coerceIn(-1.2, 1.2)
            biasZ = biasZ.coerceIn(-1.2, 1.2)
        }

        if (!fwdKnown && mag > 1.0) {
            val gpsRising = hasGps && lastGpsSpeed > prevGpsSpeed + 0.2
            val starting = v < 0.5
            if (gpsRising || starting) {
                fwdX = cx / mag
                fwdY = cy / mag
                fwdZ = cz / mag
                fwdKnown = true
            }
        }

        val gyroGate = if (v < 1.8) {
            when {
                rotMag > 2.2 -> 0.0
                rotMag > 1.2 -> (2.2 - rotMag) / 1.0
                else -> 1.0
            }
        } else {
            when {
                rotMag > 5.5 -> 0.0
                rotMag > 3.5 -> (5.5 - rotMag) / 2.0
                else -> 1.0
            }
        }

        val deadband = if (v < 0.8) 0.34 else 0.18

        var fwdAccel = if (fwdKnown && mag > deadband && gyroGate > 0.0) {
            val scale = ((mag - deadband) / mag) * gyroGate
            (scale * (cx * fwdX + cy * fwdY + cz * fwdZ)).coerceIn(-10.5, 10.5)
        } else {
            0.0
        }

        val calmFor = calmSince?.let { uptime - it } ?: 0.0
        if (calmFor > 0.80 && v > 1.5) {
            val fade = max(0.0, 1.0 - (calmFor - 0.80) / 0.60)
            fwdAccel *= fade
        }

        if (fwdKnown && hasGps && lastGpsT != oppositeCheckedAt) {
            oppositeCheckedAt = lastGpsT
            if (lastGpsSpeed - prevGpsSpeed > 0.5 && fwdAccel < -0.8) {
                oppositeStreak++
                if (oppositeStreak >= 2) {
                    fwdX = -fwdX
                    fwdY = -fwdY
                    fwdZ = -fwdZ
                    fwdAccel = -fwdAccel
                    oppositeStreak = 0
                }
            } else if (fwdAccel > 0.2) {
                oppositeStreak = 0
            }
        }

        lastFwdAccel = fwdAccel
        forwardG = forwardG * 0.65 + (fwdAccel / 9.80665) * 0.35
        recordAccel(uptime, fwdAccel)

        if (!fusionEnabled) {
            publish()
            return
        }

        var nextV = max(0.0, v + fwdAccel * dt)

        val gpsSlow = !hasGps || lastGpsSpeed < 1.2 ||
            (lastGpsSpeed < 2.5 && lastGpsSpeed <= prevGpsSpeed + 0.15)
        val zupt = (stillFor > 0.45 && nextV < 1.6 && gpsSlow) ||
            (stillFor > 0.80 && gpsSlow && nextV < 3.5)
        zuptLocked = zupt

        if (zupt) {
            pendingCorr = 0.0
            nextV *= max(0.0, 1.0 - dt * 8.0)
            if (nextV < 0.25) nextV = 0.0
        } else if (hasGps && (uptime - lastGpsT) > 4.0 && stillFor > 0.8) {
            nextV *= 0.90
        }

        v = nextV
        if (!zupt) applyCorrection(dt)
        publish()
    }

    private fun checkImuHealth(gps: Double, uptime: Double) {
        if (imuRejected) return
        val gpsDelta = gps - lastGpsSpeed
        if (abs(gpsDelta) < 0.8) return

        healthGpsDelta += abs(gpsDelta)
        healthImuDelta += abs(integrateForward(lastGpsT, uptime))
        healthSamples++

        if (healthSamples >= 8) {
            if (healthImuDelta > healthGpsDelta * 3.0) imuRejected = true
            healthGpsDelta = 0.0
            healthImuDelta = 0.0
            healthSamples = 0
        }
    }

    private fun applyCorrection(dt: Double) {
        if (abs(pendingCorr) > 0.005) {
            val alpha = 1.0 - exp(-dt / 0.14)
            val want = pendingCorr * alpha
            val maxStep = 11.0 * dt
            val applied = want.coerceIn(-maxStep, maxStep)
            pendingCorr -= applied
            v = max(0.0, v + applied)
            if (v < 0.22 && lastGpsSpeed < 0.40 && abs(pendingCorr) < 0.2) {
                v = 0.0
                pendingCorr = 0.0
            }
        }
    }

    private fun publish() {
        val kmh = v * 3.6
        speedKmh = if (kmh < 0.8) 0.0 else kmh
    }

    private fun effectiveLag(fixAge: Double): Double {
        val age = fixAge.coerceIn(0.0, 1.5)
        val internal = gpsInternalLagSeconds.coerceIn(0.0, 2.5)
        return age + internal
    }

    private fun recordAccel(uptime: Double, a: Double) {
        accelTrace.add(Sample(uptime, a))
        if (accelTrace.size > 280) {
            val cutoff = uptime - 4.5
            val idx = accelTrace.indexOfFirst { it.t >= cutoff }
            if (idx > 0) accelTrace.subList(0, idx).clear()
        }
    }

    private fun integrateForward(start: Double, end: Double): Double {
        if (end <= start || accelTrace.isEmpty()) return 0.0
        var total = 0.0
        var prevT = start
        var lastA = 0.0
        for (s in accelTrace) {
            if (s.t <= start) continue
            if (s.t > end) break
            total += s.a * (s.t - prevT).coerceIn(0.0, 0.10)
            prevT = s.t
            lastA = s.a
        }
        total += lastA * (end - prevT).coerceIn(0.0, 0.10)
        return total
    }

    private companion object {
        const val IMU_STALE_SEC = 0.5
    }
}
