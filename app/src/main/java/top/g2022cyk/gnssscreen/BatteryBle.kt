package top.g2022cyk.gnssscreen

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat

data class Reading(
    val serial: String,
    val soc: Int,
    val rssi: Int,
    val seenElapsed: Long,
    val rssiSmooth: Int = rssi,
)

data class Peer(
    val address: String,
    val name: String,
    val rssi: Int,
    val seenElapsed: Long,
    val rssiSmooth: Int = rssi,
)

object BatteryBle {

    private const val TAG = "BatteryBle"

    enum class State { IDLE, SCANNING, NO_PERMISSION, BLUETOOTH_OFF, UNSUPPORTED, FAILED }

    interface Listener {
        fun onScanState(state: State, detail: String) {}
        fun onReadings() {}
    }

    const val FRESH_MS = 15_000L

    const val HELD_MS = 3 * 60_000L

    private const val LIST_TTL_MS = 20_000L

    private const val TICK_MS = 1_000L

    private const val SESSION_MAX_MS = 5 * 60_000L

    private const val SILENCE_RESTART_MS = 40_000L

    private const val MIN_RESTART_GAP_MS = 10_000L

    private const val RETRY_MIN_MS = 3_000L
    private const val RETRY_MAX_MS = 30_000L

    private const val RSSI_ALPHA = 0.3f
    private const val RSSI_RESET_GAP_MS = 5_000L

    private const val WINDOW_MS = 4_000L

    private const val WINDOW_INTERVAL_MS = 20_000L

    private const val MAX_UUID_FILTERS = 4

    private lateinit var appContext: Context
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<Listener>()
    private val clients = mutableSetOf<Any>()

    private val map = LinkedHashMap<String, Reading>()
    private val rssiState = HashMap<String, Float>()

    private val peers = LinkedHashMap<String, Peer>()

    private val lastKnown = HashMap<String, Pair<Int, Long>>()

    private var scanning = false
    private var ticking = false

    private var scanStartedAt = 0L

    @Volatile
    private var lastPacketAt = 0L

    private var lastAttemptAt = 0L

    private var failStreak = 0

    var restartCount: Int = 0
        private set

    var state: State = State.IDLE
        private set

    private var stateDetail: String = ""

    private var scanTag: String = ""

    @Volatile
    private var foreground = true

    private var windowOpenedAt = 0L
    private var nextWindowAt = 0L

    private var lastFilterSig: String? = null

    private var windowReadings = 0

    private val learnedUuids = LinkedHashSet<String>()

    private var learnedMac: String? = null
    private var learnedMacSerial: String? = null

    private val dumpedAddresses = HashSet<String>()

    private val ticker = Runnable { tick() }

    fun init(context: Context) {
        appContext = context.applicationContext
        learnedUuids.clear()
        learnedUuids.addAll(Prefs.batteryUuids().filter { it.isNotBlank() })
        learnedMac = Prefs.batteryMac()
        learnedMacSerial = Prefs.batteryMacSerial()
        Log.i(
            TAG,
            "电量过滤器就绪：uuid=${learnedUuids.size} 个，mac=${learnedMac ?: "无"}"
        )
    }

    fun requiredPermissions(): Array<String> = arrayOf(
        android.Manifest.permission.BLUETOOTH_SCAN,
        android.Manifest.permission.BLUETOOTH_CONNECT,
    )

    fun hasPermissions(context: Context): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun acquire(client: Any) {
        clients.add(client)
        if (!scanning) {
            if (foreground) {
                if (SystemClock.elapsedRealtime() - lastAttemptAt >= retryDelayMs()) openForegroundScan()
            } else {
                nextWindowAt = 0
            }
        }
        scheduleTick()
    }

    fun release(client: Any) {
        clients.remove(client)
        if (clients.isEmpty()) stop()
    }

    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        if (clients.isEmpty()) {
            Log.i(TAG, if (value) "切到前台（暂无扫描客户端）" else "切到后台（暂无扫描客户端）")
            return
        }
        stopScanInternal()
        windowOpenedAt = 0L
        if (value) {
            Log.i(TAG, "切到前台：连续扫描")
            openForegroundScan()
        } else {
            Log.i(TAG, "切到后台：窗口扫描 ${WINDOW_MS / 1000}s / ${WINDOW_INTERVAL_MS / 1000}s")
            nextWindowAt = SystemClock.elapsedRealtime()
        }
        scheduleTick()
    }

    fun ensureScanning() {
        if (clients.isEmpty()) return
        if (!foreground) {
            nextWindowAt = 0
            scheduleTick()
            return
        }
        if (scanning && isSessionAlive()) return
        if (scanning) restart(manual = false) else openForegroundScan()
        scheduleTick()
    }

    fun forceRestart() {
        if (!foreground) {
            nextWindowAt = 0
            scheduleTick()
            return
        }
        restart(manual = true)
    }

    fun all(): List<Reading> = map.values.sortedByDescending { it.rssiSmooth }

    fun peers(): List<Peer> = peers.values.sortedByDescending { it.rssiSmooth }

    fun ingest(key: String, soc: Int) {
        val now = SystemClock.elapsedRealtime()
        val reading = Reading(serial = key, soc = soc, rssi = 0, seenElapsed = now)
        main.post {
            if (upsert(reading)) listeners.toList().forEach { it.onReadings() }
        }
    }

    fun clearReadings() {
        map.clear()
        rssiState.clear()
        peers.clear()
        listeners.toList().forEach { it.onReadings() }
    }

    fun get(serial: String?): Reading? = if (serial == null) null else map[serial]

    fun freshWindowMs(): Long =
        if (foreground) FRESH_MS else WINDOW_INTERVAL_MS + WINDOW_MS + 8_000L

    fun freshSoc(serial: String?, maxAgeMs: Long = freshWindowMs()): Int {
        val reading = get(serial) ?: return -1
        val age = SystemClock.elapsedRealtime() - reading.seenElapsed
        return if (age in 0..maxAgeMs) reading.soc else -1
    }

    fun heldSoc(serial: String?, maxAgeMs: Long = HELD_MS): Int {
        if (serial == null) return -1
        val last = lastKnown[serial] ?: return -1
        val age = SystemClock.elapsedRealtime() - last.second
        return if (age in 0..maxAgeMs) last.first else -1
    }

    fun lastSeenAgeMs(serial: String?): Long? {
        if (serial == null) return null
        val last = lastKnown[serial] ?: return null
        return (SystemClock.elapsedRealtime() - last.second).coerceAtLeast(0L)
    }

    fun scanTagText(): String = scanTag

    private fun isSessionAlive(): Boolean {
        if (!scanning) return false
        val now = SystemClock.elapsedRealtime()
        return now - lastPacketAt <= SILENCE_RESTART_MS
    }

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = handle(result)

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { handle(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                scanning = false
                failStreak = (failStreak + 1).coerceAtMost(8)
                setState(State.FAILED, "扫描被系统中断（$errorCode），正在重试")
            }
        }
    }

    private fun openForegroundScan() {
        openScan(null, ScanSettings.SCAN_MODE_LOW_LATENCY, "前台连续")
    }

    @SuppressLint("MissingPermission")
    private fun openScan(filters: List<ScanFilter>?, mode: Int, tag: String) {
        if (scanning || clients.isEmpty()) return
        if (!hasPermissions(appContext)) {
            setState(State.NO_PERMISSION, "需要蓝牙权限才能读取电池电量")
            return
        }

        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null) {
            setState(State.UNSUPPORTED, "这台设备不支持蓝牙")
            return
        }
        if (!adapter.isEnabled) {
            setState(State.BLUETOOTH_OFF, "蓝牙已关闭")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            setState(State.BLUETOOTH_OFF, "蓝牙已关闭")
            return
        }

        val now = SystemClock.elapsedRealtime()
        lastAttemptAt = now
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(mode)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setReportDelay(0)
                .build()
            scanner.startScan(filters, settings, callback)
            scanning = true
            scanStartedAt = now
            lastPacketAt = now
            scanTag = tag
            if (failStreak > 0) Log.i(TAG, "BLE 扫描恢复（第 $failStreak 次失败后）")
            failStreak = 0
            setState(State.SCANNING, "")
            Log.i(TAG, "扫描开始（$tag · 过滤器 ${filters?.size ?: 0} 个 · mode=$mode）")
        } catch (e: SecurityException) {
            scanning = false
            setState(State.NO_PERMISSION, "蓝牙权限被拒绝")
        } catch (e: RuntimeException) {
            scanning = false
            failStreak = (failStreak + 1).coerceAtMost(8)
            setState(State.FAILED, "扫描不可用，正在重试")
            Log.w(TAG, "扫描启动失败（$tag）", e)
        }
    }

    private fun stop() {
        stopScanInternal()
        main.removeCallbacks(ticker)
        ticking = false
        windowOpenedAt = 0L
        nextWindowAt = 0L
        setState(State.IDLE, "")
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        if (scanning) {
            try {
                val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                manager?.adapter?.bluetoothLeScanner?.stopScan(callback)
                Log.i(TAG, "扫描停止（$scanTag）")
            } catch (ignored: RuntimeException) {
            }
        }
        scanning = false
    }

    private fun restart(manual: Boolean) {
        if (clients.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (scanning) {
            val age = now - scanStartedAt
            if (age < (if (manual) 1_000L else MIN_RESTART_GAP_MS)) return
        }
        stopScanInternal()
        restartCount++
        Log.i(TAG, "BLE 扫描重建 #$restartCount（手动=$manual）")
        lastPacketAt = now
        if (foreground) openForegroundScan() else nextWindowAt = 0
        scheduleTick()
    }

    private fun openWindow(now: Long) {
        val filters = buildFilters()
        val sig = filterSignature()
        if (sig != lastFilterSig) {
            lastFilterSig = sig
            Log.i(TAG, "后台过滤器：$sig")
        }
        val tag = when {
            filters.isEmpty() -> "后台·无过滤"
            filters.size > 1 -> "后台·过滤×${filters.size}"
            else -> "后台·过滤"
        }
        openScan(filters.ifEmpty { null }, ScanSettings.SCAN_MODE_BALANCED, tag)
        windowOpenedAt = now
        windowReadings = 0
        nextWindowAt = if (scanning) now + WINDOW_INTERVAL_MS else now + 5_000L
    }

    private fun closeWindow() {
        stopScanInternal()
        Log.i(TAG, "后台窗口结束：收到 $windowReadings 条小哈广播")
    }

    private fun buildFilters(): List<ScanFilter> {
        val out = ArrayList<ScanFilter>(MAX_UUID_FILTERS + 1)
        val bound = Prefs.batterySerial()
        val mac = learnedMac
        if (mac != null && learnedMacSerial == bound && BluetoothAdapter.checkBluetoothAddress(mac)) {
            out += ScanFilter.Builder().setDeviceAddress(mac).build()
        }
        for (uuid in learnedUuids) {
            val parcel = runCatching { ParcelUuid.fromString(uuid) }.getOrNull() ?: continue
            out += ScanFilter.Builder().setServiceUuid(parcel).build()
        }
        return out
    }

    private fun filterSignature(): String {
        val parts = ArrayList<String>(MAX_UUID_FILTERS + 1)
        if (learnedMac != null && learnedMacSerial == Prefs.batterySerial()) {
            parts += "mac=${learnedMac}"
        }
        learnedUuids.forEach { parts += "uuid=$it" }
        return if (parts.isEmpty()) "无（全量扫描）" else parts.joinToString(" + ")
    }

    private fun scheduleTick() {
        if (ticking) return
        ticking = true
        main.postDelayed(ticker, TICK_MS)
    }

    private fun tick() {
        ticking = false
        if (clients.isEmpty()) return

        val now = SystemClock.elapsedRealtime()
        if (prune(now)) listeners.toList().forEach { it.onReadings() }

        if (!isBluetoothOn()) {
            stopScanInternal()
            setState(State.BLUETOOTH_OFF, "蓝牙已关闭")
            scheduleTick()
            return
        }

        if (foreground) {
            if (scanning) {
                val tooLong = now - scanStartedAt > SESSION_MAX_MS
                val silent = now - lastPacketAt > SILENCE_RESTART_MS
                if (tooLong || silent) {
                    Log.i(TAG, if (tooLong) "BLE 扫描会话到期，重建" else "BLE 扫描长时间无广播，重建")
                    restart(manual = true)
                }
            } else if (now - lastAttemptAt >= retryDelayMs()) {
                openForegroundScan()
            }
        } else {
            if (scanning) {
                if (now - windowOpenedAt >= WINDOW_MS) closeWindow()
            } else if (!Prefs.batteryBrand().needsGatt &&
                now >= nextWindowAt && now - lastAttemptAt >= retryDelayMs()
            ) {
                openWindow(now)
            }
        }

        scheduleTick()
    }

    private fun isBluetoothOn(): Boolean = runCatching {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        manager?.adapter?.isEnabled == true
    }.getOrDefault(false)

    private fun retryDelayMs(): Long {
        if (failStreak <= 0) return 0L
        val shift = (failStreak - 1).coerceIn(0, 4)
        return (RETRY_MIN_MS shl shift).coerceAtMost(RETRY_MAX_MS)
    }

    private fun prune(now: Long): Boolean {
        val ttl = if (foreground) LIST_TTL_MS else WINDOW_INTERVAL_MS + WINDOW_MS + 10_000L
        var changed = false
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.seenElapsed > ttl) {
                iterator.remove()
                rssiState.remove(entry.key)
                changed = true
            }
        }
        val peerIterator = peers.entries.iterator()
        while (peerIterator.hasNext()) {
            val entry = peerIterator.next()
            if (now - entry.value.seenElapsed > ttl) {
                peerIterator.remove()
                changed = true
            }
        }
        return changed
    }

    private fun handle(result: ScanResult) {
        lastPacketAt = SystemClock.elapsedRealtime()

        val record = result.scanRecord
        val name = record?.deviceName
        if (Prefs.batteryBrand().needsGatt) {
            handlePeer(result, name)
            return
        }
        val parsed = HbbName.parse(name) ?: return
        val reading = Reading(
            serial = parsed.serial,
            soc = parsed.soc,
            rssi = result.rssi,
            seenElapsed = result.timestampNanos / 1_000_000L,
        )
        main.post {
            learn(parsed.serial, record, result.device.address)
            if (!foreground) windowReadings++
            if (upsert(reading)) listeners.toList().forEach { it.onReadings() }
        }
    }

    private fun handlePeer(result: ScanResult, name: String?) {
        val brand = Prefs.batteryBrand()
        if (!brand.matchesName(name)) return
        val address = result.device?.address ?: return
        val seen = result.timestampNanos / 1_000_000L
        val rssi = result.rssi
        main.post {
            val previous = peers[address]
            val gap = if (previous == null) Long.MAX_VALUE else seen - previous.seenElapsed
            val smoothed = smooth(address, rssi, gap > RSSI_RESET_GAP_MS)
            peers[address] = Peer(address, name!!.trim(), rssi, seen, smoothed)
            if (!foreground) windowReadings++
            listeners.toList().forEach { it.onReadings() }
        }
    }

    private fun learn(serial: String, record: ScanRecord?, address: String) {
        dumpAdOnce(address, record)

        val uuids = record?.serviceUuids?.map { it.uuid.toString().uppercase() }.orEmpty()
        if (uuids.isNotEmpty()) {
            var changed = false
            for (uuid in uuids) {
                if (learnedUuids.remove(uuid)) {
                    learnedUuids.add(uuid)
                    changed = true
                    continue
                }
                if (learnedUuids.size >= MAX_UUID_FILTERS) {
                    learnedUuids.remove(learnedUuids.first())
                }
                learnedUuids.add(uuid)
                changed = true
            }
            if (changed) {
                Prefs.setBatteryUuids(learnedUuids.toList())
                Log.i(TAG, "学到广播 UUID：${learnedUuids.joinToString()}")
            }
        }

        val bound = Prefs.batterySerial()
        if (bound != null && serial == bound && address != learnedMac) {
            learnedMac = address
            learnedMacSerial = bound
            Prefs.setBatteryMac(address, bound)
            Log.i(TAG, "记住绑定电池的 MAC：$address（序列号 $serial）")
        }
    }

    private fun dumpAdOnce(address: String, record: ScanRecord?) {
        if (record == null) return
        if (dumpedAddresses.size >= 16 || !dumpedAddresses.add(address)) return
        val bytes = record.bytes
        Log.i(
            TAG,
            "广播结构 $address：${bytes.joinToString(" ") { "%02X".format(it) }} " +
                "| 名称=${record.deviceName} UUID=${record.serviceUuids} 服务数据=${record.serviceData?.keys}"
        )
    }

    private fun upsert(reading: Reading): Boolean {
        val previous = map[reading.serial]
        if (previous != null && reading.seenElapsed < previous.seenElapsed) return false

        val gap = if (previous == null) Long.MAX_VALUE else reading.seenElapsed - previous.seenElapsed
        val smoothed = smooth(reading.serial, reading.rssi, gap > RSSI_RESET_GAP_MS)
        map[reading.serial] = reading.copy(rssiSmooth = smoothed)

        val kept = lastKnown[reading.serial]
        if (kept == null || reading.seenElapsed >= kept.second) {
            lastKnown[reading.serial] = reading.soc to reading.seenElapsed
        }
        return true
    }

    private fun smooth(serial: String, raw: Int, reset: Boolean): Int {
        val prev = rssiState[serial]
        val next = if (prev == null || reset) raw.toFloat() else prev + (raw - prev) * RSSI_ALPHA
        rssiState[serial] = next
        return next.toInt()
    }

    fun stateText(): String = when (state) {
        State.IDLE -> "未扫描"
        State.SCANNING -> ""
        else -> stateDetail
    }

    private fun setState(next: State, detail: String) {
        if (next == state && detail == stateDetail) return
        state = next
        stateDetail = detail
        listeners.toList().forEach { it.onScanState(next, detail) }
    }
}
