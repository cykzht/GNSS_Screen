package top.g2022cyk.gnssscreen

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * 把系统栏占用的高度让出来。
 *
 * 正常情况下 [androidx.core.view.WindowInsetsControllerCompat.hide] 会把状态栏/导航栏藏掉，
 * 此时 insets 为 0，布局就是全屏的；但部分定制 ROM（平板横屏尤其常见）会强行保留状态栏，
 * 那 insets 会带上高度，内容自动往下让，不会和时钟叠在一起。
 */
fun View.applySystemBarInsets() {
    val baseLeft = paddingLeft
    val baseTop = paddingTop
    val baseRight = paddingRight
    val baseBottom = paddingBottom
    ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        view.setPadding(
            baseLeft + bars.left,
            baseTop + bars.top,
            baseRight + bars.right,
            baseBottom + bars.bottom
        )
        insets
    }
}
