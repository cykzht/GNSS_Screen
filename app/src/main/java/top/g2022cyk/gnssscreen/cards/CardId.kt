package top.g2022cyk.gnssscreen.cards

enum class CardId {
    MUSIC,

    MESSAGE;

    companion object {
        fun of(name: String?): CardId? = entries.firstOrNull { it.name == name }

        fun parse(names: List<String>): List<CardId> =
            names.mapNotNull { of(it) }.distinct()
    }
}
