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

/**
 * 后台投屏服务。
 *
 * 投屏必须比界面活得久：切到微信、锁屏、去导航，仪表上的画面都不能断。所以真正的
 * [CastEngine] 启动/停止放在这里，界面只是"遥控器"。
 *
 * 三件事一起做才稳：
 * 1. `startForeground`：进程不会被系统回收，通知上能直接停止；
 * 2. `PARTIAL_WAKE_LOCK`：锁屏后 CPU 不休眠，20 fps 的编码循环不会被打断；
 * 3. 占住 [DashHub] 和 BLE 扫描：后台照样有速度、电量，画面才是活的。
 *
 * 服务类型选 `connectedDevice`（对外部设备推流）+ 有定位权限时叠加 `location`
 * （后台持续拿 GPS 速度）。
 *
 * 还负责**看住链路**：仪表关机、手机走远、Wi-Fi 关掉之后，没人再去点「结束投屏」，
 * 服务要自己收尾，否则通知、省电锁屏、按钮全都停在"正在投屏"。两种信号：
 *
 * 1. 系统 P2P 广播说组没了 / Wi-Fi 关了 —— 秒级生效；
 * 2. 心跳还在发但 pong 不再回来（见 [CastEngine.pongAgeMs]）—— 兜住"组还在、
 *    仪表其实已经不回话了"的情况，也给走局域网直连的场景兜底。
 */
class CastService : Service() {

    companion object {
        private const val TAG = "CastService"
        private const val CHANNEL_ID = "cast"
        private const val NOTIFY_ID = 0x0CA57
        private const val TOKEN = "cast-service"

        /** 共享媒体读取器的持有者名。 */
        private const val TOKEN_MEDIA = "cast"

        /** pong 静默多久算断线。心跳 1 秒一拍，15 秒足够盖住偶发丢包。 */
        private const val LINK_QUIET_MS = 15_000L

        /** 链路巡检间隔。 */
        private const val WATCHDOG_MS = 2_000L

        const val ACTION_START = "top.g2022cyk.gnssscreen.CAST_START"
        const val ACTION_STOP = "top.g2022cyk.gnssscreen.CAST_STOP"

        /** 卡片开关/顺序变了：重挂播放器读取，不用重启整个投屏。 */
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

        /**
         * 链路断了：先把状态改成"已结束 + 原因"，让控制台按钮、通知、省电锁屏同一拍收尾。
         *
         * 只改状态、不额外发指令——投屏在跑就说明服务活着，它的状态监听看到
         * `running=false` 会自己 `stopSelf`，撤通知、停引擎、关锁屏都在那一步完成。
         */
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

    /** 这次的投屏是不是建在 P2P 组上。只有"连过又断了"才算断线，别把没连过当成断线。 */
    @Volatile private var p2pWasConnected = false

    /** 已经按断线收过尾，别让广播和心跳巡检各收一次。 */
    @Volatile private var linkLost = false

    /**
     * 上一轮巡检就已经"太安静"了。
     *
     * 连续两轮都安静才收尾，是为了区分两种完全不同的情况：
     * - 仪表真的没了：pong 一直不来，第二轮照样安静 → 结束；
     * - 应用被 ROM 冻了一会儿（熄屏、省电策略）：冻结期间收不到 pong，刚解冻时
     *   `pongAgeMs` 会是一个很大的陈旧值，但下一轮 pong 就恢复了 → 不动它。
     */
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
            // 引擎因为出错/被停止而收尾时，服务自己退出，通知不会挂在那儿
            if (!status.running) stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GnssScreen:cast")
            .apply { setReferenceCounted(false) }
        // 熄屏后 Wi-Fi 会进省电模式，帧间隔被拉长；锁住高性能模式，抖动就没了
        wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as? android.net.wifi.WifiManager)
            ?.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "GnssScreen:wifi")
            ?.apply { setReferenceCounted(false) }
        DashHub.hold(TOKEN, this)
        BatteryBle.acquire(TOKEN)
        CastEngine.addListener(engineListener)
        startLinkWatch()
        startCards()
        // 投屏要跑一整趟，消息卡得有人往里塞东西：监听器没绑上就顺手请系统重绑
        top.g2022cyk.gnssscreen.notify.CardNotifyService.ensureBound(this, "投屏服务")
    }

    /**
     * 多功能卡片的数据源：按「卡片开关」挂上播放器读取器。
     *
     * 卡片的所有操作都来自触摸（全屏预览 / 省电锁屏），服务这边只负责让数据是新的。
     */
    private fun startCards() {
        CardHub.load()
        val on = Prefs.cardsOn()
        // 读播放器：和控制台/全屏预览共用同一个读取器，谁先来谁创建
        if (on) MediaAccess.acquire(this, TOKEN_MEDIA)
    }

    private fun stopCards() {
        MediaAccess.release(TOKEN_MEDIA)
    }

    /**
     * 链路监听起手式。
     *
     * 先问一次当前连接信息：投屏往往是"先连好仪表再点开始"，那个组成立的广播我们没赶上，
     * 不补这一次，后面的"组没了"广播会因为 `p2pWasConnected` 还是 false 而被忽略。
     */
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
        // 和 P2pLink 一样用 EXPORTED：这些是 protected broadcast，只有系统能发，
        // 换成 NOT_EXPORTED 在部分 ROM 上会收不到
        runCatching {
            ContextCompat.registerReceiver(this, p2pReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }.onFailure { Log.w(TAG, "P2P 广播注册失败：${it.javaClass.simpleName}") }

        handler.removeCallbacks(linkWatchdog)
        handler.postDelayed(linkWatchdog, WATCHDOG_MS)
    }

    /**
     * 判定断线：只收一次，带着原因把状态改掉，然后服务退出（`onDestroy` 里会停引擎、
     * 撤通知，省电锁屏那边看到 `running=false` 自己关）。
     */
    private fun onLinkLost(reason: String) {
        if (linkLost) return
        if (!CastEngine.isRunning) return
        linkLost = true
        Log.i(TAG, "链路断开，结束投屏：$reason")
        CastEngine.abort(reason)
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 只有"用户点开始投屏"才会带 ACTION_START。系统粘性重启给的是空 intent，
        // 那时候仪表多半早就不在了，不能再自己往一个死地址推流、把"正在投屏"挂在通知栏
        if (intent?.action == ACTION_CARDS) {
            stopCards()
            startCards()
            return START_NOT_STICKY
        }

        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }

        // 必须在 5 秒内 startForeground，否则系统直接抛 ANR 级异常把服务干掉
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
        // 不参与系统重启：链路断了自己会收尾，被系统杀掉之后也不需要"复活"继续推流
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(linkWatchdog)
        stopCards()
        runCatching { unregisterReceiver(p2pReceiver) }
        runCatching { p2pChannel?.close() }
        p2pChannel = null
        CastEngine.removeListener(engineListener)
        // 已经带着原因停过就别再用"已停止投屏"盖掉它（stop 内部会判重）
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
