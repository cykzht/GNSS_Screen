package top.g2022cyk.gnssscreen.media

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import top.g2022cyk.gnssscreen.notify.CardNotifyService

/**
 * 其他音乐 App 的「读取 + 控制」中心。
 *
 * 音乐卡的数据全部从这里来：读当前在放什么、封面、进度，以及把卡片上的
 * 播放 / 暂停 / 上下曲转发给那个音乐 App。
 *
 * 读取靠 [MediaSessionManager.getActiveSessions]，需要「通知使用权」
 * （由空的 [CardNotifyService] 提供资格，不读取任何通知内容）。
 * 控制用 [MediaController.getTransportControls]，**直接**发给那个音乐 App，
 * 不占用、也不改写手机自己的媒体通道。
 */
class MediaRemoteCenter(context: Context) {

    /** 一次快照：当前正在被读取 / 控制的音乐 */
    data class NowPlaying(
        val packageName: String,
        val appLabel: String,
        val title: String,
        val artist: String,
        val artwork: Bitmap?,
        val isPlaying: Boolean,
        val durationMs: Long,
        val positionMs: Long,
        /** 这份快照生成的时刻（elapsedRealtime），绘制端靠它把进度在两帧之间推平滑。 */
        val stampAt: Long = SystemClock.elapsedRealtime(),
    ) {
        val canSeek: Boolean get() = durationMs > 0
    }

    companion object {
        private const val TAG = "MediaRemoteCenter"

        /** 页面进度刷新间隔（进度条与时间每 1 秒走一格） */
        private const val TICK_MS = 1000L

        /** 最大封面边长，避免大图占内存 */
        private const val MAX_ARTWORK_SIZE = 512
    }

    private val appContext: Context = context.applicationContext
    private val sessionManager: MediaSessionManager? =
        appContext.getSystemService(MediaSessionManager::class.java)
    private val notificationManager: NotificationManager? =
        appContext.getSystemService(NotificationManager::class.java)
    private val component = ComponentName(appContext, CardNotifyService::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val labelCache = HashMap<String, String>()

    private var controller: MediaController? = null
    private var metadata: MediaMetadata? = null

    /** 封面缓存（MusicMetadata 实例换了才重新解码） */
    private var artwork: Bitmap? = null
    private var artworkSource: MediaMetadata? = null

    private var playing = false
    private var durationMs = 0L

    /** 进度锚点：anchorPosition 是 anchorTime（elapsedRealtime）那一刻的进度 */
    private var anchorPosition = 0L
    private var anchorTime = 0L

    private var started = false

    /** 最近一次快照，供投屏线程读取（见 [current]）。 */
    @Volatile
    private var latest: NowPlaying? = null

    /** 快照变化回调；null 表示当前没有可读取的音乐会话 */
    var onChanged: (NowPlaying?) -> Unit = {}

    /** 权限 / 可用性变化（用于刷新页面提示） */
    var onAccessChanged: () -> Unit = {}

    /** 是否已获得「通知使用权」，没有就只能提示用户授权 */
    val hasSessionAccess: Boolean
        get() = runCatching {
            notificationManager?.isNotificationListenerAccessGranted(component) == true
        }.getOrDefault(false)

    /** 每秒推进一次进度并回调，页面据此刷新进度条与时间 */
    private val ticker = object : Runnable {
        override fun run() {
            if (!started) return
            if (controller != null) emit()
            handler.postDelayed(this, TICK_MS)
        }
    }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            if (!started) return@OnActiveSessionsChangedListener
            val target = pick(controllers)
            if (target == null) {
                detach()
                emit()
            } else {
                attach(target)
            }
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(md: MediaMetadata?) {
            if (started) refresh()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            if (started) refresh()
        }

        override fun onSessionDestroyed() {
            if (!started) return
            Log.i(TAG, "被控制的会话已销毁：${controller?.packageName}")
            detach()
            rescan()
        }
    }

    // ------------------------------------------------------------------ 生命周期

    fun start() {
        if (started) return
        started = true

        val manager = sessionManager
        if (!hasSessionAccess || manager == null) {
            Log.w(TAG, "未获得通知使用权，无法读取其他媒体会话")
            emit()
            onAccessChanged()
            return
        }

        val ok = runCatching {
            manager.addOnActiveSessionsChangedListener(sessionsListener, component, handler)
            rescan()
        }.isSuccess

        if (!ok) {
            Log.w(TAG, "注册媒体会话监听失败")
            started = false
            onAccessChanged()
            return
        }

        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, TICK_MS)
    }

    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacks(ticker)
        runCatching { sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener) }
        detach()
    }

    /** 权限可能刚在系统设置里授予：重建监听 */
    fun restart() {
        stop()
        start()
    }

    // ------------------------------------------------------------------ 选择目标

    private fun rescan() {
        val controllers = runCatching { sessionManager?.getActiveSessions(component) }
            .getOrNull()
            .orEmpty()
        val target = pick(controllers)
        if (target == null) {
            detach()
            emit()
        } else {
            attach(target)
        }
    }

    /**
     * 选一个「要读取 / 控制」的会话：
     * 优先正在播放的那个；都没有在播时，选系统排序里的第一条（通常是最近活跃的）。
     * 系统返回的列表已经按优先级排好，本应用自己的会话要排除掉。
     */
    private fun pick(controllers: List<MediaController>?): MediaController? {
        val others = controllers.orEmpty().filter { it.packageName != appContext.packageName }
        return others.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: others.firstOrNull()
    }

    private fun attach(target: MediaController) {
        val current = controller
        if (current != null && current.sessionToken == target.sessionToken) {
            refresh()
            return
        }
        detach()
        controller = target
        runCatching { target.registerCallback(controllerCallback) }
        Log.i(TAG, "开始读取：${target.packageName}")
        refresh()
    }

    private fun detach() {
        val current = controller ?: return
        runCatching { current.unregisterCallback(controllerCallback) }
        controller = null
        metadata = null
        artwork = null
        artworkSource = null
        playing = false
        durationMs = 0L
        anchorPosition = 0L
        anchorTime = 0L
    }

    // ------------------------------------------------------------------ 读取

    private fun refresh() {
        val current = controller ?: return
        metadata = current.metadata

        val state = current.playbackState
        if (state != null) {
            playing = state.state == PlaybackState.STATE_PLAYING
            anchorPosition = state.position.coerceAtLeast(0L)
            anchorTime = state.lastPositionUpdateTime.let {
                if (it > 0L) it else SystemClock.elapsedRealtime()
            }
        }
        durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        artwork = loadArtwork(metadata)
        emit()
    }

    private fun emit() {
        val current = controller
        if (current == null) {
            latest = null
            onChanged(null)
            return
        }

        val md = metadata
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: "未知曲目"
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM)
            ?: ""

        val snapshot = NowPlaying(
            packageName = current.packageName,
            appLabel = appLabelOf(current.packageName),
            title = title,
            artist = artist,
            artwork = artwork,
            isPlaying = playing,
            durationMs = durationMs,
            positionMs = currentPosition()
        )
        // 投屏线程每帧都来要一次，字段读的是这个快照，不直接碰 MediaController
        latest = snapshot
        onChanged(snapshot)
    }

    /**
     * 给绘制线程用的只读快照。
     *
     * 进度是「发快照那一刻」的，投屏端自己按时间外推（见 [top.g2022cyk.gnssscreen.cards.CardPainter]），
     * 这样 20 fps 的画面里秒数不会一秒一跳。
     */
    fun current(): NowPlaying? = latest

    /** 当前进度：播放中按「锚点 + 经过时间」外推，音乐 App 本身很少主动推进度 */
    private fun currentPosition(): Long {
        var position = anchorPosition
        if (playing) {
            val elapsed = SystemClock.elapsedRealtime() - anchorTime
            if (elapsed > 0L) position += elapsed
        }
        if (durationMs > 0L) position = position.coerceIn(0L, durationMs)
        return position
    }

    private fun loadArtwork(md: MediaMetadata?): Bitmap? {
        if (md == null) {
            artwork = null
            artworkSource = null
            return null
        }
        if (md === artworkSource) return artwork
        artworkSource = md

        val raw = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)

        // 新曲目可能没有封面：这里必须把旧封面清掉，否则会一直显示上一首的图
        artwork = if (raw == null) null else downscale(raw)
        return artwork
    }

    private fun downscale(raw: Bitmap): Bitmap {
        val maxSide = maxOf(raw.width, raw.height)
        if (maxSide <= MAX_ARTWORK_SIZE) return raw

        val scale = MAX_ARTWORK_SIZE.toFloat() / maxSide
        return runCatching {
            Bitmap.createScaledBitmap(
                raw,
                (raw.width * scale).toInt().coerceAtLeast(1),
                (raw.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }.getOrDefault(raw)
    }

    private fun appLabelOf(packageName: String): String {
        labelCache[packageName]?.let { return it }
        val label = runCatching {
            val info = appContext.packageManager.getApplicationInfo(packageName, 0)
            appContext.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(packageName)
        labelCache[packageName] = label
        return label
    }

    // ------------------------------------------------------------------ 控制

    /**
     * 播放 / 暂停。
     *
     * 用 [MediaController.TransportControls] 直接下发给音乐 App 的会话，
     * 不占用、也不改写手机自己的媒体通道。
     */
    fun togglePlayPause() {
        if (playing) pause() else play()
    }

    /** 明确要求播放（与暂停分开，供双击之外的动作直接调用）。 */
    fun play() {
        val current = controller ?: return
        if (playing) return
        runCatching { current.transportControls?.play() }
        playing = true
        anchorTime = SystemClock.elapsedRealtime()
        emit()
        // 真实状态可能和我们推测的不一致，稍后再对齐一次
        handler.postDelayed({ if (started) refresh() }, 350)
    }

    /** 明确要求暂停。 */
    fun pause() {
        val current = controller ?: return
        if (!playing) return
        val at = currentPosition()
        runCatching { current.transportControls?.pause() }
        playing = false
        anchorPosition = at
        anchorTime = SystemClock.elapsedRealtime()
        emit()
        handler.postDelayed({ if (started) refresh() }, 350)
    }

    fun next() {
        val current = controller ?: return
        runCatching { current.transportControls?.skipToNext() }
        anchorPosition = 0L
        anchorTime = SystemClock.elapsedRealtime()
        emit()
        handler.postDelayed({ if (started) refresh() }, 400)
    }

    fun previous() {
        val current = controller ?: return
        runCatching { current.transportControls?.skipToPrevious() }
        anchorPosition = 0L
        anchorTime = SystemClock.elapsedRealtime()
        emit()
        handler.postDelayed({ if (started) refresh() }, 400)
    }

    /** 拖动进度条后调用 */
    fun seekTo(positionMs: Long) {
        val current = controller ?: return
        val target = if (durationMs > 0L) positionMs.coerceIn(0L, durationMs) else positionMs
        runCatching { current.transportControls?.seekTo(target) }
        anchorPosition = target
        anchorTime = SystemClock.elapsedRealtime()
        emit()
        handler.postDelayed({ if (started) refresh() }, 350)
    }
}
