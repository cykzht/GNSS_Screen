package top.g2022cyk.gnssscreen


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
