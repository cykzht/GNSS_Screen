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

class MainActivity : AppCompatActivity() {

    private companion object {
        const val UI_TOKEN = "console-ui"

        const val MEDIA_TOKEN = "console"
        const val THUMB_SAMPLE = 6

        const val AUTO_CAST_TIMEOUT_MS = 50_000L

        const val AUTO_JOIN_DELAY_MS = 1_200L
    }

    private lateinit var consoleScroll: ScrollView
    private lateinit var preview: DashboardPreviewView
    private lateinit var btnCast: TextView
    private lateinit var btnPowerSave: TextView
    private lateinit var tvCastState: TextView
    private lateinit var tvPreviewPreset: TextView
    private lateinit var tvPreviewHint: TextView

    private lateinit var tvP2pState: TextView
    private lateinit var tvLastDevice: TextView
    private lateinit var layoutPeers: LinearLayout
    private lateinit var tvPeerEmpty: TextView
    private lateinit var btnReconnect: TextView
    private var p2p: P2pLink? = null

    private var lastPeers: List<P2pLink.Peer> = emptyList()

    private lateinit var switchAuto: SwitchMaterial
    private var autoCastPending = false
    private val autoCastTimeout = Runnable {
        if (autoCastPending) {
            autoCastPending = false
            Log.i("MainActivity", "自动连接超时，取消本次自动投屏")
        }
    }

    private lateinit var seekOverlay: SeekBar
    private lateinit var tvOverlayValue: TextView
    private lateinit var bgThumb: ImageView
    private var loadedBgPath: String? = null
    private var loadingThumb = false

    private lateinit var switchClock: SwitchMaterial
    private lateinit var switchBattery: SwitchMaterial
    private lateinit var switchCards: SwitchMaterial
    private lateinit var tvCardsDesc: TextView

    private var holdingMedia = false

    private lateinit var tvBatteryState: TextView
    private lateinit var tvTripDistance: TextView
    private lateinit var tvTripRange: TextView
    private lateinit var tvTripInfo: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var pendingScan = false
    private var requestedOnce = false
    private var castAfterPermission = false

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
        if (castAfterPermission) {
            castAfterPermission = false
            if (result[Manifest.permission.ACCESS_LOCAL_NETWORK] == true) startCast(silent = false)
        }
    }

    private val notifyLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) importImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!Prefs.noticeAccepted()) {
            startActivity(NoticeActivity.intent(this))
            finish()
            return
        }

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
        refreshCardsRow()
        syncPreviewMedia()
        renderCast(CastEngine.status())
        requestPermissions()
        top.g2022cyk.gnssscreen.notify.CardNotifyService.ensureBound(this, "控制台")
        preview.requestLayout()
        preview.invalidate()
        maybeAutoCast()
    }

    override fun onStop() {
        super.onStop()
        releaseMediaHold()
        handler.removeCallbacks(uiTicker)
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

    private fun toggleCast() {
        if (CastEngine.isRunning) {
            CastService.stop(this)
            return
        }
        startCast(silent = false)
    }

    private fun startCast(silent: Boolean) {
        if (!ensureLocalNetworkAccess()) return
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

    private fun ensureLocalNetworkAccess(): Boolean {
        if (!systemHasLocalNetworkPerm()) return true
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) return true
        castAfterPermission = true
        permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK))
        return false
    }

    @Suppress("DEPRECATION")
    private fun systemHasLocalNetworkPerm(): Boolean = runCatching {
        packageManager.getPermissionInfo(Manifest.permission.ACCESS_LOCAL_NETWORK, 0)
    }.isSuccess

    private fun maybeAutoCast() {
        if (!Prefs.castAuto() || CastEngine.isRunning) return
        if (autoCastPending) return
        if (missingP2pPermissions().isNotEmpty()) return
        val link = p2p
        if (link != null && link.phase == P2pLink.Phase.CONNECTED) {
            startCast(silent = true)
            return
        }
        val mac = Prefs.castDeviceMac()
        if (link == null || mac.isBlank()) {
            startCast(silent = true)
            return
        }
        autoCastPending = true
        setP2pState(getString(R.string.cast_p2p_auto_connecting))
        link.refresh()
        handler.removeCallbacks(autoJoinStep)
        handler.postDelayed(autoJoinStep, AUTO_JOIN_DELAY_MS)
        handler.removeCallbacks(autoCastTimeout)
        handler.postDelayed(autoCastTimeout, AUTO_CAST_TIMEOUT_MS)
    }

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
        val live = running && (status.pong || status.fps > 0f)
        btnPowerSave.visibility = if (live) View.VISIBLE else View.GONE
        tvCastState.text = when {
            running && status.pong -> getString(R.string.cast_state_live, status.kbps)
            running && status.fps > 0f -> getString(R.string.cast_state_sending)
            running -> getString(R.string.cast_state_connecting, status.host)
            status.message.startsWith("投屏失败") -> status.message
            status.message.contains("已自动结束投屏") -> status.message
            else -> getString(R.string.cast_state_idle)
        }
        tvPreviewPreset.text = Prefs.castProfile().shortLabel
    }

    private fun refreshCastButton() {
        renderCast(CastEngine.status())
    }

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

    private fun setupP2p() {
        renderLastDevice()
        val link = P2pLink(this)
        p2p = link
        link.listener = object : P2pLink.Listener {
            override fun onState(text: String) = setP2pState(text)

            override fun onPeers(peers: List<P2pLink.Peer>) = renderPeers(peers)

            override fun onJoined(host: String, name: String, mac: String) {
                this@MainActivity.applyJoined(host, name, mac)
            }

            override fun onScanFinished(count: Int) {
                if (count == 0) setP2pState(getString(R.string.cast_p2p_found_zero))
            }

            override fun onConnectionLost() {
                renderPeers(lastPeers)
                setP2pState(getString(R.string.cast_p2p_dropped))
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
        val scanningNow = link?.phase == P2pLink.Phase.SCANNING
        if (peers.isEmpty()) {
            if (scanningNow) setP2pState(getString(R.string.cast_p2p_found_zero))
            return
        }
        if (scanningNow) setP2pState(getString(R.string.cast_p2p_found, peers.size))
        val inviting = link?.phase == P2pLink.Phase.INVITING
        val invitingMac = link?.invitingMac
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
        renderPeers(lastPeers)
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

    private fun setupAutoSwitch() {
        switchAuto.isChecked = Prefs.castAuto()
        switchAuto.setOnCheckedChangeListener { _, checked ->
            Prefs.setCastAuto(checked)
            if (checked && !CastEngine.isRunning) maybeAutoCast()
        }
    }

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

    private fun setupBatterySwitch() {
        switchBattery.isChecked = Prefs.dashBattery()
        switchBattery.setOnCheckedChangeListener { _, checked ->
            Prefs.setDashBattery(checked)
            refreshBatteryCard()
            DashHub.refresh()
        }
    }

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

    private fun refreshBatteryCard() {
        val serial = Prefs.batterySerial()
        if (serial == null) {
            tvBatteryState.text = getString(R.string.st_battery_unbound)
            tvBatteryState.setTextColor(getColor(R.color.text_tertiary))
            return
        }
        val ageText = batteryAgeText(serial)
        val ageSuffix = if (ageText.isEmpty()) "" else " · $ageText"
        val label = Prefs.batteryName() ?: serial
        val soc = BatteryBle.freshSoc(serial)
        if (soc < 0) {
            val held = BatteryBle.heldSoc(serial)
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

    private fun batteryAgeText(serial: String): String {
        val age = BatteryBle.lastSeenAgeMs(serial) ?: return ""
        val sec = (age / 1000).toInt()
        return when {
            sec < 3 -> getString(R.string.st_battery_age_now)
            sec < 60 -> getString(R.string.st_battery_age_sec, sec)
            else -> getString(R.string.st_battery_age_min, sec / 60)
        }
    }

    private fun batteryBindingChanged() {
        refreshBatteryCard()
        DashHub.refresh()
    }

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

    private fun requestPermissions() {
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

    private fun versionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
