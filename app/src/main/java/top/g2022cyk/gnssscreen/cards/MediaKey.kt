package top.g2022cyk.gnssscreen.cards

/**
 * 卡片能响应的动作。
 *
 * 本工程只保留触摸一种操作方式：全屏预览与省电锁屏上的手势最终都换算成这里的
 * 一个值交给 [CardHub.onKey]。名字沿用早期「媒体键」的叫法，是为了让卡片逻辑
 * 与历史版本保持一致（上滑 = 音量 +，左滑 = 下一曲），不涉及任何按键拦截。
 */
enum class MediaKey {
    PLAY_PAUSE,
    PLAY,
    PAUSE,
    NEXT,
    PREVIOUS,
    VOLUME_UP,
    VOLUME_DOWN,
}
