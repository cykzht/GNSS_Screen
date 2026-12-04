package top.g2022cyk.gnssscreen

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import top.g2022cyk.gnssscreen.cards.CardHub
import top.g2022cyk.gnssscreen.cards.MediaAccess
import top.g2022cyk.gnssscreen.cast.CastEngine

class CastService : Service() {

    companion object {
        private const val TAG = "CastService"
        private const val CHANNEL_ID = "cast"
        private const val NOTIFY_ID = 0x0CA57
        private const val TOKEN = "cast-service"

        private const val TOKEN_MEDIA = "cast"

        private const val LINK_QUIET_MS = 15_000L

        private const val WATCHDOG_MS = 2_000L

        const val ACTION_START = "top.g2022cyk.gnssscreen.CAST_START"
        const val ACTION_STOP = "top.g2022cyk.gnssscreen.CAST_STOP"

        const val ACTION_CARDS = "top.g2022cyk.gnssscreen.CARDS_REFRESH"

        fun start(context: Context) {
            val intent = Intent(context, CastService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun refreshCards(context: Context) {
            val intent = Intent(context, CastService::class.java).setAction(ACTION_CARDS)
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CastService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }

        fun stopWithReason(reason: String) {
            if (!CastEngine.isRunning) return
            CastEngine.abort(reason)
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var foregrounded = false

    private val handler = Handler(Looper.getMainLooper())

    private var p2pChannel: WifiP2pManager.Channel? = null

    @Volatile private var p2pWasConnected = false

    @Volatile private var linkLost = false

    private var quietLastRound = false

    private val linkWatchdog = object : Runnable {
        override fun run() {
            val age = CastEngine.pongAgeMs()
            if (!CastEngine.isRunning || age < 0 || age <= LINK_QUIET_MS) {
                quietLastRound = false
            } else if (quietLastRound) {
                onLinkLost(getString(R.string.cast_lost_silent, (age / 1000L).toInt()))
            } else {
                quietLastRound = true
                Log.i(TAG, "心跳安静 ${age / 1000}s，再确认一轮")
            }
            handler.postDelayed(this, WATCHDOG_MS)
        }
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    @Suppress("DEPRECATION")
                    val info = intent.getParcelableExtra<NetworkInfo>(
                        WifiP2pManager.EXTRA_NETWORK_INFO
                    )
                    val connected = info?.isConnected == true
                    if (connected) {
                        p2pWasConnected = true
                    } else if (p2pWasConnected) {
                        onLinkLost(getString(R.string.cast_lost_group))
                    }
                }

                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED && p2pWasConnected) {
                        onLinkLost(getString(R.string.cast_lost_wifi))
                    }
                }
            }
        }
    }

    private val engineListener = object : CastEngine.Listener {
        override fun onStatus(status: CastEngine.Status) {
            if (!foregrounded) return
            val manager = getSystemService(NotificationManager::class.java)
            runCatching { manager?.notify(NOTIFY_ID, buildNotification(status)) }
            if (!status.running) stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GnssScreen:cast")
            .apply { setReferenceCounted(false) }
        wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as? android.net.wifi.WifiManager)
            ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "GnssScreen:wifi")
            ?.apply { setReferenceCounted(false) }
        DashHub.hold(TOKEN, this)
        BatteryBle.acquire(TOKEN)
        CastEngine.addListener(engineListener)
        startLinkWatch()
        startCards()
        top.g2022cyk.gnssscreen.notify.CardNotifyService.ensureBound(this, "投屏服务")
    }

    private fun startCards() {
        CardHub.load()
        val on = Prefs.cardsOn()
        if (on) MediaAccess.acquire(this, TOKEN_MEDIA)
    }

    private fun stopCards() {
        MediaAccess.release(TOKEN_MEDIA)
    }

    private fun startLinkWatch() {
        val manager = applicationContext.getSystemService(WifiP2pManager::class.java)
        if (manager != null) {
            p2pChannel = runCatching { manager.initialize(this, Looper.getMainLooper(), null) }
                .getOrNull()
            p2pChannel?.let { channel ->
                runCatching {
                    manager.requestConnectionInfo(channel) { info ->
                        if (info?.groupFormed == true) p2pWasConnected = true
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        }
        runCatching {
            ContextCompat.registerReceiver(this, p2pReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }.onFailure { Log.w(TAG, "P2P 广播注册失败：${it.javaClass.simpleName}") }

        handler.removeCallbacks(linkWatchdog)
        handler.postDelayed(linkWatchdog, WATCHDOG_MS)
    }

    private fun onLinkLost(reason: String) {
        if (linkLost) return
        if (!CastEngine.isRunning) return
        linkLost = true
        Log.i(TAG, "链路断开，结束投屏：$reason")
        CastEngine.abort(reason)
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CARDS) {
            stopCards()
            startCards()
            return START_NOT_STICKY
        }

        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }

        ServiceCompat.startForeground(
            this,
            NOTIFY_ID,
            buildNotification(CastEngine.status()),
            foregroundTypes(),
        )
        foregrounded = true

        if (!CastEngine.isRunning) {
            val host = Prefs.castHost()
            if (host.isBlank()) {
                stopSelf()
                return START_NOT_STICKY
            }
            runCatching { wakeLock?.acquire(6 * 60 * 60 * 1000L) }
            runCatching { wifiLock?.acquire() }
            CastEngine.start(this, host, Prefs.castProfile())
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(linkWatchdog)
        stopCards()
        runCatching { unregisterReceiver(p2pReceiver) }
        runCatching { p2pChannel?.close() }
        p2pChannel = null
        CastEngine.removeListener(engineListener)
        CastEngine.stop()
        foregrounded = false
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        BatteryBle.release(TOKEN)
        DashHub.release(TOKEN)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun foregroundTypes(): Int {
        val connected = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val hasLocation = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasLocation) return connected
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            connected or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            connected
        }
    }

    private fun buildNotification(status: CastEngine.Status): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, CastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val text = if (status.running && status.fps > 0f) {
            getString(R.string.notify_text, status.host, status.kbps)
        } else {
            getString(R.string.notify_text_idle, status.host.ifBlank { Prefs.castHost() })
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast_notify)
            .setContentTitle(getString(R.string.notify_title))
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notify_stop), stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notify_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notify_channel_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }
}
