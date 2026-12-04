package top.g2022cyk.gnssscreen.cast

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import top.g2022cyk.gnssscreen.R

class P2pLink(private val context: Context) {

    enum class Phase { IDLE, SCANNING, RESOLVING, INVITING, CONNECTED }

    data class Peer(
        val name: String,
        val mac: String,
        val status: Int,
        val groupOwner: Boolean,
    ) {
        val statusText: String
            get() = when (status) {
                WifiP2pDevice.CONNECTED -> "已连接"
                WifiP2pDevice.INVITED -> "已邀请"
                WifiP2pDevice.FAILED -> "连接失败"
                WifiP2pDevice.AVAILABLE -> "可连接"
                else -> "不可用"
            }
    }

    interface Listener {
        fun onState(text: String)

        fun onPeers(peers: List<Peer>)

        fun onJoined(host: String, name: String, mac: String)

        fun onScanFinished(count: Int)

        fun onConnectionLost() {}
    }

    var listener: Listener? = null

    private val handler = Handler(Looper.getMainLooper())
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var wifiP2pEnabled = false

    private var pending: Pair<String, String>? = null

    var lastHost: String? = null
        private set

    var phase: Phase = Phase.IDLE
        private set

    var invitingMac: String? = null
        private set

    var connectedMac: String? = null
        private set

    val busy: Boolean get() = phase == Phase.INVITING || phase == Phase.RESOLVING

    var scanning: Boolean = false
        private set

    private var scanStartedAt = 0L
    private var lastCount = 0

    private var lastPeerHint = -1

    private var discovering = false
    private var discoveringSince = 0L

    private var resolveDeadline = 0L
    private var resolveStartedAt = 0L

    private var resolveAttempt = 0
    private val resolveTick = Runnable { resolveAndInvite(resolveAttempt) }

    private var everFound = false

    private var inviteTimeoutMs = INVITE_TIMEOUT_MS

    private val poller = object : Runnable {
        override fun run() {
            if (!scanning) return
            requestPeers()
            if (SystemClock.elapsedRealtime() - scanStartedAt < SCAN_WINDOW_MS) {
                handler.postDelayed(this, POLL_INTERVAL_MS)
            } else {
                finishScan()
            }
        }
    }

    private val inviteWatchdog = Runnable {
        if (phase != Phase.INVITING) return@Runnable
        Log.i(TAG, "邀请等待超时 ${inviteTimeoutMs / 1000}s，撤销邀请")
        channel?.let { c -> manager?.cancelConnect(c, null) }
        finishInvite(context.getString(R.string.cast_p2p_invite_timeout))
    }

    private val invitePoller = object : Runnable {
        override fun run() {
            if (phase != Phase.INVITING) return
            requestPeers()
            confirm()
            handler.postDelayed(this, INVITE_POLL_MS)
        }
    }

    fun open(): Boolean {
        if (channel != null) {
            refresh()
            return true
        }
        val service = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (service == null) {
            listener?.onState(context.getString(R.string.cast_p2p_unsupported))
            return false
        }
        manager = service
        channel = service.initialize(context, Looper.getMainLooper()) {
            channel = null
            listener?.onState(context.getString(R.string.cast_p2p_wifi_off))
        }
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) = handle(intent)
            }
            receiver = r
            ContextCompat.registerReceiver(context, r, filter, ContextCompat.RECEIVER_EXPORTED)
        }
        wifiP2pEnabled =
            (context.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.isWifiEnabled == true
        refresh()
        return true
    }

    fun close() {
        scanning = false
        handler.removeCallbacksAndMessages(null)
        channel?.let { c -> manager?.stopPeerDiscovery(c, null) }
        discovering = false
        discoveringSince = 0L
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
        channel = null
        phase = Phase.IDLE
        invitingMac = null
        connectedMac = null
    }

    fun refresh() {
        confirm()
    }

    private fun confirm() {
        val m = manager ?: return
        val c = channel ?: return
        m.requestConnectionInfo(c) { info ->
            if (!info.groupFormed) {
                if (phase == Phase.CONNECTED) {
                    phase = Phase.IDLE
                    lastHost = null
                    connectedMac = null
                    listener?.onState(context.getString(R.string.cast_p2p_dropped))
                    listener?.onConnectionLost()
                }
                return@requestConnectionInfo
            }
            if (info.isGroupOwner) {
                if (phase == Phase.INVITING) {
                    channel?.let { ch -> manager?.removeGroup(ch, null) }
                    finishInvite(context.getString(R.string.cast_p2p_became_go))
                }
                return@requestConnectionInfo
            }
            val host = info.groupOwnerAddress?.hostAddress ?: return@requestConnectionInfo
            joined(host)
        }
    }

    private fun joined(host: String) {
        val p = pending
        lastHost = host
        phase = Phase.CONNECTED
        connectedMac = p?.second ?: invitingMac ?: connectedMac
        invitingMac = null
        stopInviteTimers()
        scanning = false
        discovering = false
        handler.removeCallbacks(poller)
        pending = null
        Log.i(TAG, "已连接，组主地址 $host")
        listener?.onJoined(host, p?.first ?: "", p?.second ?: "")
    }

    fun scan() {
        val m = manager ?: return
        val c = channel ?: return
        if (!wifiP2pEnabled) {
            listener?.onState("先打开 Wi-Fi 再扫描")
            return
        }
        if (phase == Phase.INVITING || phase == Phase.RESOLVING) {
            listener?.onState(context.getString(R.string.cast_p2p_inviting_busy))
            return
        }
        if (phase == Phase.CONNECTED || lastHost != null) {
            listener?.onState("已连接，断开后才能重新扫描")
            return
        }
        listener?.onState("正在扫描附近设备…")
        phase = Phase.SCANNING
        scanning = true
        scanStartedAt = SystemClock.elapsedRealtime()
        m.requestPeers(c) { list -> deliver(list.deviceList) }
        discover(0)
        handler.removeCallbacks(poller)
        handler.postDelayed(poller, POLL_INTERVAL_MS)
    }

    private fun finishScan() {
        if (!scanning) return
        scanning = false
        handler.removeCallbacks(poller)
        if (phase == Phase.SCANNING) phase = Phase.IDLE
        requestPeers()
        listener?.onScanFinished(lastCount)
    }

    private fun discover(attempt: Int) {
        val m = manager ?: return
        val c = channel ?: return
        m.discoverPeers(c, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                discovering = true
                discoveringSince = SystemClock.elapsedRealtime()
                listener?.onState("扫描中…")
            }

            override fun onFailure(reason: Int) {
                if (reason == WifiP2pManager.BUSY && attempt < 2) {
                    discovering = false
                    m.stopPeerDiscovery(c, null)
                    handler.postDelayed({ discover(attempt + 1) }, 400L)
                } else {
                    listener?.onState("扫描失败：${reasonText(reason)}")
                }
            }
        })
    }

    fun join(name: String, mac: String) {
        val address = mac.trim().lowercase()
        if (!isMac(address)) {
            listener?.onState("MAC 格式不对")
            return
        }
        if (busy) {
            listener?.onState(context.getString(R.string.cast_p2p_inviting_busy))
            return
        }
        val label = name.trim().ifBlank { address }
        pending = name.trim() to address
        phase = Phase.RESOLVING
        invitingMac = address
        connectedMac = null
        lastPeerHint = -1
        everFound = false
        scanning = false
        lastHost = null
        handler.removeCallbacks(poller)
        handler.removeCallbacks(resolveTick)
        resolveAttempt = 0
        resolveStartedAt = SystemClock.elapsedRealtime()
        resolveDeadline = resolveStartedAt + RESOLVE_TIMEOUT_MS
        listener?.onState(context.getString(R.string.cast_p2p_resolving, label))
        Log.i(TAG, "开始查找 $label ($address)")
        resolveAndInvite(0)
    }

    private fun resolveAndInvite(attempt: Int) {
        val m = manager ?: return failResolve()
        val c = channel ?: return failResolve()
        if (phase != Phase.RESOLVING && phase != Phase.INVITING) return

        m.requestPeers(c) { list ->
            if (phase != Phase.RESOLVING && phase != Phase.INVITING) return@requestPeers
            val allowName = SystemClock.elapsedRealtime() - resolveStartedAt >= NAME_FALLBACK_MS
            val hit = findTarget(list.deviceList, allowName)
            if (hit == null) {
                if (SystemClock.elapsedRealtime() >= resolveDeadline) {
                    failResolve()
                } else {
                    ensureDiscovering()
                    resolveAttempt = attempt
                    handler.postDelayed(resolveTick, RESOLVE_POLL_MS)
                }
                return@requestPeers
            }

            val fresh = hit.deviceAddress.lowercase()
            if (!everFound) everFound = true
            if (fresh != invitingMac) {
                Log.i(TAG, "目标地址已变：${invitingMac} → $fresh（按设备名匹配）")
                listener?.onState(context.getString(R.string.cast_p2p_readdressed))
            }
            invitingMac = fresh
            pending = (pending?.first ?: "") to fresh
            if (phase == Phase.RESOLVING) {
                phase = Phase.INVITING
                val label = pending?.first?.takeIf { it.isNotBlank() } ?: fresh
                listener?.onState(context.getString(R.string.cast_p2p_inviting, label))
            }
            invite(fresh, attempt)
        }
    }

    private fun findTarget(list: Collection<WifiP2pDevice>, allowName: Boolean): WifiP2pDevice? {
        val mac = invitingMac ?: return null
        list.firstOrNull { it.deviceAddress?.equals(mac, true) == true }?.let { return it }
        if (!allowName) return null
        val want = pending?.first.orEmpty()
        if (want.isBlank()) return null
        return list.filter { it.deviceName?.equals(want, true) == true }.singleOrNull()
    }

    private fun ensureDiscovering() {
        val m = manager ?: return
        val c = channel ?: return
        val fresh = discovering &&
            SystemClock.elapsedRealtime() - discoveringSince < DISCOVERY_TTL_MS
        if (fresh) return
        discovering = true
        discoveringSince = SystemClock.elapsedRealtime()
        m.discoverPeers(c, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i(TAG, "开始发现，等目标出现在列表里")
            }

            override fun onFailure(reason: Int) {
                if (reason != WifiP2pManager.BUSY) {
                    Log.w(TAG, "discoverPeers 失败 reason=$reason")
                    discovering = false
                }
            }
        })
    }

    private fun stopDiscovery() {
        discovering = false
        discoveringSince = 0L
        channel?.let { c -> manager?.stopPeerDiscovery(c, null) }
    }

    private fun invite(address: String, attempt: Int) {
        val m = manager ?: return failInvite(-1)
        val c = channel ?: return failInvite(-1)
        if (phase != Phase.INVITING) return
        m.connect(c, buildConfig(address), object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (phase != Phase.INVITING) return
                Log.i(TAG, "邀请已提交（第 ${attempt + 1} 次）")
                listener?.onState(context.getString(R.string.cast_p2p_invited))
                armInviteTimers()
            }

            override fun onFailure(reason: Int) {
                if (phase != Phase.INVITING) return
                Log.w(TAG, "connect 失败 reason=$reason attempt=$attempt")
                when {
                    reason == WifiP2pManager.BUSY && attempt < MAX_ATTEMPTS -> {
                        listener?.onState(context.getString(R.string.cast_p2p_busy_retry))
                        m.cancelConnect(c, null)
                        handler.postDelayed({ invite(address, attempt + 1) }, BUSY_RETRY_MS)
                    }

                    reason == WifiP2pManager.ERROR && attempt < MAX_ATTEMPTS -> {
                        listener?.onState(context.getString(R.string.cast_p2p_recheck))
                        discovering = false
                        resolveAttempt = attempt + 1
                        handler.postDelayed(resolveTick, RECHECK_DELAY_MS)
                    }

                    reason == WifiP2pManager.P2P_UNSUPPORTED ->
                        finishInvite(context.getString(R.string.cast_p2p_unsupported))

                    else -> failInvite(reason)
                }
            }
        })
    }

    private fun failResolve() {
        if (phase != Phase.RESOLVING && phase != Phase.INVITING) return
        val name = pending?.first.orEmpty()
        val mac = invitingMac.orEmpty()
        Log.i(TAG, "查找超时 name=$name mac=$mac everFound=$everFound")
        val text = when {
            everFound -> context.getString(R.string.cast_p2p_submit_failed)
            name.isBlank() -> context.getString(R.string.cast_p2p_not_found_mac, mac)
            else -> context.getString(R.string.cast_p2p_not_found, name)
        }
        finishInvite(text)
    }

    private fun failInvite(reason: Int) {
        finishInvite(context.getString(R.string.cast_p2p_submit_failed_reason, reasonText(reason)))
    }

    private fun buildConfig(address: String): WifiP2pConfig {
        @Suppress("DEPRECATION")
        return WifiP2pConfig().apply {
            deviceAddress = address
            groupOwnerIntent = 0
        }
    }

    private fun armInviteTimers(timeoutMs: Long = INVITE_TIMEOUT_MS) {
        inviteTimeoutMs = timeoutMs
        handler.removeCallbacks(inviteWatchdog)
        handler.postDelayed(inviteWatchdog, timeoutMs)
        handler.removeCallbacks(invitePoller)
        handler.postDelayed(invitePoller, INVITE_POLL_MS)
        requestPeers()
    }

    private fun stopInviteTimers() {
        handler.removeCallbacks(inviteWatchdog)
        handler.removeCallbacks(invitePoller)
    }

    private fun finishInvite(text: String) {
        stopInviteTimers()
        handler.removeCallbacks(resolveTick)
        phase = Phase.IDLE
        invitingMac = null
        connectedMac = null
        pending = null
        listener?.onState(text)
    }

    fun disconnect() {
        val m = manager ?: return
        val c = channel ?: return
        stopInviteTimers()
        handler.removeCallbacks(resolveTick)
        pending = null
        phase = Phase.IDLE
        invitingMac = null
        connectedMac = null
        lastHost = null
        m.cancelConnect(c, null)
        stopDiscovery()
        m.removeGroup(c, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                listener?.onState("已断开")
            }

            override fun onFailure(reason: Int) {
                listener?.onState("断开失败：${reasonText(reason)}")
            }
        })
    }

    private fun handle(intent: Intent) {
        when (intent.action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                wifiP2pEnabled = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) ==
                    WifiP2pManager.WIFI_P2P_STATE_ENABLED
                if (!wifiP2pEnabled) {
                    finishInvite(context.getString(R.string.cast_p2p_wifi_off))
                } else if (channel == null) {
                    open()
                } else {
                    confirm()
                }
            }

            WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()

            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                confirm()
                if (phase == Phase.INVITING) Log.i(TAG, "连接状态变化（邀请中，继续等）")
            }
        }
    }

    private fun requestPeers() {
        val m = manager ?: return
        val c = channel ?: return
        m.requestPeers(c) { list -> deliver(list.deviceList) }
    }

    private fun deliver(list: Collection<WifiP2pDevice>) {
        val peers = list.mapNotNull { device ->
            val mac = device.deviceAddress ?: return@mapNotNull null
            if (mac.isBlank()) return@mapNotNull null
            Peer(
                name = device.deviceName?.takeIf { it.isNotBlank() } ?: "未命名设备",
                mac = mac.lowercase(),
                status = device.status,
                groupOwner = device.isGroupOwner,
            )
        }
        lastCount = peers.size
        listener?.onPeers(peers)

        val target = invitingMac ?: return
        val me = peers.firstOrNull { it.mac == target } ?: return
        if (me.status == lastPeerHint) return
        lastPeerHint = me.status
        when (me.status) {
            WifiP2pDevice.INVITED -> listener?.onState(context.getString(R.string.cast_p2p_invited))
            WifiP2pDevice.CONNECTED -> confirm()
        }
    }

    private fun reasonText(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "这台手机不支持 Wi-Fi Direct"
        WifiP2pManager.BUSY -> "系统忙"
        WifiP2pManager.ERROR -> "系统没找到这台设备（扫描列表已过期）"
        else -> "内部错误 $reason"
    }

    companion object {
        private const val TAG = "P2pLink"

        private const val SCAN_WINDOW_MS = 15_000L
        private const val POLL_INTERVAL_MS = 2_000L

        private const val INVITE_POLL_MS = 1_500L

        private const val RESOLVE_TIMEOUT_MS = 12_000L
        private const val RESOLVE_POLL_MS = 1_000L

        private const val NAME_FALLBACK_MS = 3_000L

        private const val BUSY_RETRY_MS = 800L

        private const val RECHECK_DELAY_MS = 900L

        private const val DISCOVERY_TTL_MS = 60_000L

        private const val INVITE_TIMEOUT_MS = 30_000L

        private const val MAX_ATTEMPTS = 4

        private val MAC = Regex("^([0-9a-f]{2}:){5}[0-9a-f]{2}$")

        fun isMac(value: String): Boolean = MAC.matches(value.trim().lowercase())
    }
}
