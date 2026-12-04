package top.g2022cyk.gnssscreen

/**
 * 小哈电池（HBB）BLE 广播名解析：`HBB<序列号>SOC<电量>`。
 *
 * 例：`HBB8903302475SOC033` -> 序列号 `8903302475`，电量 33%。
 *
 * 电量兼容 1~3 位：低电量时固件可能写 `SOC5` 而不是 `SOC005`，
 * 只认三位会在 10% 以下突然没有数据。
 */
object HbbName {

    private val PATTERN = Regex("^HBB([0-9]+)SOC([0-9]{1,3})$")

    data class Parsed(val serial: String, val soc: Int)

    fun parse(name: String?): Parsed? {
        if (name == null) return null
        val match = PATTERN.matchEntire(name) ?: return null
        val soc = match.groupValues[2].toIntOrNull() ?: return null
        if (soc > 100) return null
        return Parsed(match.groupValues[1], soc)
    }
}
