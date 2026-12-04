package top.g2022cyk.gnssscreen.cards

/**
 * 微信通知的「内存车」。
 *
 * 只活在这个进程里：用户明确要求不持久化，关掉 App 重开就清空。
 * 也正因为不落盘，这里不需要数据库、不需要序列化，一个双端队列足够。
 *
 * 线程模型：通知回调在主线程推，投屏线程在绘制时读。所以读写都加锁，
 * 对外只交出**快照**（`toList()`），不留内部引用给别的线程翻。
 */
object MessageStore {

    /** 最多留多少条。骑一次车够翻就行，攒太多会把内存和左右堆叠都撑爆。 */
    const val MAX = 30

    data class Msg(
        val id: Long,
        val pkg: String,
        val sender: String,
        val text: String,
        val at: Long,
    )

    /** 最新的在最前面（下标 0）。 */
    private val items = ArrayDeque<Msg>()
    private var nextId = 1L

    /** 内容版本号，客户端想判断「有没有变」时比这个值就够。 */
    @Volatile
    var version: Int = 0
        private set

    /**
     * 推一条新消息。返回是否真的进了队列。
     *
     * 同一条通知被系统重复回调（更新、重发）时，内容和发件人都没变就直接忽略，
     * 否则卡片上会出现两张一模一样的。
     */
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

    /** 快照：最新的在最前面。 */
    @Synchronized
    fun list(): List<Msg> = items.toList()

    @Synchronized
    fun count(): Int = items.size

    /** 取某一条；越界返回 null（翻页时和到达消息撞在一起是常事）。 */
    @Synchronized
    fun at(index: Int): Msg? = items.getOrNull(index)

    /** 删掉某一条（播放/暂停键的功能）。 */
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
