package top.g2022cyk.gnssscreen.notice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import top.g2022cyk.gnssscreen.App
import top.g2022cyk.gnssscreen.MainActivity
import top.g2022cyk.gnssscreen.Prefs
import top.g2022cyk.gnssscreen.R
import top.g2022cyk.gnssscreen.applySystemBarInsets

class NoticeActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_READ_ONLY = "read_only"

        fun intent(context: Context, readOnly: Boolean = false): Intent =
            Intent(context, NoticeActivity::class.java).putExtra(EXTRA_READ_ONLY, readOnly)
    }

    private var readOnly = false
    private var unlocked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_notice)
        findViewById<View>(R.id.noticeRoot).applySystemBarInsets()

        readOnly = intent.getBooleanExtra(EXTRA_READ_ONLY, false)

        val content = findViewById<LinearLayout>(R.id.noticeContent)
        NoticeMarkdown.render(content, NoticeMarkdown.load(this))

        val scroll = findViewById<ScrollView>(R.id.noticeScroll)
        val bar = findViewById<View>(R.id.noticeBar)
        val hint = findViewById<TextView>(R.id.tvNoticeHint)
        val agree = findViewById<TextView>(R.id.btnAgree)
        val deny = findViewById<TextView>(R.id.btnDeny)
        val back = findViewById<TextView>(R.id.btnNoticeBack)

        if (readOnly) {
            bar.visibility = View.GONE
            back.visibility = View.VISIBLE
            back.setOnClickListener { finish() }
            onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = finish()
            })
        } else {
            back.visibility = View.GONE
            agree.isEnabled = false
            agree.alpha = 0.45f
            hint.setText(R.string.notice_hint_locked)
            agree.setOnClickListener { accept() }
            deny.setOnClickListener { quit() }
            onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = quit()
            })
        }

        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            if (!readOnly) checkReachedBottom(scroll, hint, agree)
        }
        scroll.post {
            if (!readOnly) checkReachedBottom(scroll, hint, agree)
        }
    }

    private fun checkReachedBottom(scroll: ScrollView, hint: TextView, agree: TextView) {
        if (unlocked) return
        if (scroll.canScrollVertically(1)) return
        unlocked = true
        agree.isEnabled = true
        agree.alpha = 1f
        hint.setText(R.string.notice_hint_ready)
    }

    private fun accept() {
        Prefs.setNoticeAccepted(true)
        (application as App).onNoticeAccepted()
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun quit() {
        finishAffinity()
    }
}
