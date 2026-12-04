package top.g2022cyk.gnssscreen

object RideMode {

    enum class Mode { EBIKE, MOTO }

    val MODE: Mode = Mode.EBIKE

    fun current(): Mode = MODE

    fun isMoto(): Boolean = MODE == Mode.MOTO
}
