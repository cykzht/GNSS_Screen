package top.g2022cyk.gnssscreen

import top.g2022cyk.gnssscreen.cast.CastEngine

/**
 * 一份「仪表该长什么样」的完整快照。
 *
 * 手机上的预览、双击后的全屏页、投屏线程，三处都只读这一个对象，所以改完配置
 * （换背景、调限速、绑电池）不需要各自去刷新，下一次取快照就是新的。
 *
 * 字段是**已经格式化好的字符串或原始数值**：格式化放在 [DashHub] 里做一次，
 * 避免三个渲染点各自拼一遍、拼出不一样的文案。
 */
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
        /** 超速时是否把读数卡在限速值上（只在电摩模式有意义）。 */
        val holdAtLimit: Boolean = true,
        /** 电摩模式。false 表示电自：刻度 25、读数封顶、不出现限速相关的任何提示。 */
        val moto: Boolean = false,
        /** 仪表左上角的时间；空串表示不显示（信息展示里的开关关掉了）。 */
        val clock: String = "",
        /** 时间位置偏移，单位是画面宽 / 高的比例（0~0.4）。 */
        val clockDx: Float = 0f,
        val clockDy: Float = 0f,
        /** 参与定位的卫星数，-1 表示还没拿到。 */
        val satUsed: Int = -1,
        /** 卫星状态文案，空串表示不可用。 */
        val satState: String = "",
    )

    @Volatile
    var current = Snapshot()
        private set

    fun publish(next: Snapshot) {
        current = next
        // 同步喂给投屏线程：预览和仪表画面永远是同一份数据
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
