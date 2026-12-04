package top.g2022cyk.gnssscreen

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import top.g2022cyk.gnssscreen.notice.NoticeActivity

/**
 * 「关于软件」：作者信息、版本、外链入口。
 *
 * 从控制台「更多」卡片下面那一条进来。列表里前四项都是外链（浏览器打开），
 * 第五项是只读的用户须知——从这儿看没有"同意"按钮，纯粹回看。
 *
 * 版本号不在三个工程里各写一份：直接读 PackageManager 的 versionName，
 * 打包时改 gradle 就够了，界面上不会出现"代码写着 1.35、包其实是 1.36"这种事。
 */
class AboutActivity : AppCompatActivity() {

    private companion object {
        const val URL_AUTHOR = "https://space.bilibili.com/122529890"
        const val URL_RELEASE = "https://github.com/cykzht/GNSS_Screen/releases"
        const val URL_ISSUE = "https://github.com/cykzht/GNSS_Screen/issues"
        const val URL_DONATE = "https://space.bilibili.com/122529890"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_about)
        findViewById<View>(R.id.aboutRoot).applySystemBarInsets()

        findViewById<View>(R.id.btnAboutBack).setOnClickListener { finish() }

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: ""

        findViewById<TextView>(R.id.tvAboutVersion).text =
            getString(R.string.about_version, versionName)

        val list = findViewById<LinearLayout>(R.id.listAboutLinks)
        addLink(list, R.string.about_author, R.string.about_author_sub) { open(URL_AUTHOR) }
        addLink(list, R.string.about_update, R.string.about_update_sub) { open(URL_RELEASE) }
        addLink(list, R.string.about_feedback, R.string.about_feedback_sub) { open(URL_ISSUE) }
        addLink(list, R.string.about_donate, R.string.about_donate_sub) { open(URL_DONATE) }
        addLink(list, R.string.about_notice, R.string.about_notice_sub) {
            startActivity(NoticeActivity.intent(this, readOnly = true))
        }
    }

    /** 加一行入口：标题 + 副标题 + 右箭头，除第一行外都带一条分隔线。 */
    private fun addLink(
        list: LinearLayout,
        titleRes: Int,
        subRes: Int,
        onClick: () -> Unit,
    ) {
        if (list.childCount > 0) {
            list.addView(View(this).apply {
                setBackgroundColor(ContextCompat.getColor(this@AboutActivity, R.color.stroke))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (resources.displayMetrics.density + 0.5f).toInt()
                ).apply { marginStart = (18 * resources.displayMetrics.density).toInt() }
            })
        }
        val row = LayoutInflater.from(this)
            .inflate(R.layout.item_about_link, list, false)
        row.findViewById<TextView>(R.id.tvLinkTitle).setText(titleRes)
        row.findViewById<TextView>(R.id.tvLinkSub).setText(subRes)
        row.setOnClickListener { onClick() }
        list.addView(row)
    }

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.about_no_browser, Toast.LENGTH_SHORT).show()
        }
    }
}
