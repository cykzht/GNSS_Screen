package top.g2022cyk.gnssscreen

import top.g2022cyk.gnssscreen.cast.CastEngine

object DashState {

    data class Snapshot(
        val speedKmh: Float = 0f,
        val soc: Int = -1,
        val bound: Boolean = false,
        val rangeText: String = "--",
        val rangeValid: Boolean = false,
        val tripText: String = "小计 0.00 km",
        val limitKmh: Int = 60,
        val limitEnabled: Boolean = true,
        val holdAtLimit: Boolean = true,
        val moto: Boolean = false,
        val clock: String = "",
        val clockDx: Float = 0f,
        val clockDy: Float = 0f,
        val satUsed: Int = -1,
        val satState: String = "",
    )

    @Volatile
    var current = Snapshot()
        private set

    fun publish(next: Snapshot) {
        current = next
        CastEngine.update(
            CastEngine.Values(
                speedKmh = next.speedKmh,
                soc = next.soc,
                bound = next.bound,
                rangeText = next.rangeText,
                rangeValid = next.rangeValid,
                tripText = next.tripText,
                limitKmh = next.limitKmh,
                limitEnabled = next.limitEnabled,
                holdAtLimit = next.holdAtLimit,
                moto = next.moto,
                clock = next.clock,
                clockDx = next.clockDx,
                clockDy = next.clockDy,
            )
        )
    }
}
