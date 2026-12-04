package top.g2022cyk.gnssscreen

import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import top.g2022cyk.gnssscreen.cards.CardHub
import top.g2022cyk.gnssscreen.cards.MediaKey
import kotlin.math.abs

/**
 * 「全屏预览」和「省电锁屏」共用的触摸盲操层。
 *
 * ## 手势 → 动作
 *
 * | 手势 | 动作 |
 * |---|---|
 * | 上滑 / 下滑 | 上一张 / 下一张卡片 |
 * | 左滑 / 右滑 | 下一首 / 上一首；在消息卡上是更早 / 更新的一条 |
 * | 双击 | 播放暂停；消息卡上是删掉这条 |
 *
 * 动作**直接调 [CardHub.onKey]**，[MediaKey] 里的每个值对应一个固定动作：
 * 手怎么划，卡片就怎么动。这是本工程**唯一**的操作方式（早期还有车把方控，
 * 已整体移除），所以不再需要和其他输入源做优先级协调。
 *
 * ## 方向
 *
 * 判定用的是本 View 收到的 `event.x/y`，也就是**画面坐标系**——View 已经跟着屏幕
 * 转过来了。全屏预览是横屏、省电锁屏是竖屏，两边各自"上滑就是往画面上方滑"，
 * 不需要第二套映射。
 *
 * 代价是：手势跟着画面走，不跟重力走。手机横竖颠倒着放时，"上"是画面里的上。
 * 骑行支架上这两种装法都是画面朝人，实际不会有区别。
 *
 * ## 阈值
 *
 * 滑动判定 36 dp，方向要求主轴比副轴大一倍。斜着划不会两个方向都触发；
 * 手指本身的抖动（8 dp 量级）也不会被当成滑动。
 */
class TouchControl(
    context: Context,
    /** 当前该不该响应滑动/双击。两个页面各读各自的开关。 */
    private val enabled: () -> Boolean,
) {

    /** 页面要接的三件事，全部可选。 */
    interface Host {
        /** 一次确认过的单击（双击窗口过去、也没有滑动）。 */
        fun onTap() {}

        /** 长按。两个页面都拿它当退出。 */
        fun onLongPress() {}
    }

    var host: Host? = null

    private val threshold = 36f * context.resources.displayMetrics.density

    private var downX = 0f
    private var downY = 0f
    private var farX = 0f
    private var farY = 0f
    private var swiped = false

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            /** 等双击判定窗口过去才回调，所以双击不会顺带当成单击。 */
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                host?.onTap()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                host?.onLongPress()
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (enabled()) tapAction()
                return true
            }
        }
    )

    /**
     * 挂到页面的根 View 上：`view.setOnTouchListener { _, e -> touch.onTouch(e) }`。
     *
     * 返回 true 表示事件被吃掉——这两个页面本来就是全屏独占的，不需要透传。
     */
    fun onTouch(event: MotionEvent): Boolean {
        gestures.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                farX = 0f
                farY = 0f
                swiped = false
            }

            MotionEvent.ACTION_MOVE -> {
                // 记的是"离按下点最远的那个偏移"，不是最后一个点：
                // 划出去再划回来一点，仍然是滑动
                val dx = event.x - downX
                val dy = event.y - downY
                if (abs(dx) > abs(farX)) farX = dx
                if (abs(dy) > abs(farY)) farY = dy
                if (abs(farX) > threshold || abs(farY) > threshold) swiped = true
            }

            MotionEvent.ACTION_UP -> {
                if (swiped && enabled()) {
                    val ax = abs(farX)
                    val ay = abs(farY)
                    when {
                        // 上下滑：翻卡片。
                        //
                        // 上滑 = 上一张，下滑 = 下一张。这个配对不是随手定的：
                        // 滑动时"手指往哪边推，新卡就从反方向补上来"，而 [CardPainter]
                        // 里 VOLUME_UP 对应的新卡正是从下往上顶、VOLUME_DOWN 是从上往下落。
                        // 早先反过来接（上滑=下一张），手指往上推、卡片却从上面压下来，
                        // 实车上第一下就觉得"反了"。
                        ay > ax * 2f -> CardHub.onKey(
                            if (farY < 0) MediaKey.VOLUME_UP else MediaKey.VOLUME_DOWN
                        )
                        // 左右滑：切歌 / 翻消息。左滑 = 下一首，新内容从右边进来
                        ax > ay * 2f -> CardHub.onKey(
                            if (farX < 0) MediaKey.NEXT else MediaKey.PREVIOUS
                        )
                    }
                }
                swiped = false
            }

            MotionEvent.ACTION_CANCEL -> swiped = false
        }
        return true
    }

    /**
     * 双击的那一下。
     *
     * 交给 [CardHub.onKey] 分派，它自己认得当前卡片：音乐卡切播放、消息卡删一条。
     */
    private fun tapAction() {
        CardHub.onKey(MediaKey.PLAY_PAUSE)
    }
}
