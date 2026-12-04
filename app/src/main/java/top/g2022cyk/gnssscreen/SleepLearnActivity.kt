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

class SleepLearnActivity : AppCompatActivity() {

    private companion object {
        const val TICK_MS = 10_000L
    }

    private data class Gesture(val icon: Int, val name: Int, val desc: Int)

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

    private fun buildGestures() {
        val box = findViewById<LinearLayout>(R.id.boxSleepGestures)
        gestures.forEach { box.addView(buildRow(it)) }
    }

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

    private fun goImmersive() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
