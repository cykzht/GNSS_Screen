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

/**
 * 「触摸控制」打开后弹的教学页（横屏）。
 *
 * 底图不是预先截好的图，而是启动时用 [DashboardFrame] 现画一帧仪表：
 * 它和投出去的那块屏用的是**同一套绘制代码**，所以用户换过背景图、调过卡片顺序、
 * 关掉过电量条之后，这里看到的仍然是他自己的仪表，不会有"教程和实际不一样"的问题。
 *
 * 叠在上面的六个手势图标是用户给的 PNG（白色线条、透明底），所以背景必须压一层黑，
 * 否则白线落在浅色表盘上就看不清了。
 *
 * 页面只管"讲一遍"，不参与任何手势判定：真正的触摸逻辑全在 [TouchControl] 里。
 */
class TouchLearnActivity : AppCompatActivity() {

    private companion object {
        /** 教学用的样例数据：给图标一点上下文，别让底图是一块空盘。 */
        const val DEMO_SPEED = 18f
        const val DEMO_SOC = 86
        const val DEMO_LIMIT = 60
    }

    private data class Gesture(val icon: Int, val name: Int, val desc: Int)

    /**
     * 手势清单。顺序就是底部那一排的顺序：先上下（翻卡片），再左右（切歌 / 翻消息），
     * 最后是点击与长按——和用户骑车时的肌肉记忆一致。
     */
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

        // 底图要等 ImageView 量过尺寸再画没意义（Bitmap 是固定 848×480，fitCenter 自己缩放），
        // 但首帧画布在 measure 之前是 0，放到队列里能保证布局已经结束
        findViewById<ImageView>(R.id.ivLearnBg).post { renderDashboard() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) goImmersive()
    }

    // ---------- 底图 ----------

    /**
     * 现画一帧仪表当背景。
     *
     * 任何一步失败都只是没有底图（黑底 + 图标照样能讲清楚），不让教学页因为
     * 画图崩掉——这张图纯装饰，不该成为新的故障点。
     */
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
                // 不画时间：仪表的时间也在左上角，会和页面标题叠在一起
                clock = "",
                clockDx = 0f,
                clockDy = 0f
            )
            frame.render()
        }.getOrNull()
        if (bitmap != null) view.setImageBitmap(bitmap)
    }

    // ---------- 手势格子 ----------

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
            // 固定两行：六条说明长短不一，不占满两行的话六个块的底边会参差不齐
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
