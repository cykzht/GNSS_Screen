package top.g2022cyk.gnssscreen

import java.util.UUID

/**
 * 支持的电池 / 保护板品牌。
 *
 * 两类设备，取电量的路径完全不同：
 *
 * | 类型 | 代表 | 怎么拿电量 |
 * |---|---|---|
 * | 广播型 | 小哈 | 电量直接写在 BLE 广播名里（`HBB…SOC046`），**不连接**，最省电 |
 * | 连接型 | 嘉佰达 / 极空 / 蚂蚁 / 达锂 / 彦阳 | 必须连上去发请求帧，从应答里取 SOC |
 *
 * 连接型的协议实现见 [BmsGatt]，这里只放「叫什么、怎么认、走哪个通道」。
 *
 * ## 认名字这件事为什么不能做成自动识别
 *
 * 连接型保护板的广播里通常只有名字（没有可用的 service UUID 或厂商数据），
 * 而名字前缀各家都有碰车风险（`DB`、`SP`、`DL` 都太短）。所以做成**先选品牌、再按
 * 该品牌的规则筛**：用户选错品牌就是扫不到设备，而不是扫到一堆别人的板子、连上去读
 * 一段乱码。宁可空列表，也不要给一个看起来像真的错误电量。
 */
enum class BatteryBrand(
    /** 下拉框里显示的名字。 */
    val label: String,
    /** 日志 / 状态行里的短名。 */
    val short: String,
    /** 设备标识存哪：小哈存序列号，其余存 MAC。 */
    val idLabel: String,
) {

    XIAOHA("小哈电池（广播直读）", "小哈", "序列号"),
    JBD("嘉佰达 / 小象", "嘉佰达", "MAC"),
    JK("极空 JK", "极空", "MAC"),
    ANT("蚂蚁 ANT", "蚂蚁", "MAC"),
    DALY("达锂 / 百衡 Daly", "达锂", "MAC"),
    YY("彦阳 YYBMS", "彦阳", "MAC");

    /** 小哈不需要连接，直接读广播。 */
    val needsGatt: Boolean get() = this != XIAOHA

    /**
     * 这个名字是不是这块板。
     *
     * 规则来自 CarWithin / maibms 的 `BMSFamily.identify`，砍掉用不上的品牌后收紧了一档：
     * 只保留「前缀 + 数字」这类真正能站住的写法，`SP` 单独出现不算（改成 `SP04S…` 这种）。
     */
    fun matchesName(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val name = raw.trim().uppercase()
        return when (this) {
            XIAOHA -> HBB_PATTERN.matches(name)
            JBD -> name.startsWith("JBD") || name.startsWith("XIAOXIANG") ||
                name.startsWith("DP04S") || name.startsWith("GJ-") || name.startsWith("嘉佰达") ||
                SP_PATTERN.matches(name) || AP_PATTERN.matches(name)
            JK -> name.startsWith("JK-") || name.startsWith("JK_") || name.startsWith("极空")
            ANT -> name.startsWith("ANT")
            YY -> name.startsWith("YYBMS") || name.startsWith("YY-") ||
                name.startsWith("彦阳") || BT_PATTERN.matches(name)
            DALY -> name.startsWith("DL-") || name.startsWith("DL_") ||
                name.startsWith("DALY") || name.startsWith("达锂") || name.startsWith("百衡")
        }
    }

    /**
     * GATT 通道候选，按顺序试。
     *
     * 同一块板常有新旧两套特征值（比如嘉佰达的 FF00 组和老 FFE0 组），
     * 事先分不清，只能连上去逐个找存在的那个。全试完都没有 = 这块板不兼容。
     */
    fun channels(): List<Channel> = when (this) {
        XIAOHA -> emptyList()
        JBD -> listOf(
            Channel.of("FF00", "FF02", "FF01"),
            Channel.of("FFE0", "FFE1", "FFE1"),
        )
        JK, ANT -> listOf(Channel.of("FFE0", "FFE1", "FFE1"))
        DALY -> listOf(Channel.of("FFF0", "FFF2", "FFF1"))
        YY -> listOf(
            Channel.of("FFE0", "FFE2", "FFE1"),
            Channel.of("FFE0", "FFE1", "FFE1"),
            Channel.of("FEE9", "D44BC439-ABFD-45A2-B575-925416129600", "FEE1"),
            Channel.of("FEE9", "8EC90001-F315-4F60-9FB8-838830DAEA50",
                "8EC90002-F315-4F60-9FB8-838830DAEA50"),
        )
    }

    data class Channel(val service: UUID, val write: UUID, val notify: UUID) {
        companion object {
            /** 4 位写法按 Bluetooth 基址展开；写全了就原样解析。 */
            fun of(service: String, write: String, notify: String) = Channel(
                expand(service), expand(write), expand(notify)
            )

            private fun expand(raw: String): UUID {
                val s = raw.trim().uppercase()
                return if (s.length == 4) {
                    UUID.fromString("0000$s-0000-1000-8000-00805F9B34FB")
                } else {
                    UUID.fromString(s)
                }
            }
        }
    }

    companion object {

        private val HBB_PATTERN = Regex("^HBB[0-9]+SOC[0-9]{1,3}$")
        private val BT_PATTERN = Regex("^BT[0-9]+$")
        private val SP_PATTERN = Regex("^SP[0-9]{2}S[0-9]+.*")
        private val AP_PATTERN = Regex("^AP2[0-9]S.*")

        /** 存进 SharedPreferences 的键；用 name 而不是序号，加品牌时不会把老配置读串。 */
        fun of(key: String?): BatteryBrand =
            entries.firstOrNull { it.name == key } ?: XIAOHA

        /** 给下拉框用。顺序就是这里的声明顺序，小哈在最前面（老用户默认还在这条路上）。 */
        fun all(): List<BatteryBrand> = entries.toList()
    }
}
