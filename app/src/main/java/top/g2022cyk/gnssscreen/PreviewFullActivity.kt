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

/**
 * 双击仪表模拟后进来的全屏预览：横屏、无系统栏，只留仪表画面。
 *
 * 画面来源和手机小窗、投屏流是同一个 [DashboardPreviewView]，所以这里既能当"放大看"，
 * 也能当"摆在车头当第二块仪表"用。单击（确认后）或长按退出。
 *
 * 开了「更多 → 多功能卡片 → 触摸控制」之后，这块屏还能当遥控器：
 * 上/下滑翻卡片、左/右滑切歌翻消息、双击播放暂停，规则见 [TouchControl]。
 */
class PreviewFullActivity : AppCompatActivity() {

    private companion object {
        /** 共享媒体读取器的持有者名：全屏页盖在控制台上，两边各持一份引用。 */
        const val MEDIA_TOKEN = "full-preview"
    }

    private var holdingMedia = false

    private val touch by lazy {
        TouchControl(this) { Prefs.touchControl() }.apply {
            host = object : TouchControl.Host {
                /**
                 * 没开触摸控制时，单击就是退出（和以前一样）。
                 *
                 * 开了之后单击**不再退出**：双击要等第二次抬手，慢半拍的双击会被认成两次单击，
                 * 第一次就把页面关了——骑在车上这么退出去，比多按一会儿烦人得多。
                 * 这时候退出统一走长按，那条路不会被任何手势误触发。
                 */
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
        // 自己接管触摸：预览控件内部那套（单击退出、双击进全屏）在这里都用不上，
        // 而且它会在第一次抬手就退出，双击根本等不到第二下
        preview.onTap = null
        preview.setOnTouchListener { _, event -> touch.onTouch(event) }

        // 底部那行提示说清楚现在怎么退出：开了触摸控制之后单击不再退出
        findViewById<TextView>(R.id.tvFullHint).text = getString(
            if (Prefs.touchControl()) R.string.preview_full_hint_touch
            else R.string.preview_full_hint
        )
    }

    override fun onStart() {
        super.onStart()
        // 投屏时服务已经在读，这里再持一份也只是加计数；没投屏时它保证这里也有画面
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
