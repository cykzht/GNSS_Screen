package top.g2022cyk.gnssscreen.cards

/**
 * 可放进仪表卡片区的功能。
 *
 * 顺序由用户在「详细配置」里定，存的是枚举名（见 [top.g2022cyk.gnssscreen.Prefs.cardOrder]），
 * 以后加新卡片只要往这里补一项、再在 [CardPainter] 里补一段绘制。
 */
enum class CardId {
    /** 音乐播放：读系统里别的播放器的会话，展示封面 / 歌名 / 歌手 / 进度。 */
    MUSIC,

    /** 消息通知：读微信通知，一条一张卡，可左右翻历史。 */
    MESSAGE;

    companion object {
        fun of(name: String?): CardId? = entries.firstOrNull { it.name == name }

        /** 把配置里读出来的字符串转成枚举，认不出的直接丢掉（改过版本也不会崩）。 */
        fun parse(names: List<String>): List<CardId> =
            names.mapNotNull { of(it) }.distinct()
    }
}
