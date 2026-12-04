package top.g2022cyk.gnssscreen.cards

object MessageStore {

    const val MAX = 30

    data class Msg(
        val id: Long,
        val pkg: String,
        val sender: String,
        val text: String,
        val at: Long,
    )

    private val items = ArrayDeque<Msg>()
    private var nextId = 1L

    @Volatile
    var version: Int = 0
        private set

    @Synchronized
    fun push(pkg: String, sender: String, text: String, at: Long = System.currentTimeMillis()): Boolean {
        val last = items.firstOrNull()
        if (last != null && last.pkg == pkg && last.sender == sender && last.text == text &&
            at - last.at < 5_000L
        ) {
            return false
        }
        items.addFirst(Msg(nextId++, pkg, sender, text, at))
        while (items.size > MAX) items.removeLast()
        version++
        return true
    }

    @Synchronized
    fun list(): List<Msg> = items.toList()

    @Synchronized
    fun count(): Int = items.size

    @Synchronized
    fun at(index: Int): Msg? = items.getOrNull(index)

    @Synchronized
    fun removeAt(index: Int): Boolean {
        if (index !in items.indices) return false
        val victim = items.elementAt(index)
        items.remove(victim)
        version++
        return true
    }

    @Synchronized
    fun clear() {
        if (items.isEmpty()) return
        items.clear()
        version++
    }
}
