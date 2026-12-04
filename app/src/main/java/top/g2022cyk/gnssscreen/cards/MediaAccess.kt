package top.g2022cyk.gnssscreen.cards

import android.content.Context
import top.g2022cyk.gnssscreen.media.MediaRemoteCenter

/**
 * 媒体读取器的「共享引用」。
 *
 * 会同时想读播放状态的地方有三处：控制台、全屏预览、投屏服务。各自 new 一个的话，
 * 每个都在做 1 秒一轮的会话扫描，而且谁后挂谁就把 [CardHub] 里那个顶掉——
 * 控制台一退出预览，投屏中的卡片就读不到歌了。
 *
 * 所以这里按「持有者 token」计数：第一个来的负责创建并 start，最后一个走的负责 stop。
 * 中途进出（控制台 → 全屏 → 返回）引用数不会掉到 0，读取不中断、也不会重建。
 */
object MediaAccess {

    private val holders = LinkedHashSet<String>()

    private var center: MediaRemoteCenter? = null

    @Synchronized
    fun acquire(context: Context, token: String) {
        if (!holders.add(token)) return
        if (center != null) return

        val created = MediaRemoteCenter(context.applicationContext)
        created.start()
        center = created
        CardHub.attachMedia(created)
    }

    @Synchronized
    fun release(token: String) {
        if (!holders.remove(token)) return
        if (holders.isNotEmpty()) return

        center?.let {
            it.stop()
            CardHub.detachMedia(it)
        }
        center = null
    }

    @Synchronized
    fun hasHolders(): Boolean = holders.isNotEmpty()
}
