package top.g2022cyk.gnssscreen.notify

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon

object NotifyIcons {

    private const val SIZE = 96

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
