package top.g2022cyk.gnssscreen

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import top.g2022cyk.gnssscreen.cast.CastEngine
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

class PowerSaveActivity : AppCompatActivity() {

    private companion object {
        const val DIM = 0.02f

        const val BRIGHT_HOLD_MS = 10_000L

        const val MOVE_MS = 60_000L

        const val TICK_MS = 1_000L

        const val HINT_LINGER_MS = 12_000L

        const val HINT_TAP_MS = 4_000L

        const val HINT_ALPHA = 0.26f
    }

    private lateinit var root: View
    private lateinit var clockView: TextView
    private lateinit var hintView: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val random = Random(System.currentTimeMillis())
    private val format = DateTimeFormatter.ofPattern("HH:mm")

    private var brightUntil = 0L

    private var hintShownOnce = false

    private var castWasRunning = false

    private val engineListener = object : CastEngine.Listener {
        override fun onStatus(status: CastEngine.Status) {
            if (status.running) castWasRunning = true
            if (castWasRunning && !status.running) runOnUiThread {
                if (!isFinishing && !isDestroyed) finish()
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            clockView.text = LocalTime.now().format(format)
            if (brightUntil > 0 && SystemClock.elapsedRealtime() >= brightUntil) dim()
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val mover = object : Runnable {
        override fun run() {
            moveClock()
            handler.postDelayed(this, MOVE_MS)
        }
    }

    private val hideHint = Runnable {
        hintView.animate().cancel()
        hintView.animate().alpha(0f).setDuration(600L).start()
    }

    private val touch by lazy {
        TouchControl(this) { Prefs.touchControl() && Prefs.touchSleep() }.apply {
            host = object : TouchControl.Host {
                override fun onTap() {
                    brightenTemporarily()
                    showHint(HINT_TAP_MS)
                }

                override fun onLongPress() = finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_power_save)
        goImmersive()

        root = findViewById(R.id.sleepRoot)
        clockView = findViewById(R.id.tvSleepClock)
        hintView = findViewById(R.id.tvSleepHint)

        if (Prefs.touchControl() && Prefs.touchSleep()) {
            hintView.text = getString(R.string.sleep_hint_touch)
        }

        root.setOnTouchListener { _, event ->
            touch.onTouch(event)
        }

        clockView.text = LocalTime.now().format(format)
        CastEngine.addListener(engineListener)
        if (CastEngine.isRunning) castWasRunning = true
    }

    override fun onResume() {
        super.onResume()
        goImmersive()
        dim()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(mover)
        handler.post(ticker)
        handler.post(mover)
        clockView.post { moveClock() }
        showHint(if (hintShownOnce) HINT_TAP_MS else HINT_LINGER_MS)
        hintShownOnce = true
    }

    override fun onPause() {
        super.onPause()
        brightUntil = 0L
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(mover)
        handler.removeCallbacks(hideHint)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        CastEngine.removeListener(engineListener)
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        goImmersive()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun dim() {
        brightUntil = 0L
        setBrightness(DIM)
    }

    private fun brightenTemporarily() {
        brightUntil = SystemClock.elapsedRealtime() + BRIGHT_HOLD_MS
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
    }

    private fun setBrightness(value: Float) {
        val attrs = window.attributes
        if (attrs.screenBrightness == value) return
        attrs.screenBrightness = value
        @Suppress("DEPRECATION")
        window.attributes = attrs
        Log.i("PowerSave", "亮度覆盖 -> $value（-1 表示交还系统）")
    }

    private fun moveClock() {
        val parent = clockView.parent as? View ?: return
        val width = clockView.width
        val height = clockView.height
        if (width <= 0 || height <= 0 || parent.width <= 0) return

        val padX = 16f * resources.displayMetrics.density
        val padY = 40f * resources.displayMetrics.density
        val maxX = minOf((parent.width - width) / 2f - padX, parent.width * 0.16f).coerceAtLeast(0f)
        val maxY = minOf((parent.height - height) / 2f - padY, parent.height * 0.12f).coerceAtLeast(0f)

        clockView.translationX = if (maxX <= 0f) 0f else (random.nextFloat() * 2f - 1f) * maxX
        clockView.translationY = if (maxY <= 0f) 0f else (random.nextFloat() * 2f - 1f) * maxY
    }

    private fun showHint(durationMs: Long) {
        handler.removeCallbacks(hideHint)
        hintView.animate().cancel()
        val density = resources.displayMetrics.density
        if (hintView.width > 0) {
            val spanX = 10f * density
            val spanY = 6f * density
            hintView.translationX = (random.nextFloat() * 2f - 1f) * spanX
            hintView.translationY = (random.nextFloat() * 2f - 1f) * spanY
        }
        if (hintView.alpha < HINT_ALPHA) {
            hintView.animate().alpha(HINT_ALPHA).setDuration(320L).start()
        }
        handler.postDelayed(hideHint, durationMs)
    }

    private fun goImmersive() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }
}
