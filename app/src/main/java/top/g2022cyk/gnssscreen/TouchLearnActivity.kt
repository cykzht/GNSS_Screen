package top.g2022cyk.gnssscreen

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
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
import top.g2022cyk.gnssscreen.cast.DashboardFrame

class TouchLearnActivity : AppCompatActivity() {

    private companion object {
        const val DEMO_SPEED = 18f
        const val DEMO_SOC = 86
        const val DEMO_LIMIT = 60
    }

    private data class Gesture(val icon: Int, val name: Int, val desc: Int)

    private val gestures = listOf(
        Gesture(R.drawable.gesture_up, R.string.gesture_up, R.string.gesture_up_desc),
        Gesture(R.drawable.gesture_down, R.string.gesture_down, R.string.gesture_down_desc),
        Gesture(R.drawable.gesture_left, R.string.gesture_left, R.string.gesture_left_desc),
        Gesture(R.drawable.gesture_right, R.string.gesture_right, R.string.gesture_right_desc),
        Gesture(R.drawable.gesture_double, R.string.gesture_double, R.string.gesture_double_desc),
        Gesture(R.drawable.gesture_long, R.string.gesture_long, R.string.gesture_long_desc)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_touch_learn)
        goImmersive()

        findViewById<View>(R.id.btnLearnOk).setOnClickListener { finish() }

        buildRows()

        findViewById<ImageView>(R.id.ivLearnBg).post { renderDashboard() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
    }

    private fun renderDashboard() {
        val view = findViewById<ImageView>(R.id.ivLearnBg)
        val bitmap = runCatching {
            val frame = DashboardFrame(this, 848, 480)
            frame.update(
                speedKmh = DEMO_SPEED,
                soc = DEMO_SOC,
                bound = true,
                rangeText = "42.6 km",
                rangeValid = true,
                tripText = "小计 3.28 km",
                limitKmh = DEMO_LIMIT,
                limitEnabled = RideMode.isMoto(),
                holdAtLimit = true,
                moto = RideMode.isMoto(),
                clock = "",
                clockDx = 0f,
                clockDy = 0f
            )
            frame.render()
        }.getOrNull()
        if (bitmap != null) view.setImageBitmap(bitmap)
    }

    private fun buildRows() {
        val box = findViewById<LinearLayout>(R.id.boxLearnRows)
        gestures.forEach { box.addView(buildItem(it)) }
    }

    private fun buildItem(gesture: Gesture): View {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(2), 0, dp(2), 0)
        }

        column.addView(ImageView(this).apply {
            setImageResource(gesture.icon)
            contentDescription = getString(gesture.name)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        })

        column.addView(TextView(this).apply {
            text = getString(gesture.name)
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        })

        column.addView(TextView(this).apply {
            text = getString(gesture.desc)
            setTextColor(0xB3FFFFFF.toInt())
            textSize = 10.5f
            minLines = 2
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        })

        return column
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun goImmersive() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
