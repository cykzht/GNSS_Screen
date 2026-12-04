package top.g2022cyk.gnssscreen.cast

enum class CastPreset(
    val label: String,
    val width: Int,
    val height: Int,
    val fpsOptions: List<Int>,
    val needsKcp: Boolean,
) {
    FIVE_INCH("五寸 848×480", 848, 480, listOf(15, 20), false),
    SEVEN_INCH("七寸 1024×600（暂不支持）", 1024, 600, listOf(15, 20, 25), true);

    val defaultFps: Int get() = fpsOptions.first()

    fun frameIntervalMs(fps: Int): Long = (1000L / fps.coerceAtLeast(1)).coerceAtLeast(1L)

    companion object {
        fun of(name: String?): CastPreset = when (name) {
            "FIVE_INCH_HUD" -> FIVE_INCH
            else -> entries.firstOrNull { it.name == name } ?: FIVE_INCH
        }
    }
}

enum class CastBitrate(val label: String, val bps: Int) {
    STANDARD("标准 2 Mbps", 2_000_000),
    LOW_LATENCY("低延迟 800 kbps", 800_000);

    companion object {
        fun of(name: String?): CastBitrate =
            entries.firstOrNull { it.name == name } ?: STANDARD
    }
}

data class CastProfile(
    val preset: CastPreset,
    val fps: Int,
    val bitrate: CastBitrate,
) {
    val width: Int get() = preset.width
    val height: Int get() = preset.height
    val bps: Int get() = bitrate.bps
    val needsKcp: Boolean get() = preset.needsKcp

    val frameIntervalMs: Long get() = preset.frameIntervalMs(fps)

    val label: String get() = "${preset.label} · $fps fps · ${bitrate.label}"

    val shortLabel: String get() = "${preset.label.substringBefore(' ')} · $fps fps"
}
