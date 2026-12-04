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

/** 一次电量读数。[seenElapsed] 与 [SystemClock.elapsedRealtime] 同基准，可直接算"多久之前"。 */
data class Reading(
    val serial: String,
    val soc: Int,
    val rssi: Int,
    val seenElapsed: Long,
    val rssiSmooth: Int = rssi,
)

/**
 * 扫到的一块「连接型」保护板。
 *
 * 它还没有电量——电量要连上去读（[BmsGatt]）。这里只是一张候选名单：
 * 名字、地址、信号强度，够用户认出是哪一块就行。
 */
data class Peer(
    val address: String,
    val name: String,
    val rssi: Int,
    val seenElapsed: Long,
    val rssiSmooth: Int = rssi,
)

/**
 * 小哈电池扫描 + 电量仓库（单例）。
 *
 * 电池把电量写在 BLE 广播名里（`HBB1000000001SOC046`），所以**只读广播、不建立连接**，
 * 这是整个方案最省事的地方，也是能做到锁屏持续刷新的前提：没有连接要维持。
 *
 * ## 两种扫描形态
 *
 * | 场景 | 形态 | 目的 |
 * |---|---|---|
 * | 界面在前台 | 连续扫描、无过滤、`LOW_LATENCY` | 让「选择电池」页能看见附近所有设备 |
 * | 后台 / 锁屏（投屏中） | **窗口扫描**：开 4 秒、每 20 秒一次，带过滤器，`BALANCED` | 持续读到电量，又不费电 |
 *
 * 后台那一档的关键是 **显式 [ScanFilter]**：无过滤扫描在熄屏时最容易被协议栈/ROM 掐掉
 * （掐掉时既没有 onScanFailed，也没有回调），而带过滤器的扫描可以下推到控制器做硬件匹配，
 * 主机不必为每个广播包醒来，熄屏后仍能继续投递。
 *
 * ## 过滤器与「绑定」是两层，别混
 *
 * - 射频层（[buildFilters]）：MAC / service UUID，**型号级**，随时可丢，用户看不见；
 * - 绑定层（[Prefs.batterySerial]）：序列号，**设备级**，用户在界面上看到的就是它。
 *
 * 所以「后台用 MAC/UUID、前台显示序列号」是成立的：过滤器只决定"哪些包能上来"，
 * 上来之后再按序列号精筛（[handle]）。过滤器绝不能当身份用 —— 同型号电池会互相冒充。
 *
 * **实测（2026-12-02）**：当前台架上跑的是一块 ESP32 模拟的电池，广播只有 `0x09`
 * 完整名称 + `0x01` flags，没有 `0x02/0x03` 的 service UUID，也没有 `0xFF` 厂商数据、
 * `0x16` 服务数据。所以这套环境里 UUID 学不到东西，过滤只能靠 MAC —— 但这是**台架
 * 的限制，不是协议的结论**。真电池若在广播里带 service UUID，[learn] 会自动学到并
 * 落进 [buildFilters]，无需改代码；换真电池后先看 `广播结构 …` 那行日志确认。
 *
 * UUID 的学法照 NinebotDash（`AndroidBleTransport.syncUnderlyingScanOnWorker`）：
 * 只从 `ScanRecord.serviceUuids` 收，一律用 `setServiceUuid` 匹配。**不要**把
 * `serviceData` 的 key（0x16）混进来 —— 它不在 `getServiceUuids()` 里，用
 * `setServiceUuid` 构造出来的过滤器永远不可能命中，只会白占过滤表的位置。
 *
 * ## 三个必须自己兜住的坑
 *
 * 1. 不能按名称做 ScanFilter —— 名字里含电量，电量一变名字就变，过滤器立刻失效；
 * 2. 不能频繁 start/stop —— Android 对 30 秒内超过 5 次启动做限流，会直接 onScanFailed，
 *    所以后台窗口周期不短于 20 秒；
 * 3. **系统会悄悄把长跑扫描停掉**，此时既不会有 onScanFailed，也不会有回调，`scanning`
 *    标志却还是 true。前台连续扫描靠"收到的广播当活口 + 定时自检重建"兜住；
 *    后台窗口本来每次都是新会话，天然免疫。
 */
object BatteryBle {

    private const val TAG = "BatteryBle"

    enum class State { IDLE, SCANNING, NO_PERMISSION, BLUETOOTH_OFF, UNSUPPORTED, FAILED }

    interface Listener {
        fun onScanState(state: State, detail: String) {}
        fun onReadings() {}
    }

    /** 前台：超过这个时间没收到广播，就认为电池不在附近。 */
    const val FRESH_MS = 15_000L

    /** 过期读数还能当"最后一次电量"用多久（短暂断流时别让仪表掉成 0）。 */
    const val HELD_MS = 3 * 60_000L

    /** 列表里的一条在这么久没再收到广播后移除——蓝牙消失，条目也跟着消失。 */
    private const val LIST_TTL_MS = 20_000L

    /** 自检节拍。后台窗口需要秒级精度。 */
    private const val TICK_MS = 1_000L

    /** 单次扫描会话最长跑这么久就主动重建，绕开系统会话上限（只用于前台连续扫描）。 */
    private const val SESSION_MAX_MS = 5 * 60_000L

    /** 这么久一个广播都没收到（不只是小哈电池，任何 BLE 广播都算），判定扫描已死，重建。 */
    private const val SILENCE_RESTART_MS = 40_000L

    /** 两次重建之间的最小间隔，避免自检把重启打成死循环。 */
    private const val MIN_RESTART_GAP_MS = 10_000L

    /** 启动失败的退避重试：3s → 6s → 12s → 24s → 30s。 */
    private const val RETRY_MIN_MS = 3_000L
    private const val RETRY_MAX_MS = 30_000L

    private const val RSSI_ALPHA = 0.3f
    private const val RSSI_RESET_GAP_MS = 5_000L

    // ------------------------------------------------------------------ 后台窗口

    /** 后台窗口长度：每次只开 4 秒。 */
    private const val WINDOW_MS = 4_000L

    /**
     * 窗口周期。不能短于 20 秒：Android 对同一应用 30 秒内启动扫描超过 5 次会直接拒绝。
     * 电量一分钟掉不到 1%，20 秒一次完全够用。
     */
    private const val WINDOW_INTERVAL_MS = 20_000L

    /** 最多保留几个 UUID 过滤器。控制器过滤表通常只有 8~16 个位置，留足余量。 */
    private const val MAX_UUID_FILTERS = 4

    // ------------------------------------------------------------------ 状态

    private lateinit var appContext: Context
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<Listener>()
    private val clients = mutableSetOf<Any>()

    private val map = LinkedHashMap<String, Reading>()
    private val rssiState = HashMap<String, Float>()

    /**
     * 连接型保护板的候选名单（地址 → 设备）。
     *
     * 和 [map] 分开：这里存的是「能连的设备」，[map] 存的是「已经读到电量的读数」。
     * 混在一起的话，选择页会把两种完全不同的东西当同一个列表画出来。
     */
    private val peers = LinkedHashMap<String, Peer>()

    /**
     * 最后读到的电量（序列号 → 电量 + 时间戳）。
     *
     * [map] 里的条目二十秒就被淘汰，而熄屏后偶尔还是会漏掉一两个窗口，
     * 于是"无广播 → 条目被删 → 电量显示 0/--"。电池电量一分钟掉不到 1%，
     * 短暂断流时沿用最后一次读数完全够用，所以单独留一份不淘汰的缓存。
     */
    private val lastKnown = HashMap<String, Pair<Int, Long>>()

    private var scanning = false
    private var ticking = false

    /** 本次扫描会话启动时刻。 */
    private var scanStartedAt = 0L

    /** 最近一次收到任意 BLE 广播的时刻（活口）。回调在 binder 线程写，主线程读。 */
    @Volatile
    private var lastPacketAt = 0L

    /** 最近一次尝试 startScan 的时刻（含失败）。 */
    private var lastAttemptAt = 0L

    private var failStreak = 0

    /** 重建次数，仅用于排查/日志。 */
    var restartCount: Int = 0
        private set

    var state: State = State.IDLE
        private set

    private var stateDetail: String = ""

    /** 最近一次扫描的口径，日志用："前台连续" / "后台·过滤" / "后台·无过滤"。 */
    private var scanTag: String = ""

    /** 界面是否在前台。前台连续扫描（能看见所有设备），后台窗口扫描（过滤 + 低功耗）。 */
    @Volatile
    private var foreground = true

    private var windowOpenedAt = 0L
    private var nextWindowAt = 0L

    /** 上一次打过的过滤器签名：只有变了才打日志，免得每 20 秒刷一行。 */
    private var lastFilterSig: String? = null

    /** 本窗口收到了几条小哈广播。后台每 20 秒一行日志，用来判断锁屏到底能不能读到。 */
    private var windowReadings = 0

    // ------------------------------------------------------------------ 过滤器原料

    /**
     * 从真实广播里学到的 service UUID（型号级）。
     *
     * 用 [LinkedHashSet] 保序：最近命中的排到队尾，超限时先淘汰最久没用的那个。
     */
    private val learnedUuids = LinkedHashSet<String>()

    /** 绑定电池的 MAC。必须和 [learnedMacSerial] 成对使用，否则会把邻居的地址当成自己的。 */
    private var learnedMac: String? = null
    private var learnedMacSerial: String? = null

    /** 已经打过广播结构日志的地址，避免刷屏。 */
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

    /** 页面进入前台。 */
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

    /** 页面离开，最后一个客户端走掉才停。 */
    fun release(client: Any) {
        clients.remove(client)
        if (clients.isEmpty()) stop()
    }

    /**
     * 界面切前后台。由 [App] 的 Activity 计数调用。
     *
     * 前台要「连续 + 无过滤」才能看见所有设备供用户绑定；后台换成「窗口 + 过滤」，
     * 否则熄屏后无过滤扫描会被系统掐掉（而且不会报错）。
     */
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

    /**
     * 权限刚授予、从设置页返回、切进电池列表时调用。
     * **不再只看 [state]**：标志说在扫但已经收不到广播，说明系统把扫描掐了，必须重建。
     */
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

    /** 用户手动点"重新扫描"：不看任何节流标志，强制停掉重开。 */
    fun forceRestart() {
        if (!foreground) {
            nextWindowAt = 0
            scheduleTick()
            return
        }
        restart(manual = true)
    }

    fun all(): List<Reading> = map.values.sortedByDescending { it.rssiSmooth }

    /** 当前品牌下扫到的连接型保护板，按信号强弱排。 */
    fun peers(): List<Peer> = peers.values.sortedByDescending { it.rssiSmooth }

    /**
     * 外部读到的电量（[BmsGatt] 连上保护板之后调用）。
     *
     * 走和广播读数完全一样的那条路（[upsert] → 监听器 → 界面/仪表），
     * 所以下游不需要知道这块电量是「听来的」还是「问来的」。
     */
    fun ingest(key: String, soc: Int) {
        val now = SystemClock.elapsedRealtime()
        val reading = Reading(serial = key, soc = soc, rssi = 0, seenElapsed = now)
        main.post {
            if (upsert(reading)) listeners.toList().forEach { it.onReadings() }
        }
    }

    /** 换品牌时清空，避免上一套设备（序列号 / MAC）跟新的一起混在列表里。 */
    fun clearReadings() {
        map.clear()
        rssiState.clear()
        peers.clear()
        listeners.toList().forEach { it.onReadings() }
    }

    fun get(serial: String?): Reading? = if (serial == null) null else map[serial]

    /**
     * 「还算实时」的时间窗：后台每 20 秒才来一包窗口，不能还按前台那 15 秒算，
     * 否则后台永远显示"已失联"。
     */
    fun freshWindowMs(): Long =
        if (foreground) FRESH_MS else WINDOW_INTERVAL_MS + WINDOW_MS + 8_000L

    /** 已绑定电池当前可用的电量；不在附近 / 没有绑定时返回 -1（界面据此显示 0）。 */
    fun freshSoc(serial: String?, maxAgeMs: Long = freshWindowMs()): Int {
        val reading = get(serial) ?: return -1
        val age = SystemClock.elapsedRealtime() - reading.seenElapsed
        return if (age in 0..maxAgeMs) reading.soc else -1
    }

    /**
     * 最后一次读到的电量，**即使已经过期也返回**（默认最多认 3 分钟）。
     *
     * 只给仪表显示用：短暂收不到广播时，画面应该停在最后一次真实读数，
     * 而不是掉成 0 / `--`（用户会以为电池没电了）。控制台的"是否在线"仍以 [freshSoc] 为准。
     */
    fun heldSoc(serial: String?, maxAgeMs: Long = HELD_MS): Int {
        if (serial == null) return -1
        val last = lastKnown[serial] ?: return -1
        val age = SystemClock.elapsedRealtime() - last.second
        return if (age in 0..maxAgeMs) last.first else -1
    }

    /** 距离上一次读到这块电池过去了多久（毫秒）。没读到过返回 null。 */
    fun lastSeenAgeMs(serial: String?): Long? {
        if (serial == null) return null
        val last = lastKnown[serial] ?: return null
        return (SystemClock.elapsedRealtime() - last.second).coerceAtLeast(0L)
    }

    /** 当前扫描口径，调试/日志用。 */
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

    // ------------------------------------------------------------------ 扫描启动 / 停止

    /** 前台：连续、无过滤、低延迟。 */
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
            // 前台传 null：名字里含电量，任何名称过滤器都会失效，
            // 而且「选择电池」页需要看见附近所有设备。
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

    /** 停掉当前会话并立刻重开。 */
    private fun restart(manual: Boolean) {
        if (clients.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (scanning) {
            val age = now - scanStartedAt
            // 非手动：刚开不久就别折腾（限流保护）；手动：给 1 秒的防连点
            if (age < (if (manual) 1_000L else MIN_RESTART_GAP_MS)) return
        }
        stopScanInternal()
        restartCount++
        Log.i(TAG, "BLE 扫描重建 #$restartCount（手动=$manual）")
        lastPacketAt = now
        if (foreground) openForegroundScan() else nextWindowAt = 0
        scheduleTick()
    }

    // ------------------------------------------------------------------ 后台窗口节奏

    /**
     * 开一个后台窗口：带过滤器，只开 [WINDOW_MS]。
     *
     * 用 `BALANCED` 而不是 `LOW_POWER`：LOW_POWER 的实际占空比只有 ~10%
     * （512ms 窗口 / 5.12s 间隔），4 秒里只监听半秒，遇上 1 秒一次的广播很可能一包都收不到。
     * BALANCED 在 4 秒里能实打实听 2 秒，按 20 秒一次算，整体占空比也只有 8%，完全够省。
     */
    private fun openWindow(now: Long) {
        val filters = buildFilters()
        val sig = filterSignature()
        if (sig != lastFilterSig) {
            lastFilterSig = sig
            // 换电池 / 首次学到 UUID 时只会打这一行，平时不刷屏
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
        // 启动失败就给 5 秒退避，别把重试打满（30 秒 5 次会直接限流）
        nextWindowAt = if (scanning) now + WINDOW_INTERVAL_MS else now + 5_000L
    }

    private fun closeWindow() {
        stopScanInternal()
        // 后台没人看界面，这一行是排障用的：0 条说明过滤器写错了或者电池不在
        Log.i(TAG, "后台窗口结束：收到 $windowReadings 条小哈广播")
        // 状态保持 SCANNING：别在"扫描中/未扫描"之间来回闪
    }

    /**
     * 过滤器：MAC（设备级，最准） + 学到的 service UUID（型号级，兜底），之间是 OR。
     *
     * 两个一起挂的原因：MAC 可能因为 RPA（可解析私有地址）轮换而失效，
     * 这时 UUID 能自动兜住，不需要"连续几个窗口没包再降级"那套迟钝的状态机。
     */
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

    /** 只用于日志：一眼看清后台到底挂了哪几档过滤器。 */
    private fun filterSignature(): String {
        val parts = ArrayList<String>(MAX_UUID_FILTERS + 1)
        if (learnedMac != null && learnedMacSerial == Prefs.batterySerial()) {
            parts += "mac=${learnedMac}"
        }
        learnedUuids.forEach { parts += "uuid=$it" }
        return if (parts.isEmpty()) "无（全量扫描）" else parts.joinToString(" + ")
    }

    // ------------------------------------------------------------------ 自检

    private fun scheduleTick() {
        if (ticking) return
        ticking = true
        main.postDelayed(ticker, TICK_MS)
    }

    /**
     * 每秒自检一次：
     * 1. 淘汰超时条目（蓝牙消失 → 列表跟着消失）；
     * 2. 前台：扫描"看着在跑但早就收不到包" → 重建；
     * 3. 后台：按时开关窗口；
     * 4. 没在扫（失败/蓝牙关/权限缺）→ 按退避重试。
     */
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
                // 连接型保护板靠 GATT 保活，后台不用再开扫描窗口，省一份电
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

    /** 移除太久没收到广播的条目，返回是否有变化。后台窗口周期更长，保留时间也要放宽。 */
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

    // ------------------------------------------------------------------ 广播处理

    private fun handle(result: ScanResult) {
        // 任何一个 BLE 广播都算扫描活着的证据，哪怕不是电池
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

    /**
     * 连接型保护板的候选设备。
     *
     * 它们的广播里没有电量，只有一个名字，所以这里只负责「名字对得上就记下来」，
     * 具体电量要等用户点了设备、[BmsGatt] 连上去读。名字匹配用的是当前选中的品牌，
     * 换了品牌立刻就不认旧名字 —— 这是「宁可空列表也不乱连」的代价。
     */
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

    /**
     * 学过滤器原料。
     *
     * - UUID 只从 `ScanRecord.serviceUuids` 学（照 NinebotDash），型号级，任何一条解析
     *   成功的小哈广播都可以学；0x16 服务数据里的 UUID **不收** —— `setServiceUuid`
     *   匹配不到它，收了也构造不出有效过滤器，反而挤掉真的 UUID。
     * - MAC 是设备级的，**只能从"名字解析出的序列号 == 已绑定序列号"这一条广播里学**，
     *   否则会把旁边那块电池的地址记成自己的（它还照样有包，看起来一切正常，只是电量永远不动）。
     */
    private fun learn(serial: String, record: ScanRecord?, address: String) {
        dumpAdOnce(address, record)

        val uuids = record?.serviceUuids?.map { it.uuid.toString().uppercase() }.orEmpty()
        if (uuids.isNotEmpty()) {
            var changed = false
            for (uuid in uuids) {
                if (learnedUuids.remove(uuid)) {
                    learnedUuids.add(uuid)      // 重新命中 → 提到队尾（最新）
                    changed = true
                    continue
                }
                if (learnedUuids.size >= MAX_UUID_FILTERS) {
                    learnedUuids.remove(learnedUuids.first())   // 淘汰最久没命中的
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

    /**
     * 第一次见到某个地址时，把原始广播字节打出来。
     *
     * 目的只有一个：确认这块电池的广播里到底有没有 service UUID（AD 类型 0x02/0x03/0x06/0x07）、
     * 或者只有名称（0x08/0x09）+ 厂商数据（0xFF）。没有 UUID 的这一档就学不到东西，
     * 只能靠 MAC —— 这一行日志是判断依据，换电池时第一眼看它，别删。
     */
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

    /** 乱序保护：旧样本不允许覆盖新样本。 */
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
