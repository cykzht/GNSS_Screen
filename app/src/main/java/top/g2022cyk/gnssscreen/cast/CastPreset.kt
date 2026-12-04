package top.g2022cyk.gnssscreen.cast

/**
 * 仪表投屏的**分辨率**预设。
 *
 * 分辨率不是随便定的：九号仪表只接受和它屏幕一对一的分辨率，喂别的尺寸要么黑屏要么拉伸。
 * 这些数字来自 ninebot_pro / NinebotCast 的实测结论。
 *
 * 帧率和码流不放在这里：它们跟分辨率是**两维**，同一块屏有不同的帧率档（五寸 15/20，
 * 七寸 15/20/25），码流还有标准/低延迟两档。硬编码进枚举会长成一堆
 * 「五寸 20 帧」「五寸 15 帧」这种组合爆炸的条目，所以拆成
 * [CastPreset] × [CastBitrate] × 帧率三个独立维度，实际生效的组合由 [CastProfile] 拼出来。
 *
 * @param fpsOptions 这块屏支持的帧率档，**从低到高**。换分辨率时当前帧率不在这张表里就落到第一档。
 * @param needsKcp 七寸仪表要求 H.264 外面再套一层 KCP（带重传确认），本版未实现，仅保留入口
 */
enum class CastPreset(
    val label: String,
    val width: Int,
    val height: Int,
    val fpsOptions: List<Int>,
    val needsKcp: Boolean,
) {
    FIVE_INCH("五寸 848×480", 848, 480, listOf(15, 20), false),
    SEVEN_INCH("七寸 1024×600（暂不支持）", 1024, 600, listOf(15, 20, 25), true);

    /**
     * 分辨率默认用的帧率：取表里最低的那档。
     *
     * 帧率越低，单帧编码和排空的时间越短，端到端延迟越小，实车操作更跟手；
     * 画面流畅度的损失在 15 fps 上可以接受，所以拿它当默认。
     */
    val defaultFps: Int get() = fpsOptions.first()

    /** 这块屏一帧的间隔，毫秒。预览、外部画面都按它对齐刷新。 */
    fun frameIntervalMs(fps: Int): Long = (1000L / fps.coerceAtLeast(1)).coerceAtLeast(1L)

    companion object {
        fun of(name: String?): CastPreset = when (name) {
            // 老版本里的「五寸轻量（25 帧 / 800 kbps）」已经拆成
            // 「五寸 + 15 帧 + 低延迟码流」，名字留着只为让老用户的配置还能读
            "FIVE_INCH_HUD" -> FIVE_INCH
            else -> entries.firstOrNull { it.name == name } ?: FIVE_INCH
        }
    }
}

/**
 * 码流档位。
 *
 * 两档都够 848×480 的仪表画面用，区别在编码器压力和解码缓冲：
 * 低码率编码更快、网络排空更快，端到端延迟能少几十毫秒，代价是渐变背景会有轻微色带。
 */
enum class CastBitrate(val label: String, val bps: Int) {
    STANDARD("标准 2 Mbps", 2_000_000),
    LOW_LATENCY("低延迟 800 kbps", 800_000);

    companion object {
        fun of(name: String?): CastBitrate =
            entries.firstOrNull { it.name == name } ?: STANDARD
    }
}

/**
 * 一次投屏实际生效的参数组合。所有需要"宽高 / 帧率 / 码率"的地方都从它取，
 * 保证编码器、仪表请求的画布、CarLife 会话、手机预览是同一套数字。
 */
data class CastProfile(
    val preset: CastPreset,
    val fps: Int,
    val bitrate: CastBitrate,
) {
    val width: Int get() = preset.width
    val height: Int get() = preset.height
    val bps: Int get() = bitrate.bps
    val needsKcp: Boolean get() = preset.needsKcp

    /** 一帧的间隔，毫秒。 */
    val frameIntervalMs: Long get() = preset.frameIntervalMs(fps)

    /** 界面上的一行说明，例如「五寸 848×480 · 20 fps · 标准 2 Mbps」。 */
    val label: String get() = "${preset.label} · $fps fps · ${bitrate.label}"

    /**
     * 窄位置用的短标签，例如「五寸 · 20 fps」。
     *
     * 控制台模拟窗右上角只有几十 dp，塞完整 [label] 会把「预览」两个字挤成省略号。
     */
    val shortLabel: String get() = "${preset.label.substringBefore(' ')} · $fps fps"
}
