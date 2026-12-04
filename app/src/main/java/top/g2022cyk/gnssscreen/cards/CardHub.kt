package top.g2022cyk.gnssscreen.cards

import android.os.SystemClock
import top.g2022cyk.gnssscreen.Prefs
import top.g2022cyk.gnssscreen.media.MediaRemoteCenter

object CardHub {

    const val ANIM_MS = 220L

    enum class Axis { VERTICAL, HORIZONTAL }

    class Frame(
        val cards: List<CardId> = emptyList(),
        val focus: Int = 0,
        val dir: Int = 0,
        val axis: Axis = Axis.VERTICAL,
        val progress: Float = 1f,
        val cursor: Int = 0,
    )

    @Volatile
    private var media: MediaRemoteCenter? = null

    @Volatile
    private var order: List<CardId> = emptyList()

    @Volatile
    var focus: Int = 0
        private set

    @Volatile
    var messageCursor: Int = 0
        private set

    @Volatile
    private var animStartAt: Long = 0L

    @Volatile
    private var animAxis: Axis = Axis.VERTICAL

    @Volatile
    var animDir: Int = 0
        private set

    @Synchronized
    fun load() {
        order = CardId.parse(Prefs.cardOrder())
        if (focus >= order.size) focus = 0
    }

    fun attachMedia(center: MediaRemoteCenter?) {
        media = center
    }

    fun detachMedia(center: MediaRemoteCenter?) {
        if (center != null && media === center) media = null
    }

    fun isEnabled(): Boolean = Prefs.cardsOn() && order.isNotEmpty()

    val cards: List<CardId> get() = order

    fun currentCard(): CardId? = order.getOrNull(focus)

    @Synchronized
    fun reload() {
        load()
        messageCursor = 0
    }

    fun animProgress(): Float {
        val start = animStartAt
        if (start <= 0L) return 1f
        val elapsed = SystemClock.elapsedRealtime() - start
        if (elapsed >= ANIM_MS) return 1f
        return (elapsed.toFloat() / ANIM_MS).coerceIn(0f, 1f)
    }

    fun animAxis(): Axis = animAxis

    @Synchronized
    fun frame(): Frame {
        val start = animStartAt
        val progress = if (start <= 0L) {
            1f
        } else {
            val elapsed = SystemClock.elapsedRealtime() - start
            if (elapsed >= ANIM_MS) 1f else (elapsed.toFloat() / ANIM_MS).coerceIn(0f, 1f)
        }
        return Frame(order, focus, animDir, animAxis, progress, messageCursor)
    }

    @Synchronized
    private fun startAnim(axis: Axis, dir: Int) {
        animAxis = axis
        animDir = dir
        animStartAt = SystemClock.elapsedRealtime()
    }

    fun onKey(key: MediaKey): Boolean {
        if (!isEnabled()) return false
        val card = currentCard() ?: return false

        return when (key) {
            MediaKey.VOLUME_UP -> moveFocus(-1)
            MediaKey.VOLUME_DOWN -> moveFocus(+1)

            MediaKey.PREVIOUS -> if (card == CardId.MESSAGE) moveMessage(-1) else {
                media?.previous(); true
            }

            MediaKey.NEXT -> if (card == CardId.MESSAGE) moveMessage(+1) else {
                media?.next(); true
            }

            MediaKey.PLAY_PAUSE -> if (card == CardId.MESSAGE) deleteCurrentMessage() else {
                media?.togglePlayPause(); true
            }

            MediaKey.PLAY -> if (card == CardId.MUSIC) {
                media?.play(); true
            } else true

            MediaKey.PAUSE -> if (card == CardId.MUSIC) {
                media?.pause(); true
            } else true
        }
    }

    @Synchronized
    private fun moveFocus(dir: Int): Boolean {
        val size = order.size
        if (size == 0) return false
        if (size == 1) return true
        focus = ((focus + dir) % size + size) % size
        messageCursor = 0
        startAnim(Axis.VERTICAL, dir)
        return true
    }

    @Synchronized
    private fun moveMessage(dir: Int): Boolean {
        val total = MessageStore.count()
        if (total == 0) {
            startAnim(Axis.HORIZONTAL, dir)
            return true
        }
        val next = (messageCursor + dir).coerceIn(0, total - 1)
        if (next != messageCursor) {
            messageCursor = next
            startAnim(Axis.HORIZONTAL, dir)
        }
        return true
    }

    @Synchronized
    private fun deleteCurrentMessage(): Boolean {
        val total = MessageStore.count()
        if (total == 0) return true
        MessageStore.removeAt(messageCursor)
        val left = MessageStore.count()
        messageCursor = messageCursor.coerceIn(0, (left - 1).coerceAtLeast(0))
        startAnim(Axis.HORIZONTAL, 0)
        return true
    }

    @Synchronized
    fun onMessageArrived(pin: Boolean) {
        if (!isEnabled()) return
        val index = order.indexOf(CardId.MESSAGE)
        if (index < 0) return
        messageCursor = 0
        if (!pin) return
        if (focus != index) {
            val dir = if (index > focus) 1 else -1
            focus = index
            startAnim(Axis.VERTICAL, dir)
        } else {
            startAnim(Axis.HORIZONTAL, 0)
        }
    }

    fun currentMessage(): MessageStore.Msg? = MessageStore.at(messageCursor)

    fun nowPlaying(): MediaRemoteCenter.NowPlaying? = media?.current()

    fun hasAccess(context: android.content.Context): Boolean =
        top.g2022cyk.gnssscreen.notify.CardNotifyService.isGranted(context)
}
