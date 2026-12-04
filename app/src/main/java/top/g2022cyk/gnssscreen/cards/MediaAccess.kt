package top.g2022cyk.gnssscreen.cards

import android.content.Context
import top.g2022cyk.gnssscreen.media.MediaRemoteCenter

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
