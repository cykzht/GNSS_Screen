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

/**
 * 用户须知页。
 *
 * 两种进入方式，靠 [EXTRA_READ_ONLY] 区分：
 * 1. **首次启动**（只读 = false）：底部有「同意并继续 / 不同意，退出」，而且必须把正文
 *    **滑到最底部**才能点同意——免责声明和安全警告得让人真的翻过一遍，
 *    不能一进来就顺手点掉。同意后才写标志、放行权限申请、启动统计 SDK；
 *    不同意直接退出整个应用。
 * 2. **关于软件 → 使用须知**（只读 = true）：没有底部按钮，左上角一个返回，随时可以看。
 *
 * 正文不写在代码里：`assets/notice.md` 是唯一来源，改文案不用改代码，也不用重新理解一遍渲染。
 */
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
            // 只读进来是看，不是签：返回键正常退回上一页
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
            // 首启这条路上返回键等于"不同意"：不能让人按一下就绕过须知进控制台
            onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = quit()
            })
        }

        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            if (!readOnly) checkReachedBottom(scroll, hint, agree)
        }
        // 内容比一屏短（平板/折叠屏）时不会产生滚动事件，布局完自己判断一次
        scroll.post {
            if (!readOnly) checkReachedBottom(scroll, hint, agree)
        }
    }

    /**
     * 滚到底才解锁「同意」。
     *
     * 用 [View.canScrollVertically] 而不是自己算 `content.height - viewport`：
     * ScrollView 有 padding 和 overscroll，手算容易差一截，判早了就等于让人没读完就签。
     * 到底之后再滚回去也不收回——读过就是读过了。
     */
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
        // 友盟只在这里才起来；正式版什么都不做（App 里是空实现）
        (application as App).onNoticeAccepted()
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun quit() {
        // 把整个任务关掉，而不是只退出这一页
        finishAffinity()
    }
}
