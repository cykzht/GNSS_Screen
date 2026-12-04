package top.g2022cyk.gnssscreen

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import top.g2022cyk.gnssscreen.cards.CardHub
import top.g2022cyk.gnssscreen.cards.CardId
import top.g2022cyk.gnssscreen.cards.MediaAccess
import top.g2022cyk.gnssscreen.cast.CastEngine
import top.g2022cyk.gnssscreen.cast.Net
import top.g2022cyk.gnssscreen.cast.P2pLink
import top.g2022cyk.gnssscreen.notice.NoticeActivity
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 投屏控制台。
 *
 * 手机不再当仪表用，而是"遥控器 + 监视器"：上面一块实时模拟窗，下面是各项配置。
 * 真正的投屏跑在 [CastService] 里，所以切到后台、锁屏都不影响仪表上的画面。
 *
 * 数据只有一条链路：定位/蓝牙/里程 → [DashHub] → [DashState] → 预览 + 投屏。改配置后
 * 调一次 [DashHub.refresh]，模拟窗和仪表同一拍更新。
 */
class MainActivity : AppCompatActivity() {

    private companion object {
        const val UI_TOKEN = "console-ui"

        /** 共享媒体读取器的持有者名（和服务、全屏预览分开计数）。 */
        const val MEDIA_TOKEN = "console"
        const val THUMB_SAMPLE = 6

        /** 自动连接 + 自动投屏整套流程的兜底时限：查找 12s + 邀请 30s，再留点余量。 */
        const val AUTO_CAST_TIMEOUT_MS = 50_000L

        /** 自动流程里"先确认是否已连接"的等待时间。 */
        const val AUTO_JOIN_DELAY_MS = 1_200L
    }

    // 仪表模拟 / 投屏
    private lateinit var consoleScroll: ScrollView
    private lateinit var preview: DashboardPreviewView
    private lateinit var btnCast: TextView
    private lateinit var btnPowerSave: TextView
    private lateinit var tvCastState: TextView
    private lateinit var tvPreviewPreset: TextView
    private lateinit var tvPreviewHint: TextView

    // 连接仪表
    private lateinit var tvP2pState: TextView
    private lateinit var tvLastDevice: TextView
    private lateinit var layoutPeers: LinearLayout
    private lateinit var tvPeerEmpty: TextView
    private lateinit var btnReconnect: TextView
    private var p2p: P2pLink? = null

    /** 最近一次拿到的设备列表。连上之后要按"已连接"重画一遍，不能等下一轮扫描。 */
    private var lastPeers: List<P2pLink.Peer> = emptyList()

    // 自动投屏（先连仪表，再推画面）
    private lateinit var switchAuto: SwitchMaterial
    private var autoCastPending = false
    private val autoCastTimeout = Runnable {
        if (autoCastPending) {
            autoCastPending = false
            Log.i("MainActivity", "自动连接超时，取消本次自动投屏")
        }
    }

    // 背景
    private lateinit var seekOverlay: SeekBar
    private lateinit var tvOverlayValue: TextView
    private lateinit var bgThumb: ImageView
    private var loadedBgPath: String? = null
    private var loadingThumb = false

    // 信息展示
    private lateinit var switchClock: SwitchMaterial
    private lateinit var switchBattery: SwitchMaterial
    private lateinit var switchCards: SwitchMaterial
    private lateinit var tvCardsDesc: TextView

    /** 控制台是否正持有共享的媒体读取器（用于模拟窗里显示音乐卡）。 */
    private var holdingMedia = false

    // 电池 / 里程
    private lateinit var tvBatteryState: TextView
    private lateinit var tvTripDistance: TextView
    private lateinit var tvTripRange: TextView
    private lateinit var tvTripInfo: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var pendingScan = false
    private var requestedOnce = false

    private val uiTicker = object : Runnable {
        override fun run() {
            refreshCastButton()
            refreshBatteryCard()
            refreshTripCard()
            handler.postDelayed(this, 1_000L)
        }
    }

    private val engineListener = object : CastEngine.Listener {
        override fun onStatus(status: CastEngine.Status) {
            runOnUiThread { if (!isFinishing && !isDestroyed) renderCast(status) }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        DashHub.restartLocationIfNeeded()
        BatteryBle.ensureScanning()
        val scanning = pendingScan
        pendingScan = false
        if (scanning) {
            if (result.values.all { it }) scanP2p() else setP2pState(getString(R.string.cast_p2p_perm))
        }
    }

    private val notifyLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // 拒绝也不影响投屏，只是通知栏看不到停止按钮，所以这里不做任何拦截
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) importImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 须知没同意过：先看须知，控制台到这里就停。不申请权限、不连蓝牙、不启用任何统计。
        if (!Prefs.noticeAccepted()) {
            startActivity(NoticeActivity.intent(this))
            finish()
            return
        }

        // Android 15+ 强制 edge-to-edge，内容会画到状态栏底下，自己把 insets 让出来
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        consoleScroll = findViewById(R.id.consoleScroll)
        consoleScroll.applySystemBarInsets()
        preview = findViewById(R.id.preview)
        btnCast = findViewById(R.id.btnCast)
        btnPowerSave = findViewById(R.id.btnPowerSave)
        tvCastState = findViewById(R.id.tvCastState)
        tvPreviewPreset = findViewById(R.id.tvPreviewPreset)
        tvPreviewHint = findViewById(R.id.tvPreviewHint)
        tvP2pState = findViewById(R.id.tvP2pState)
        tvLastDevice = findViewById(R.id.tvLastDevice)
        layoutPeers = findViewById(R.id.layoutPeers)
        tvPeerEmpty = findViewById(R.id.tvPeerEmpty)
        btnReconnect = findViewById(R.id.btnReconnect)
        switchAuto = findViewById(R.id.switchAuto)
        seekOverlay = findViewById(R.id.seekOverlay)
        tvOverlayValue = findViewById(R.id.tvOverlayValue)
        bgThumb = findViewById(R.id.bgThumb)
        switchClock = findViewById(R.id.switchClock)
        switchBattery = findViewById(R.id.switchBattery)
        tvBatteryState = findViewById(R.id.tvBatteryState)
        tvTripDistance = findViewById(R.id.tvTripDistance)
        tvTripRange = findViewById(R.id.tvTripRange)
        tvTripInfo = findViewById(R.id.tvTripInfo)

        preview.onDoubleTap = {
            startActivity(Intent(this, PreviewFullActivity::class.java))
        }

        btnCast.setOnClickListener { toggleCast() }
        btnPowerSave.setOnClickListener {
            startActivity(Intent(this, PowerSaveActivity::class.java))
        }
        findViewById<View>(R.id.btnPickBg).setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<View>(R.id.btnRemoveBg).setOnClickListener { removeBackground() }
        findViewById<View>(R.id.btnPickBattery).setOnClickListener {
            startActivity(Intent(this, BatteryPickerActivity::class.java))
        }
        findViewById<View>(R.id.btnUnbindBattery).setOnClickListener {
            Prefs.setBatterySerial(null)
            Prefs.setBatteryName(null)
            // 连接型保护板要主动断，不然它还在后台读，界面却显示未绑定
            BmsGatt.unbind()
            BatteryBle.clearReadings()
            batteryBindingChanged()
        }
        findViewById<View>(R.id.btnClearTrip).setOnClickListener {
            TripTracker.clear()
            refreshTripCard()
            DashHub.refresh()
            toast(getString(R.string.st_cleared))
        }
        findViewById<View>(R.id.rowMore).setOnClickListener {
            startActivity(Intent(this, MoreActivity::class.java))
        }
        findViewById<View>(R.id.rowAbout).setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }
        findViewById<TextView>(R.id.tvAboutEntries).text =
            getString(R.string.about_entries, versionName())
        refreshMoreRow()

        setupP2p()
        setupAutoSwitch()
        setupOverlaySeek()
        setupClockSwitch()
        setupBatterySwitch()
        findViewById<View>(R.id.rowClock).setOnClickListener { showClockDialog() }
        setupCardsRow()
        refreshBackground()
        refreshBatteryCard()
        refreshTripCard()
        renderCast(CastEngine.status())

        CastEngine.addListener(engineListener)

    }

    override fun onStart() {
        super.onStart()
        DashHub.hold(UI_TOKEN, this)
        BatteryBle.ensureScanning()
        handler.removeCallbacks(uiTicker)
        handler.post(uiTicker)
    }

    override fun onResume() {
        super.onResume()
        refreshBackground()
        refreshBatteryCard()
        refreshTripCard()
        refreshMoreRow()
        // 从「详细配置」回来可能改了功能与顺序：重读配置并重画预览
        refreshCardsRow()
        syncPreviewMedia()
        renderCast(CastEngine.status())
        requestPermissions()
        // 授权过 ≠ 系统把监听器绑上来了：没绑上就收不到微信，这里的重绑请求是唯一补救
        top.g2022cyk.gnssscreen.notify.CardNotifyService.ensureBound(this, "控制台")
        // 从「更多」回来可能换了分辨率，模拟窗要按新比例重新量一次
        preview.requestLayout()
        preview.invalidate()
        // 自动投屏 = 先自动连仪表，连上之后再推画面（见 maybeAutoCast）
        maybeAutoCast()
    }

    override fun onStop() {
        super.onStop()
        releaseMediaHold()
        handler.removeCallbacks(uiTicker)
        // 界面只是"放手的持有者"：投屏还在跑时，服务那边仍然占着数据流
        DashHub.release(UI_TOKEN)
        TripTracker.flush()
    }

    override fun onDestroy() {
        CastEngine.removeListener(engineListener)
        handler.removeCallbacks(autoCastTimeout)
        handler.removeCallbacks(autoJoinStep)
        autoCastPending = false
        p2p?.listener = null
        p2p?.close()
        p2p = null
        super.onDestroy()
    }

    // ---------- 投屏 ----------

    private fun toggleCast() {
        if (CastEngine.isRunning) {
            CastService.stop(this)
            return
        }
        startCast(silent = false)
    }

    private fun startCast(silent: Boolean) {
        var host = Prefs.castHost().trim()
        if (host.isBlank()) host = Net.wifiGateway(this) ?: ""
        if (host.isBlank()) {
            if (!silent) {
                toast(getString(R.string.cast_need_config))
                startActivity(Intent(this, MoreActivity::class.java))
            }
            return
        }
        Prefs.setCastHost(host)
        ensureNotifyPermission()
        ensurePowerExemption()
        CastService.start(this)
    }

    /**
     * 「打开 App 自动投屏」的完整流程：先把仪表连上，拿到组主地址，再开始推流。
     *
     * 以前是直接 startCast，地址还是上一次存的，仪表没连上就一直"正在连接"。
     * 现在只要存过上次设备就先走 P2P 重连，连上（[applyJoined]）才真正开投。
     */
    private fun maybeAutoCast() {
        if (!Prefs.castAuto() || CastEngine.isRunning) return
        if (autoCastPending) return
        // 没有「附近的设备」权限时 connect 会直接失败，先让 requestPermissions 去要；
        // 授予后系统会重新回调 onResume，那时再走一遍自动流程。
        if (missingP2pPermissions().isNotEmpty()) return
        val link = p2p
        // 已经连着了：直接投
        if (link != null && link.phase == P2pLink.Phase.CONNECTED) {
            startCast(silent = true)
            return
        }
        val mac = Prefs.castDeviceMac()
        // 没连过 Wi-Fi Direct（例如一直走局域网）：保持旧行为，按存下来的地址直投
        if (link == null || mac.isBlank()) {
            startCast(silent = true)
            return
        }
        autoCastPending = true
        setP2pState(getString(R.string.cast_p2p_auto_connecting))
        // 进程可能是被系统杀掉后重开的：P2P 组也许还在，只是本地对象不知道。
        // 先问一次连接信息，等它回来再决定"直接投"还是"重新邀请"。
        link.refresh()
        handler.removeCallbacks(autoJoinStep)
        handler.postDelayed(autoJoinStep, AUTO_JOIN_DELAY_MS)
        handler.removeCallbacks(autoCastTimeout)
        handler.postDelayed(autoCastTimeout, AUTO_CAST_TIMEOUT_MS)
    }

    /** 自动流程第二步：确认没连之后才真的去邀请。 */
    private val autoJoinStep = Runnable {
        if (!autoCastPending) return@Runnable
        val link = p2p ?: run { autoCastPending = false; return@Runnable }
        if (link.phase == P2pLink.Phase.CONNECTED) {
            autoCastPending = false
            handler.removeCallbacks(autoCastTimeout)
            startCast(silent = true)
            return@Runnable
        }
        if (link.busy) {
            // 上一次邀请还在飞：不跟它抢，交给它的结果
            autoCastPending = false
            return@Runnable
        }
        link.join(Prefs.castDeviceName(), Prefs.castDeviceMac())
    }

    private fun renderCast(status: CastEngine.Status) {
        if (isFinishing || isDestroyed) return
        val running = status.running
        btnCast.text = getString(if (running) R.string.cast_stop else R.string.cast_start)
        btnCast.setBackgroundResource(
            if (running) R.drawable.bg_cast_button_live else R.drawable.bg_cast_button
        )
        // 只有投屏真正跑起来（有帧 / 收到仪表回应）才给「省电锁屏」入口
        val live = running && (status.pong || status.fps > 0f)
        btnPowerSave.visibility = if (live) View.VISIBLE else View.GONE
        tvCastState.text = when {
            running && status.pong -> getString(R.string.cast_state_live, status.kbps)
            running && status.fps > 0f -> getString(R.string.cast_state_sending)
            running -> getString(R.string.cast_state_connecting, status.host)
            status.message.startsWith("投屏失败") -> status.message
            // 断线自动收尾也要说清楚原因，别只留一句"未投屏"
            status.message.contains("已自动结束投屏") -> status.message
            else -> getString(R.string.cast_state_idle)
        }
        tvPreviewPreset.text = Prefs.castProfile().shortLabel
    }

    private fun refreshCastButton() {
        renderCast(CastEngine.status())
    }

    /** 熄屏续投的前提。
     *
     * MIUI / HyperOS 这类 ROM 在屏幕熄灭后会「冻结」进程，连 PARTIAL_WAKE_LOCK 都会被它禁用，
     * 投屏线程直接停住。只有用户把本应用加进电池优化白名单（MIUI 里叫「无限制」）才放行，
     * 所以第一次投屏时提示一次，之后不再打扰。
     */
    private fun ensurePowerExemption() {
        if (Prefs.powerPrompted()) return
        val power = getSystemService(POWER_SERVICE) as PowerManager
        if (power.isIgnoringBatteryOptimizations(packageName)) {
            Prefs.setPowerPrompted()
            return
        }
        Prefs.setPowerPrompted()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.power_title)
            .setMessage(R.string.power_msg)
            .setPositiveButton(R.string.power_open) { _, _ -> openBatterySettings() }
            .setNegativeButton(R.string.power_skip, null)
            .show()
    }

    private fun openBatterySettings() {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        val launched = runCatching { startActivity(direct) }.isSuccess
        if (!launched) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun ensureNotifyPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // ---------- 连接仪表（P2P） ----------

    private fun setupP2p() {
        renderLastDevice()
        val link = P2pLink(this)
        p2p = link
        link.listener = object : P2pLink.Listener {
            override fun onState(text: String) = setP2pState(text)

            override fun onPeers(peers: List<P2pLink.Peer>) = renderPeers(peers)

            override fun onJoined(host: String, name: String, mac: String) {
                // 显式指定外层接收者：直写 onJoined 会解析成匿名对象自己的方法，无限递归
                this@MainActivity.applyJoined(host, name, mac)
            }

            override fun onScanFinished(count: Int) {
                if (count == 0) setP2pState(getString(R.string.cast_p2p_found_zero))
            }

            override fun onConnectionLost() {
                // 组没了：列表里那一行不能再写"已连接"
                renderPeers(lastPeers)
                setP2pState(getString(R.string.cast_p2p_dropped))
                // 正在投就立刻收尾。服务里也有同样的监听（后台投屏时只有它活着），
                // 两边都走 stopWithReason，状态和提示是同一份。
                CastService.stopWithReason(getString(R.string.cast_lost_group))
            }
        }
        findViewById<TextView>(R.id.btnScanP2p).setOnClickListener { requestScan() }
        btnReconnect.setOnClickListener { reconnect() }
        findViewById<TextView>(R.id.btnDisconnect).setOnClickListener {
            p2p?.disconnect()
            setP2pState(getString(R.string.cast_p2p_idle))
            renderPeers(lastPeers)
        }
        findViewById<TextView>(R.id.btnManual).setOnClickListener { showManualDialog() }
        if (!link.open()) findViewById<TextView>(R.id.btnScanP2p).isEnabled = false
    }

    private fun requestScan() {
        val missing = missingP2pPermissions()
        if (missing.isNotEmpty()) {
            pendingScan = true
            permissionLauncher.launch(missing)
            return
        }
        // Android 12 及以下，P2P 扫描挂在定位开关上
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
            !(getSystemService(LOCATION_SERVICE) as android.location.LocationManager).isLocationEnabled
        ) {
            setP2pState(getString(R.string.cast_p2p_need_location))
            return
        }
        scanP2p()
    }

    private fun missingP2pPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.NEARBY_WIFI_DEVICES
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        return list.toTypedArray()
    }

    private fun scanP2p() {
        p2p?.scan()
    }

    private fun reconnect() {
        val mac = Prefs.castDeviceMac()
        if (mac.isBlank()) {
            toast(getString(R.string.cast_p2p_no_last))
            showManualDialog()
            return
        }
        p2p?.join(Prefs.castDeviceName(), mac)
    }

    private fun renderLastDevice() {
        val name = Prefs.castDeviceName()
        val mac = Prefs.castDeviceMac()
        tvLastDevice.text = when {
            mac.isBlank() -> getString(R.string.cast_p2p_last_none)
            name.isBlank() -> getString(R.string.cast_p2p_last_noname, mac)
            else -> getString(R.string.cast_p2p_last, name, mac)
        }
        btnReconnect.isEnabled = mac.isNotBlank()
        btnReconnect.alpha = if (mac.isNotBlank()) 1f else 0.4f
    }

    private fun renderPeers(peers: List<P2pLink.Peer>) {
        if (isFinishing || isDestroyed) return
        lastPeers = peers
        layoutPeers.removeAllViews()
        tvPeerEmpty.visibility = if (peers.isEmpty()) View.VISIBLE else View.GONE
        val link = p2p
        // 只有"正在扫描"时才用设备数量盖掉状态行：
        // 否则邀请结果（已邀请/超时提示）一秒钟就会被一次 peer 刷新冲掉，用户根本看不到。
        val scanningNow = link?.phase == P2pLink.Phase.SCANNING
        if (peers.isEmpty()) {
            if (scanningNow) setP2pState(getString(R.string.cast_p2p_found_zero))
            return
        }
        if (scanningNow) setP2pState(getString(R.string.cast_p2p_found, peers.size))
        // 系统直连页在邀请阶段就把那一行标成「已邀请」，这里保持一致：
        // peer 列表本身可能还没刷新，但"我邀请的是它"这件事我们是知道的。
        val inviting = link?.phase == P2pLink.Phase.INVITING
        val invitingMac = link?.invitingMac
        // 连上之后系统那份 peer.status 可能还挂着 INVITED（它不会为这个再广播一次），
        // 所以以我们自己确认过的 connectedMac 为准，否则列表会一直写着"已邀请"。
        val connectedMac = link?.connectedMac
        peers.sortedWith(
            compareByDescending<P2pLink.Peer> { it.name.startsWith("DIRECT-", ignoreCase = true) }
                .thenBy { it.name.lowercase() }
        ).forEach { peer ->
            val row = layoutInflater.inflate(R.layout.item_p2p_peer, layoutPeers, false)
            row.findViewById<TextView>(R.id.tvPeerName).text = peer.name
            row.findViewById<TextView>(R.id.tvPeerMac).text = peer.mac
            val connected = connectedMac != null && connectedMac == peer.mac
            val target = !connected && inviting && invitingMac == peer.mac
            val state = row.findViewById<TextView>(R.id.tvPeerStatus)
            state.text = when {
                connected -> getString(R.string.cast_p2p_row_connected)
                target -> getString(R.string.cast_p2p_row_invited)
                peer.status == WifiP2pDevice.CONNECTED -> getString(R.string.cast_p2p_row_connected)
                else -> peer.statusText
            }
            state.setTextColor(
                when {
                    connected -> getColor(R.color.accent)
                    target -> getColor(R.color.warn)
                    peer.status == WifiP2pDevice.CONNECTED -> getColor(R.color.accent)
                    peer.status == WifiP2pDevice.AVAILABLE -> getColor(R.color.text_secondary)
                    else -> getColor(R.color.warn)
                }
            )
            row.setOnClickListener {
                if (connected) {
                    toast(getString(R.string.cast_p2p_already_connected))
                    return@setOnClickListener
                }
                if (inviting) {
                    // 邀请还在飞，重复提交只会把系统搞成 BUSY
                    toast(getString(R.string.cast_p2p_inviting_busy))
                    return@setOnClickListener
                }
                Prefs.setCastDevice(peer.name, peer.mac)
                renderLastDevice()
                p2p?.join(peer.name, peer.mac)
            }
            layoutPeers.addView(row)
        }
    }

    private fun applyJoined(host: String, name: String, mac: String) {
        if (isFinishing || isDestroyed) return
        val deviceName = name.ifBlank { Prefs.castDeviceName() }
        val deviceMac = mac.ifBlank { Prefs.castDeviceMac() }
        if (deviceName.isNotBlank() && deviceMac.isNotBlank()) {
            Prefs.setCastDevice(deviceName, deviceMac)
            renderLastDevice()
        }
        setP2pState(getString(R.string.cast_p2p_joined, host))
        Prefs.setCastHost(host)
        // 连上这一刻就把列表重画一遍：那一行从"已邀请"变成"已连接"
        renderPeers(lastPeers)
        // 自动投屏的第二步：连接完成，开始推画面
        if (autoCastPending) {
            autoCastPending = false
            handler.removeCallbacks(autoCastTimeout)
            startCast(silent = true)
        }
    }

    private fun setP2pState(text: String) {
        if (isFinishing || isDestroyed) return
        tvP2pState.text = text
    }

    private fun showManualDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_manual_device, null)
        val etName = view.findViewById<EditText>(R.id.etManualName)
        val etMac = view.findViewById<EditText>(R.id.etManualMac)
        etName.setText(Prefs.castDeviceName())
        etMac.setText(Prefs.castDeviceMac())

        val dialog = MaterialAlertDialogBuilder(this).setView(view).create()
        view.findViewById<TextView>(R.id.btnManualCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<TextView>(R.id.btnManualConnect).setOnClickListener {
            val name = etName.text.toString().trim()
            val mac = etMac.text.toString().trim().lowercase()
            if (mac.isEmpty()) {
                toast(getString(R.string.cast_p2p_manual_mac_need))
                return@setOnClickListener
            }
            if (!P2pLink.isMac(mac)) {
                toast(getString(R.string.cast_p2p_manual_mac_bad))
                return@setOnClickListener
            }
            Prefs.setCastDevice(name, mac)
            renderLastDevice()
            dialog.dismiss()
            p2p?.join(name, mac)
        }
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(
                ContextCompat.getDrawable(this, R.drawable.bg_dialog)
            )
        }
        dialog.show()
    }

    // ---------- 自动投屏 ----------

    private fun setupAutoSwitch() {
        switchAuto.isChecked = Prefs.castAuto()
        switchAuto.setOnCheckedChangeListener { _, checked ->
            Prefs.setCastAuto(checked)
            // 刚打开开关：如果现在没在投，就按"先连仪表再投"走一遍，不用等下次进页面
            if (checked && !CastEngine.isRunning) maybeAutoCast()
        }
    }

    // ---------- 背景 ----------

    private fun setupOverlaySeek() {
        val current = Prefs.overlay()
        seekOverlay.progress = current
        tvOverlayValue.text = "$current%"
        seekOverlay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvOverlayValue.text = "$progress%"
                Prefs.setOverlay(progress)
                DashHub.refresh()
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
    }

    private fun refreshBackground() {
        val path = Prefs.bgPath()
        val file = if (path != null) File(path) else null
        if (file == null || !file.exists()) {
            loadedBgPath = null
            bgThumb.setImageDrawable(null)
            bgThumb.alpha = 0.4f
            bgThumb.contentDescription = getString(R.string.st_bg_none)
            return
        }
        bgThumb.alpha = 1f
        if (loadingThumb || loadedBgPath == path) return
        loadingThumb = true
        Thread {
            val options = BitmapFactory.Options().apply { inSampleSize = THUMB_SAMPLE }
            val bitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath, options) }.getOrNull()
            runOnUiThread {
                loadingThumb = false
                if (bitmap != null) {
                    loadedBgPath = path
                    bgThumb.setImageBitmap(bitmap)
                }
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    private fun removeBackground() {
        val path = Prefs.bgPath()
        Prefs.setBgPath(null)
        if (path != null) runCatching { File(path).delete() }
        refreshBackground()
        DashHub.refresh()
    }

    private fun importImage(uri: Uri) {
        toast(getString(R.string.st_importing))
        Thread {
            val file = runCatching { saveToInternal(uri) }.getOrNull()
            runOnUiThread {
                if (file != null) {
                    loadedBgPath = null
                    Prefs.setBgPath(file.absolutePath)
                    refreshBackground()
                    DashHub.refresh()
                } else {
                    toast(getString(R.string.st_import_failed))
                }
            }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /** 复制到私有目录并纠正 EXIF 旋转；相册的 content:// 授权是临时的，不能直接存。 */
    private fun saveToInternal(uri: Uri): File {
        val source = ImageDecoder.createSource(contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val maxDim = max(info.size.width, info.size.height)
            if (maxDim > 2560) {
                val scale = 2560f / maxDim
                decoder.setTargetSize(
                    (info.size.width * scale).roundToInt().coerceAtLeast(1),
                    (info.size.height * scale).roundToInt().coerceAtLeast(1)
                )
            }
        }
        val dir = File(filesDir, "bg").apply { mkdirs() }
        val target = File(dir, "dash_bg.jpg")
        FileOutputStream(target).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out) }
        bitmap.recycle()
        return target
    }

    // ---------- 信息展示 ----------

    /**
     * 预览用的媒体读取器。
     *
     * 投屏时由 [CastService] 自己挂一个（它要活得更久），这时候控制台不要重复挂；
     * 停止投屏后退回控制台，这里再补上，保证模拟窗里的卡片和仪表上是同一个画面。
     */
    private fun syncPreviewMedia() {
        if (!Prefs.cardsOn()) {
            releaseMediaHold()
            return
        }
        if (holdingMedia) return
        MediaAccess.acquire(this, MEDIA_TOKEN)
        holdingMedia = true
    }

    private fun releaseMediaHold() {
        if (!holdingMedia) return
        MediaAccess.release(MEDIA_TOKEN)
        holdingMedia = false
    }

    private fun setupCardsRow() {
        switchCards = findViewById(R.id.switchCards)
        tvCardsDesc = findViewById(R.id.tvCardsDesc)

        switchCards.setOnCheckedChangeListener { _, checked ->
            Prefs.setCardsOn(checked)
            CardHub.reload()
            if (CastEngine.isRunning) CastService.refreshCards(this)
            syncPreviewMedia()
            DashHub.refresh()
            refreshCardsRow()
        }

        findViewById<View>(R.id.rowCards).setOnClickListener {
            if (switchCards.isChecked) startActivity(Intent(this, CardConfigActivity::class.java))
            else switchCards.isChecked = true
        }
        findViewById<View>(R.id.btnCardConfig).setOnClickListener {
            startActivity(Intent(this, CardConfigActivity::class.java))
        }
        refreshCardsRow()
    }

    /** 副标题直接报出「加了哪几张」，不用点进去也能知道现在卡片区里有什么。 */
    private fun refreshCardsRow() {
        if (!::switchCards.isInitialized) return
        CardHub.reload()
        switchCards.isChecked = Prefs.cardsOn()
        val cards = CardHub.cards
        tvCardsDesc.text = if (cards.isEmpty()) {
            getString(R.string.info_cards_empty)
        } else {
            val names = cards.joinToString(" · ") {
                getString(
                    when (it) {
                        CardId.MUSIC -> R.string.card_music
                        CardId.MESSAGE -> R.string.card_message
                    }
                )
            }
            getString(R.string.info_cards_desc) + "\n已添加：" + names
        }
    }

    private fun setupClockSwitch() {
        switchClock.isChecked = Prefs.dashClock()
        switchClock.setOnCheckedChangeListener { _, checked ->
            Prefs.setDashClock(checked)
            DashHub.refresh()
        }
    }

    /**
     * 信息展示 → 电量：仪表底部那条（剩余里程 / 电量条 / 剩余电量）的开关。
     *
     * 只改配置、不碰链路：手机预览是每帧现读 Prefs 重画的，投屏那边
     * [DashboardFrame.render] 每次也现读，所以拖开关仪表上下一帧就变，不用重连。
     */
    private fun setupBatterySwitch() {
        switchBattery.isChecked = Prefs.dashBattery()
        switchBattery.setOnCheckedChangeListener { _, checked ->
            Prefs.setDashBattery(checked)
            refreshBatteryCard()
            DashHub.refresh()
        }
    }

    /**
     * 时间位置微调。
     *
     * 偏移按**画面比例**存，不是 dp：仪表有 848×480、1024×600 几种物理尺寸，手机的模拟窗
     * 又是另一套像素，只有比例偏移才能保证"仪表上偏多少，手机上看着也是偏多少"。
     * 拖动时直接写 Prefs 再 [DashHub.refresh]，上面那块模拟窗本身就是实时预览。
     */
    private fun showClockDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_clock_offset, null)
        val seekX = view.findViewById<SeekBar>(R.id.seekClockX)
        val seekY = view.findViewById<SeekBar>(R.id.seekClockY)
        val valueX = view.findViewById<TextView>(R.id.tvClockX)
        val valueY = view.findViewById<TextView>(R.id.tvClockY)
        val hint = view.findViewById<TextView>(R.id.tvClockHint)

        seekX.max = Prefs.CLOCK_OFFSET_MAX
        seekY.max = Prefs.CLOCK_OFFSET_MAX
        seekX.progress = Prefs.dashClockDx()
        seekY.progress = Prefs.dashClockDy()

        fun renderValues() {
            valueX.text = getString(R.string.info_clock_offset_value, seekX.progress)
            valueY.text = getString(R.string.info_clock_offset_value, seekY.progress)
            hint.visibility = if (Prefs.dashClock()) View.GONE else View.VISIBLE
        }
        renderValues()

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                when (bar?.id) {
                    R.id.seekClockX -> Prefs.setDashClockDx(progress)
                    R.id.seekClockY -> Prefs.setDashClockDy(progress)
                }
                renderValues()
                DashHub.refresh()
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        }
        seekX.setOnSeekBarChangeListener(listener)
        seekY.setOnSeekBarChangeListener(listener)

        val dialog = MaterialAlertDialogBuilder(this).setView(view).create()
        view.findViewById<TextView>(R.id.btnClockReset).setOnClickListener {
            seekX.progress = Prefs.CLOCK_OFFSET_DEFAULT_X
            seekY.progress = Prefs.CLOCK_OFFSET_DEFAULT_Y
        }
        view.findViewById<TextView>(R.id.btnClockDone).setOnClickListener { dialog.dismiss() }
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawable(
                ContextCompat.getDrawable(this, R.drawable.bg_dialog)
            )
        }
        dialog.show()
    }

    // ---------- 电池 / 里程 / 限速 ----------

    private fun refreshBatteryCard() {
        val serial = Prefs.batterySerial()
        if (serial == null) {
            tvBatteryState.text = getString(R.string.st_battery_unbound)
            tvBatteryState.setTextColor(getColor(R.color.text_tertiary))
            return
        }
        // 多久之前收到的。过滤器、熄屏、换电池这些射频层的问题，最后都表现成"电量不动"，
        // 把时间摊开比让用户猜"是不是没电了"诚实。
        val ageText = batteryAgeText(serial)
        val ageSuffix = if (ageText.isEmpty()) "" else " · $ageText"
        // 连接型保护板的标识是 MAC，直接摆一串地址太难看；有设备名就用名字
        val label = Prefs.batteryName() ?: serial
        val soc = BatteryBle.freshSoc(serial)
        if (soc < 0) {
            // 熄屏后偶尔会漏窗口；把最后一次读数也显示出来，
            // 免得用户以为电池突然没电了
            val held = BatteryBle.heldSoc(serial)
            // 连接型保护板读不到时，把「正在连接 / 找不到通道」这类状态说出来，
            // 比一律显示"当前无信号"有用得多
            val linkStatus = BmsGatt.statusText()
            val tail = when {
                held >= 0 -> getString(R.string.st_battery_lost_held, held)
                Prefs.batteryBrand().needsGatt && linkStatus.isNotBlank() -> linkStatus
                else -> getString(R.string.st_battery_lost)
            }
            tvBatteryState.text = getString(R.string.st_battery_bound, label) + " · " + tail + ageSuffix
            tvBatteryState.setTextColor(getColor(R.color.text_tertiary))
        } else {
            tvBatteryState.text = getString(R.string.st_battery_bound, label) + " · " +
                getString(R.string.st_battery_live, soc) + ageSuffix
            tvBatteryState.setTextColor(getColor(R.color.accent_dim))
        }
    }

    /** "12 秒前" / "3 分钟前"；一次都没读到过就返回空串。 */
    private fun batteryAgeText(serial: String): String {
        val age = BatteryBle.lastSeenAgeMs(serial) ?: return ""
        val sec = (age / 1000).toInt()
        return when {
            sec < 3 -> getString(R.string.st_battery_age_now)
            sec < 60 -> getString(R.string.st_battery_age_sec, sec)
            else -> getString(R.string.st_battery_age_min, sec / 60)
        }
    }

    /** 绑定/解绑之后：模拟窗和仪表都要立刻变。 */
    private fun batteryBindingChanged() {
        refreshBatteryCard()
        DashHub.refresh()
    }

    /**
     * 「更多」入口的副标题按车辆类型给：电自模式下没有限速这一项，
     * 就别在标题上把它列出来。切换类型发生在「选择电池」页，回来时重算一次。
     */
    private fun refreshMoreRow() {
        findViewById<TextView>(R.id.tvMoreEntries).text = getString(
            if (RideMode.isMoto()) R.string.more_entries else R.string.more_entries_ebike
        )
    }

    private fun refreshTripCard() {
        tvTripDistance.text = "${TripTracker.distanceText()} km"

        val serial = Prefs.batterySerial()
        val soc = if (serial == null) 0 else BatteryBle.freshSoc(serial).coerceAtLeast(0)
        val range = TripTracker.rangeKm(soc)
        tvTripRange.text = if (range.isNaN()) {
            getString(R.string.st_trip_no_range)
        } else {
            getString(R.string.st_trip_range, String.format("%.1f", range))
        }

        val perPercent = TripTracker.kmPerPercent()
        tvTripInfo.text = if (perPercent.isNaN()) {
            getString(R.string.st_trip_info_empty)
        } else {
            getString(
                R.string.st_trip_info,
                TripTracker.consumedPercent(),
                String.format("%.2f", perPercent)
            )
        }
    }

    // ---------- 权限 / 杂项 ----------

    private fun requestPermissions() {
        // 没同意须知之前一个权限都不申请：系统弹窗出现，就已经算"开始处理数据"了
        if (!Prefs.noticeAccepted()) return
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        BatteryBle.requiredPermissions().forEach {
            if (ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED) {
                missing.add(it)
            }
        }
        if (missing.isEmpty()) {
            DashHub.restartLocationIfNeeded()
            BatteryBle.ensureScanning()
            return
        }
        if (requestedOnce) return
        requestedOnce = true
        pendingScan = false
        permissionLauncher.launch(missing.toTypedArray())
    }

    /** 版本号统一从包信息里读，避免代码里写死一份、gradle 里另一份。 */
    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
