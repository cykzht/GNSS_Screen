package top.g2022cyk.gnssscreen

import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 「省电锁屏下触摸」打开后弹的教学页（竖屏）。
 *
 * 长相照着 [PowerSaveActivity] 抄：纯黑底 + 居中大号时间，让人一眼认出"就是那块黑屏"。
 * 但**故意不复用那个页面**，原因有三：
 * 1. 它进来就把亮度压到 0.02，教学页字还没看清屏幕就黑了；
 * 2. 它带烧屏漂移，时间会自己挪位置，教学页挪来挪去反而让人以为在闪；
 * 3. 它监听投屏状态、投屏停掉会自己 finish —— 用户可能是在没投屏的时候打开这个开关的。
 *
 * 手势图标和横屏那页是同一批 PNG。两块屏的手势本来就一样，只有两处不同，
 * 文案里已经单独写明（见 [gestures] 的后两条）：双击不跳 CarLife、长按退出的是省电锁屏。
 * 竖屏比横屏多一行「单击」——它在全屏预览里没有对应动作，只在黑屏上用来临时提亮。
 */
class SleepLearnActivity : AppCompatActivity() {

    private companion object {
        /** 秒级刷新没必要：这页只显示时分，十秒一跳足够。 */
        const val TICK_MS = 10_000L
    }

    private data class Gesture(val icon: Int, val name: Int, val desc: Int)

    /**
     * 顺序：先「单击」——它是这块屏上唯一有反馈的动作，也是用户最先需要知道的；
     * 然后跟横屏一致：上下翻卡、左右切歌 / 翻消息、双击、长按。
     */
    private val gestures = listOf(
        Gesture(R.drawable.gesture_single, R.string.gesture_single, R.string.sleep_learn_tap_desc),
        Gesture(R.drawable.gesture_up, R.string.gesture_up, R.string.gesture_up_desc),
        Gesture(R.drawable.gesture_down, R.string.gesture_down, R.string.gesture_down_desc),
        Gesture(R.drawable.gesture_left, R.string.gesture_left, R.string.gesture_left_desc),
        Gesture(R.drawable.gesture_right, R.string.gesture_right, R.string.gesture_right_desc),
        Gesture(R.drawable.gesture_double, R.string.gesture_double, R.string.sleep_gesture_double_desc),
        Gesture(R.drawable.gesture_long, R.string.gesture_long, R.string.sleep_gesture_long_desc)
    )

    private lateinit var clockView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val format = DateTimeFormatter.ofPattern("HH:mm")

    private val ticker = object : Runnable {
        override fun run() {
            clockView.text = LocalTime.now().format(format)
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_sleep_learn)
        goImmersive()

        clockView = findViewById(R.id.tvSleepLearnClock)
        clockView.text = LocalTime.now().format(format)
        findViewById<View>(R.id.btnSleepLearnOk).setOnClickListener { finish() }

        buildGestures()
    }

    override fun onStart() {
        super.onStart()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
    }

    // ---------- 手势清单 ----------

    private fun buildGestures() {
        val box = findViewById<LinearLayout>(R.id.boxSleepGestures)
        gestures.forEach { box.addView(buildRow(it)) }
    }

    /**
     * 一行 = 图标 + 手势名 + 说明。
     *
     * 手势名给了固定宽度：不固定的话「单击」和「双击」后面的说明会跑到两个位置，
     * 七行排下来右边像被啃过。整组靠左、外层整体居中，看起来才是"一列"。
     */
    private fun buildRow(gesture: Gesture): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, dp(7), 0, dp(7))
        }

        row.addView(ImageView(this).apply {
            setImageResource(gesture.icon)
            contentDescription = getString(gesture.name)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        })

        row.addView(TextView(this).apply {
            text = getString(gesture.name)
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(dp(52), ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(12) }
        })

        row.addView(TextView(this).apply {
            text = getString(gesture.desc)
            setTextColor(0x9EFFFFFF.toInt())
            textSize = 12.5f
        })

        return row
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * 藏掉系统栏。
     *
     * 这块页面是照着省电锁屏做的，状态栏那行小时间会和大号时间并排出现（还常常是
     * 12 小时制，两个数字对不上），看着像出了 bug。
     */
    private fun goImmersive() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
