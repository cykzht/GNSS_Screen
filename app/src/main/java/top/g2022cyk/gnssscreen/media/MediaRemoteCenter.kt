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

class MediaRemoteCenter(context: Context) {

    data class NowPlaying(
        val packageName: String,
        val appLabel: String,
        val title: String,
        val artist: String,
        val artwork: Bitmap?,
        val isPlaying: Boolean,
        val durationMs: Long,
        val positionMs: Long,
        val stampAt: Long = SystemClock.elapsedRealtime(),
    ) {
        val canSeek: Boolean get() = durationMs > 0
    }

    companion object {
        private const val TAG = "MediaRemoteCenter"

        private const val TICK_MS = 1000L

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

    private var artwork: Bitmap? = null
    private var artworkSource: MediaMetadata? = null

    private var playing = false
    private var durationMs = 0L

    private var anchorPosition = 0L
    private var anchorTime = 0L

    private var started = false

    @Volatile
    private var latest: NowPlaying? = null

    var onChanged: (NowPlaying?) -> Unit = {}

    var onAccessChanged: () -> Unit = {}

    val hasSessionAccess: Boolean
        get() = runCatching {
            notificationManager?.isNotificationListenerAccessGranted(component) == true
        }.getOrDefault(false)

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

    fun restart() {
        stop()
        start()
    }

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
        latest = snapshot
        onChanged(snapshot)
    }

    fun current(): NowPlaying? = latest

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

    fun togglePlayPause() {
        if (playing) pause() else play()
    }

    fun play() {
        val current = controller ?: return
        if (playing) return
        runCatching { current.transportControls?.play() }
        playing = true
        anchorTime = SystemClock.elapsedRealtime()
        emit()
        handler.postDelayed({ if (started) refresh() }, 350)
    }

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
