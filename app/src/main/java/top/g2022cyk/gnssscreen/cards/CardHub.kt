package top.g2022cyk.gnssscreen.cards

import android.os.SystemClock
import top.g2022cyk.gnssscreen.Prefs
import top.g2022cyk.gnssscreen.media.MediaRemoteCenter

/**
 * 仪表卡片区的「遥控器」：记住哪张卡片在焦点上、翻到第几条消息、什么时候开始切动画。
 *
 * 它不画东西（绘制在 [CardPainter]），也不读手势（[top.g2022cyk.gnssscreen.TouchControl]
 * 判完调 [onKey]）。这样三条线程各管一摊：
 *
 * - 触摸线程 → [onKey] 改状态；
 * - 投屏线程 → [CardPainter] 读状态画帧；
 * - 主线程 → [load] / [onMessageArrived] 响应设置与通知。
 *
 * 状态都是简单值 + `@Volatile`，没有共享可变对象，读的人不会读到半截。
 */
object CardHub {

    /** 切换动画的时长。20 fps 下也就四五帧，够看出方向、又不至于让画面迟钝。 */
    const val ANIM_MS = 220L

    /** 动画轴：换卡片是上下翻，翻消息是左右翻。 */
    enum class Axis { VERTICAL, HORIZONTAL }

    /**
     * 一帧需要知道的一切，**同一时刻**取的快照。
     *
     * 绘制端原来分三次去读 focus / animProgress / animDir，操作正好插在两次读取之间时，
     * 这一帧就会把「新卡片 + 旧方向」混着画出来，表现为画面抽一下。合成一个对象就没这个问题。
     */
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

    /** 已添加的功能，顺序即翻页顺序。初值留空：Prefs 要在 Application 里 init 之后才可读。 */
    @Volatile
    private var order: List<CardId> = emptyList()

    @Volatile
    var focus: Int = 0
        private set

    /** 消息卡里的游标：0 = 最新一条，越大越旧。 */
    @Volatile
    var messageCursor: Int = 0
        private set

    @Volatile
    private var animStartAt: Long = 0L

    @Volatile
    private var animAxis: Axis = Axis.VERTICAL

    /** 本次动画的方向：+1 向下 / 向右，-1 向上 / 向左。绘制端据此决定从哪边滑进来。 */
    @Volatile
    var animDir: Int = 0
        private set

    // ------------------------------------------------------------------ 生命周期

    @Synchronized
    fun load() {
        order = CardId.parse(Prefs.cardOrder())
        if (focus >= order.size) focus = 0
    }

    fun attachMedia(center: MediaRemoteCenter?) {
        media = center
    }

    /**
     * 只解除「确实是自己挂上去的那个」。
     *
     * 控制台的前台预览和投屏服务各有一个读取器：预览退出时不能把服务挂的那个顶掉，
     * 否则投屏中卡片会突然读不到歌。
     */
    fun detachMedia(center: MediaRemoteCenter?) {
        if (center != null && media === center) media = null
    }

    fun isEnabled(): Boolean = Prefs.cardsOn() && order.isNotEmpty()

    val cards: List<CardId> get() = order

    fun currentCard(): CardId? = order.getOrNull(focus)

    /** 移除/添加卡片之后重置焦点，避免指到不存在的下标。 */
    @Synchronized
    fun reload() {
        load()
        messageCursor = 0
    }

    // ------------------------------------------------------------------ 动画

    /** 0 = 刚开始，1 = 结束。绘制端按这个插值算出偏移和透明度。 */
    fun animProgress(): Float {
        val start = animStartAt
        if (start <= 0L) return 1f
        val elapsed = SystemClock.elapsedRealtime() - start
        if (elapsed >= ANIM_MS) return 1f
        return (elapsed.toFloat() / ANIM_MS).coerceIn(0f, 1f)
    }

    fun animAxis(): Axis = animAxis

    /**
     * 给绘制端的整帧快照：卡片列表、焦点、方向、轴、进度、消息游标全部来自同一时刻。
     * 加锁是为了和触摸线程（[moveFocus] / [moveMessage] 等）互斥，
     * 不会读到「焦点已经换、方向还是上一次」的中间状态。
     */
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

    // ------------------------------------------------------------------ 触摸动作

    /**
     * 手势换算出的全部动作。返回 true 表示这次操作由卡片区接住。
     *
     * | 动作 | 音乐卡 | 消息卡 |
     * |---|---|---|
     * | 音量 + / −（上 / 下滑） | 上下翻卡片（循环） | 上下翻卡片（循环） |
     * | 上一曲（右滑） | 上一首 | 更新的一条消息 |
     * | 下一曲（左滑） | 下一首 | 更早的一条消息 |
     * | 播放 / 暂停（双击） | 切换播放暂停 | 删掉当前这条 |
     */
    fun onKey(key: MediaKey): Boolean {
        if (!isEnabled()) return false
        val card = currentCard() ?: return false

        return when (key) {
            MediaKey.VOLUME_UP -> moveFocus(-1)
            MediaKey.VOLUME_DOWN -> moveFocus(+1)

            // 消息卡上「上一曲」往后翻（更新）、「下一曲」往前翻（更早）：
            // 和音乐卡的直觉一致——「下一曲」永远是"继续往下看"
            MediaKey.PREVIOUS -> if (card == CardId.MESSAGE) moveMessage(-1) else {
                media?.previous(); true
            }

            MediaKey.NEXT -> if (card == CardId.MESSAGE) moveMessage(+1) else {
                media?.next(); true
            }

            MediaKey.PLAY_PAUSE -> if (card == CardId.MESSAGE) deleteCurrentMessage() else {
                media?.togglePlayPause(); true
            }

            // 播放与暂停分开的两条动作，留作以后接别的输入源时直接用
            MediaKey.PLAY -> if (card == CardId.MUSIC) {
                media?.play(); true
            } else true

            MediaKey.PAUSE -> if (card == CardId.MUSIC) {
                media?.pause(); true
            } else true
        }
    }

    /**
     * 上下翻卡片。列表是**循环**的：翻到最后一张再往下就是第一张，反过来也一样，
     * 所以用户不用记「到头了」，一直按就行。
     */
    @Synchronized
    private fun moveFocus(dir: Int): Boolean {
        val size = order.size
        if (size == 0) return false
        // 只有一张卡：没有"另一张"可以翻，别放一个空动画（会看着像闪了一下）
        if (size == 1) return true
        focus = ((focus + dir) % size + size) % size
        messageCursor = 0
        startAnim(Axis.VERTICAL, dir)
        return true
    }

    /** 左右翻消息。到两头就停住——这里不循环，翻到最早的一条再往左没有意义。 */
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

    /**
     * 来新消息了。开着「来消息时置顶卡片」就把焦点直接切到消息卡、回到最新一条，
     * 让骑车的人第一眼看到的就是刚进来的那条。
     */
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

    /** 当前选中的消息（没有就 null）。 */
    fun currentMessage(): MessageStore.Msg? = MessageStore.at(messageCursor)

    /** 交给绘制端的播放快照。 */
    fun nowPlaying(): MediaRemoteCenter.NowPlaying? = media?.current()

    /** 有没有「读取设备通知」权限：音乐卡读会话靠它，消息卡收通知也靠它。 */
    fun hasAccess(context: android.content.Context): Boolean =
        top.g2022cyk.gnssscreen.notify.CardNotifyService.isGranted(context)
}
