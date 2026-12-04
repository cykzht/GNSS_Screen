package top.g2022cyk.gnssscreen

/**
 * 车辆类型：电自 / 电摩。
 *
 * ## 怎么改
 *
 * **只改下面 [`MODE`] 这一行的值**，然后重新编译安装。以前的版本是「在『选择电池』页的
 * 序列号框里敲一串切换码」，那个入口已经拆掉了——车辆类型是**装车时就定死**的属性，
 * 不该由最终用户在搜索框里误触，也不该跟着 SharedPreferences 一起被清数据重置。
 *
 * 电自：[SpeedGaugeView] 的刻度顶格 25，超过 25 也只停在 25，不染色、不解释；
 *       「更多」里没有限速这一块，超速提示整体不存在。
 * 电摩：限速开关、限速刻度、超速变琥珀色全部可用。
 */
object RideMode {

    enum class Mode { EBIKE, MOTO }

    /**
     * 当前车辆类型 —— **这是唯一的开关**。
     *
     * 电自用 [Mode.EBIKE]，电摩改成 [Mode.MOTO]。
     */
    val MODE: Mode = Mode.EBIKE

    fun current(): Mode = MODE

    fun isMoto(): Boolean = MODE == Mode.MOTO
}
