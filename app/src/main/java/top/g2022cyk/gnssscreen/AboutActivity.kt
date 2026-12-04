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
