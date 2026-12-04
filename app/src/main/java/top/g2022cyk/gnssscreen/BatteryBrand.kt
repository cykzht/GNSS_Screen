package top.g2022cyk.gnssscreen

import java.util.UUID

enum class BatteryBrand(
    val label: String,
    val short: String,
    val idLabel: String,
) {

    XIAOHA("小哈电池（广播直读）", "小哈", "序列号"),
    JBD("嘉佰达 / 小象", "嘉佰达", "MAC"),
    JK("极空 JK", "极空", "MAC"),
    ANT("蚂蚁 ANT", "蚂蚁", "MAC"),
    DALY("达锂 / 百衡 Daly", "达锂", "MAC"),
    YY("彦阳 YYBMS", "彦阳", "MAC");

    val needsGatt: Boolean get() = this != XIAOHA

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

        fun of(key: String?): BatteryBrand =
            entries.firstOrNull { it.name == key } ?: XIAOHA

        fun all(): List<BatteryBrand> = entries.toList()
    }
}
