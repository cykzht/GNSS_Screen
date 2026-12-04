package top.g2022cyk.gnssscreen

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import top.g2022cyk.gnssscreen.cast.CastEngine
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

/**
 * 省电锁屏：投屏跑起来之后，把手机当成一块"只显示时间"的黑屏放在兜里/支架上。
 *
 * 为什么要它：熄屏是最省电的，但不少 ROM 在熄屏后会收紧 BLE 扫描和定位，电量/速度的
 * 数据流会断（[DashHub] 已经能用最后一次电量兜住显示，但速度还是停）。这块黑屏把屏幕
 * 保持在点亮状态同时把亮度压到最低，数据就一直活着，手机也不至于几分钟就耗光电。
 *
 * 三个细节：
 * 1. 时间每隔一分钟换一个位置（随机平移，避开物理像素的烧屏风险）；
 * 2. 单击临时恢复系统亮度 10 秒，够看清一眼；**长按退出**（双击让给触摸盲操了，
 *    见 [TouchControl]）；
 * 3. 切到后台（Home / 锁屏）先把亮度交还系统——别让用户在别的界面里对着一块暗屏摸黑；
 *    回到前台自动恢复最暗，页面本身不退出。
 *
 * 开了「触摸控制 → 省电锁屏下触摸」之后，整块黑屏就是一块盲操面板：
 * 上/下滑翻卡片、左/右滑切歌翻消息、双击播放暂停。屏幕仍然是黑的，不用抬头。
 *
 * 底部那行「长按退出 · 单击临时提亮」只在进入页面的头十几秒出现，之后彻底淡出到 0：
 * 这块屏是长时间常亮的，任何固定不动的亮字都是烧屏源。提示只是教学，不需要一直挂着；
 * 单击提亮时再短暂露一次（顺便换个位置），忘了怎么退出也能重新看到。
 */
class PowerSaveActivity : AppCompatActivity() {

    private companion object {
        /** 最低亮度。0 会被系统当成"跟随系统"，所以给一个很小但不为 0 的值。 */
        const val DIM = 0.02f

        /** 单击提亮后保持多久。 */
        const val BRIGHT_HOLD_MS = 10_000L

        /** 时间挪位置的间隔。 */
        const val MOVE_MS = 60_000L

        const val TICK_MS = 1_000L

        /** 底部操作提示：进页面后亮多久。 */
        const val HINT_LINGER_MS = 12_000L

        /** 单击提亮时提示再露多久。 */
        const val HINT_TAP_MS = 4_000L

        /** 提示的常态透明度，和布局里的 alpha 保持一致。 */
        const val HINT_ALPHA = 0.26f
    }

    private lateinit var root: View
    private lateinit var clockView: TextView
    private lateinit var hintView: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val random = Random(System.currentTimeMillis())
    private val format = DateTimeFormatter.ofPattern("HH:mm")

    /** 提亮到期时刻（elapsedRealtime）；0 表示当前是最暗。 */
    private var brightUntil = 0L

    /** 底部提示是否已经完整露过一次：第一次给足教学时间，之后再回来只露一下。 */
    private var hintShownOnce = false

    /**
     * 进来时投屏是不是在跑：跑过之后停下才值得自动退出。
     *
     * 用 `isRunning` 而不是"已经出画面"判定：仪表刚断线时引擎可能还没发过一帧，
     * 这时候同样得把黑屏收掉，别让用户对着一块只有时间、其实什么都没投的屏。
     */
    private var castWasRunning = false

    private val engineListener = object : CastEngine.Listener {
        override fun onStatus(status: CastEngine.Status) {
            if (status.running) castWasRunning = true
            // 投屏断了（自己结束，或仪表关机/走远被服务收尾）就没什么可省的了，回控制台
            if (castWasRunning && !status.running) runOnUiThread {
                if (!isFinishing && !isDestroyed) finish()
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            clockView.text = LocalTime.now().format(format)
            if (brightUntil > 0 && SystemClock.elapsedRealtime() >= brightUntil) dim()
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val mover = object : Runnable {
        override fun run() {
            moveClock()
            handler.postDelayed(this, MOVE_MS)
        }
    }

    /** 提示到期：淡到 0（alpha 0 的像素完全不发光，等同于熄灭，不用担心它继续烧）。 */
    private val hideHint = Runnable {
        hintView.animate().cancel()
        hintView.animate().alpha(0f).setDuration(600L).start()
    }

    /**
     * 必须 lazy：Activity 的构造函数阶段 `this` 还没有 attach 到 Context，
     * TouchControl 内部会读 `context.resources`，字段初始化时直接放进来的话一启动就 NPE。
     *
     * 退出手势从"双击"改成"长按"：双击现在归触摸盲操用（播放暂停 / 删消息 / 进 CarLife），
     * 两个动作挤在同一个手势上，骑车时根本分不清自己刚才触发的是哪一个。
     * 长按是这块黑屏上唯一"不会顺手做出来"的动作，拿它当出口最安全。
     */
    private val touch by lazy {
        TouchControl(this) { Prefs.touchControl() && Prefs.touchSleep() }.apply {
            host = object : TouchControl.Host {
                /** 单击：临时提亮，顺便把提示再露一下（忘了怎么退出的人会先点一下）。 */
                override fun onTap() {
                    brightenTemporarily()
                    showHint(HINT_TAP_MS)
                }

                override fun onLongPress() = finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_power_save)
        goImmersive()

        root = findViewById(R.id.sleepRoot)
        clockView = findViewById(R.id.tvSleepClock)
        hintView = findViewById(R.id.tvSleepHint)

        // 开了盲操就把手势一起写进提示里：这块屏是黑的，用户看不到任何反馈，
        // 唯一能告诉他"现在划屏有用"的就是这行字
        if (Prefs.touchControl() && Prefs.touchSleep()) {
            hintView.text = getString(R.string.sleep_hint_touch)
        }

        root.setOnTouchListener { _, event ->
            touch.onTouch(event)
        }

        clockView.text = LocalTime.now().format(format)
        CastEngine.addListener(engineListener)
        if (CastEngine.isRunning) castWasRunning = true
    }

    override fun onResume() {
        super.onResume()
        goImmersive()
        dim()
        // 这块页面等于"用户主动要求别锁屏"：只要它在最前面就一直亮着
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(mover)
        handler.post(ticker)
        handler.post(mover)
        clockView.post { moveClock() }
        showHint(if (hintShownOnce) HINT_TAP_MS else HINT_LINGER_MS)
        hintShownOnce = true
    }

    override fun onPause() {
        super.onPause()
        // 交给系统：用户在别的应用里不该看到一块暗屏；页面不结束，回来继续黑屏
        brightUntil = 0L
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        // 离开页面（切后台、锁屏、进二级页）立刻解除常亮，别让整个系统跟着不许灭屏
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(mover)
        handler.removeCallbacks(hideHint)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        CastEngine.removeListener(engineListener)
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        goImmersive()
        // 有些 ROM 在锁屏/多任务切换回来时会把窗口标志重置，这里再补一次，双保险：
        // 布局里的 android:keepScreenOn 是 view 级、这里是 window 级，两个都失效才会掉。
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---------- 亮度 ----------

    private fun dim() {
        brightUntil = 0L
        setBrightness(DIM)
    }

    private fun brightenTemporarily() {
        brightUntil = SystemClock.elapsedRealtime() + BRIGHT_HOLD_MS
        // -1 = 不覆盖，跟随系统亮度
        setBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
    }

    private fun setBrightness(value: Float) {
        val attrs = window.attributes
        if (attrs.screenBrightness == value) return
        attrs.screenBrightness = value
        @Suppress("DEPRECATION")
        window.attributes = attrs
        Log.i("PowerSave", "亮度覆盖 -> $value（-1 表示交还系统）")
    }

    // ---------- 防烧屏 ----------

    /** 在屏幕可用范围里随机挪一下，让同一片像素不要长时间亮着。 */
    private fun moveClock() {
        val parent = clockView.parent as? View ?: return
        val width = clockView.width
        val height = clockView.height
        if (width <= 0 || height <= 0 || parent.width <= 0) return

        val padX = 16f * resources.displayMetrics.density
        val padY = 40f * resources.displayMetrics.density
        // 只在居中区域附近小幅漂移：既能避开同一片像素长时间常亮，又不至于让时间跳到屏幕角落
        val maxX = minOf((parent.width - width) / 2f - padX, parent.width * 0.16f).coerceAtLeast(0f)
        val maxY = minOf((parent.height - height) / 2f - padY, parent.height * 0.12f).coerceAtLeast(0f)

        clockView.translationX = if (maxX <= 0f) 0f else (random.nextFloat() * 2f - 1f) * maxX
        clockView.translationY = if (maxY <= 0f) 0f else (random.nextFloat() * 2f - 1f) * maxY
    }

    /**
     * 露一下底部提示，`durationMs` 之后自动淡出。
     *
     * 除了限时，每次出现还随机挪一点：万一用户反复单击、或者进了十几次页面，
     * 同一个位置累积的点亮时间也不会集中在一排像素上。
     */
    private fun showHint(durationMs: Long) {
        handler.removeCallbacks(hideHint)
        hintView.animate().cancel()
        // 只有提示正挂在屏幕上、位置已经稳定时才有必要挪（width>0）
        val density = resources.displayMetrics.density
        if (hintView.width > 0) {
            val spanX = 10f * density
            val spanY = 6f * density
            hintView.translationX = (random.nextFloat() * 2f - 1f) * spanX
            hintView.translationY = (random.nextFloat() * 2f - 1f) * spanY
        }
        if (hintView.alpha < HINT_ALPHA) {
            hintView.animate().alpha(HINT_ALPHA).setDuration(320L).start()
        }
        handler.postDelayed(hideHint, durationMs)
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
