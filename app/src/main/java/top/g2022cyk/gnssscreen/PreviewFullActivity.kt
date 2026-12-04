package top.g2022cyk.gnssscreen

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import top.g2022cyk.gnssscreen.cards.MediaAccess

class PreviewFullActivity : AppCompatActivity() {

    private companion object {
        const val MEDIA_TOKEN = "full-preview"
    }

    private var holdingMedia = false

    private val touch by lazy {
        TouchControl(this) { Prefs.touchControl() }.apply {
            host = object : TouchControl.Host {
                override fun onTap() {
                    if (!Prefs.touchControl()) finish()
                }

                override fun onLongPress() = finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_preview_full)
        goImmersive()

        val preview = findViewById<DashboardPreviewView>(R.id.previewFull)
        preview.rounded = false
        preview.onTap = null
        preview.setOnTouchListener { _, event -> touch.onTouch(event) }

        findViewById<TextView>(R.id.tvFullHint).text = getString(
            if (Prefs.touchControl()) R.string.preview_full_hint_touch
            else R.string.preview_full_hint
        )
    }

    override fun onStart() {
        super.onStart()
        if (Prefs.cardsOn() && !holdingMedia) {
            MediaAccess.acquire(this, MEDIA_TOKEN)
            holdingMedia = true
        }
    }

    override fun onStop() {
        super.onStop()
        if (holdingMedia) {
            MediaAccess.release(MEDIA_TOKEN)
            holdingMedia = false
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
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
