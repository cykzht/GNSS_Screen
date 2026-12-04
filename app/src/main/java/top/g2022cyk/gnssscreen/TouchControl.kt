package top.g2022cyk.gnssscreen

import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import top.g2022cyk.gnssscreen.cards.CardHub
import top.g2022cyk.gnssscreen.cards.MediaKey
import kotlin.math.abs

class TouchControl(
    context: Context,
    private val enabled: () -> Boolean,
) {

    interface Host {
        fun onTap() {}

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
                        ay > ax * 2f -> CardHub.onKey(
                            if (farY < 0) MediaKey.VOLUME_UP else MediaKey.VOLUME_DOWN
                        )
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

    private fun tapAction() {
        CardHub.onKey(MediaKey.PLAY_PAUSE)
    }
}
