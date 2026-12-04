package top.g2022cyk.gnssscreen.notify

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon

/**
 * 通知图标的缓存。
 *
 * 为什么不用 `PackageManager.getApplicationIcon()`：Android 11 之后的应用有「包可见性」，
 * 没在清单里声明 `<queries>` 时查别的包会直接抛 NameNotFoundException。就算声明了，
 * 各家 ROM 的图标包也不一定对得上。
 *
 * 通知里自带 `smallIcon`，那就是对方 App 的图标本体，取过来最准，也不用额外权限。
 * 只在第一次收到该应用的通知时解码一次，之后所有卡片共用。
 */
object NotifyIcons {

    private const val SIZE = 96

    /**
     * 通知线程写（[remember]），投屏线程和界面线程读（[get]）。
     * 普通 HashMap 在这种跨线程读写里会读到期中状态，所以两边都加锁
     * （只在第一次收到某个应用的通知时写一次，锁的代价可以忽略）。
     */
    private val cache = HashMap<String, Bitmap?>()

    @Synchronized
    fun remember(pkg: String, icon: Icon?, context: Context) {
        if (cache.containsKey(pkg)) return
        cache[pkg] = runCatching { icon?.loadDrawable(context)?.let { toBitmap(it) } }.getOrNull()
    }

    @Synchronized
    fun get(pkg: String): Bitmap? = cache[pkg]

    private fun toBitmap(drawable: android.graphics.drawable.Drawable): Bitmap {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, SIZE, SIZE)
        drawable.draw(canvas)
        return bitmap
    }
}
