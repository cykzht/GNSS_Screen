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

/**
 * Wi-Fi Direct（P2P）：扫描附近仪表、邀请它、加入它建的组、拿到组主地址。
 *
 * 这一层不碰任何私有协议，全部是 `android.net.wifi.p2p` 的系统能力——和系统设置里
 * 「WLAN 直连」点一下连接走的是同一套 API、同一套协商流程。系统页能连上，这里就应该能连上，
 * 前提是把这几件容易踩的事做对：
 *
 * 1. **`connect()` 只接受"当前扫描列表里"的设备**。没有扫描就直接连（例如照着手输的 MAC 连），
 *    系统找不到这台设备，会立刻回调 ERROR(0)。所以"重连上次 / 手动指定"必须先扫一遍，
 *    扫到目标再连——扫描列表就是 connect 的输入。
 * 2. **扫描一旦停掉，列表就不新鲜了**。不要用 `stopPeerDiscovery()` 去"准备" connect：
 *    停了之后再连，照样 ERROR。发现要一直开着，直到连上为止。
 * 3. **邀请要等**。系统页面上是 "已邀请 → 已连接"，中间隔着几秒协商。`connect()` 成功只代表
 *    邀请发出去了，不代表连上；这期间 `WIFI_P2P_CONNECTION_CHANGED_ACTION` 里 groupFormed
 *    经常还是 false，绝不能据此判定"仪表拒绝了"。
 * 4. **groupOwnerIntent 必须给 0**（最不想当组主）。万一手机自己成了 GO，组主地址就是本机，
 *    发出去的包没人收，表现为"连上了但一直黑屏"——所以拿到组信息会检查 isGroupOwner 并明确报错。
 *
 * 对外只有一个 [Phase]：IDLE / SCANNING / INVITING / CONNECTED，界面据此显示"已邀请""已连接"。
 */
class P2pLink(private val context: Context) {

    enum class Phase { IDLE, SCANNING, RESOLVING, INVITING, CONNECTED }

    data class Peer(
        val name: String,
        val mac: String,
        val status: Int,
        val groupOwner: Boolean,
    ) {
        /** 说法对齐系统「WLAN 直连」页面，用户一眼能对上。 */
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
        /** 过程提示，显示在面板标题右边那一行小字上。 */
        fun onState(text: String)

        /** 扫描结果，可能为空列表。 */
        fun onPeers(peers: List<Peer>)

        /** 已加入组；[host] 是组主（仪表）地址，[name]/[mac] 在"自动恢复"时为空串。 */
        fun onJoined(host: String, name: String, mac: String)

        /** 一轮扫描结束，[count] 是最后看到的设备数。 */
        fun onScanFinished(count: Int)

        /** 已经建立的组没了（仪表那边关了投屏）。界面要把"已连接"改回可用。 */
        fun onConnectionLost() {}
    }

    var listener: Listener? = null

    private val handler = Handler(Looper.getMainLooper())
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var wifiP2pEnabled = false

    /** 正在连的目标：设备名 to MAC。用来在连上之后做身份核对。 */
    private var pending: Pair<String, String>? = null

    /** 上一次成功拿到的组主地址，页面重建时可以直接复用。 */
    var lastHost: String? = null
        private set

    /** 当前阶段。界面用它区分"已邀请"和"已连接"。 */
    var phase: Phase = Phase.IDLE
        private set

    /** 正在邀请的设备 MAC（小写）。扫描列表里那一行据此显示"已邀请"。 */
    var invitingMac: String? = null
        private set

    /**
     * 已经连上的设备 MAC（小写）。
     *
     * 系统 peer 列表里的 status 字段更新滞后：组都建好了，它那边可能还挂着 INVITED。
     * 界面不能照抄这个过期值，否则连上之后列表仍然写着"已邀请"。这一份是我们自己确认过的。
     */
    var connectedMac: String? = null
        private set

    /** 正在连接中（找设备或等仪表接受）。这期间扫描回来的列表不该把提示盖掉。 */
    val busy: Boolean get() = phase == Phase.INVITING || phase == Phase.RESOLVING

    /** 一轮扫描是否还在进行。 */
    var scanning: Boolean = false
        private set

    private var scanStartedAt = 0L
    private var lastCount = 0

    /** 邀请阶段已经对用户提示过的 peer 状态，避免同一句话反复刷。 */
    private var lastPeerHint = -1

    /** 发现是否已经发起。停掉发现会让 peer 列表失效，所以只在连上/断开时才关。 */
    private var discovering = false
    private var discoveringSince = 0L

    /** "先找到设备、再邀请"这一轮的截止时间。 */
    private var resolveDeadline = 0L
    private var resolveStartedAt = 0L

    /** 当前查找轮次；配合 [resolveTick]，重新查找时能取消上一轮遗留的轮询。 */
    private var resolveAttempt = 0
    private val resolveTick = Runnable { resolveAndInvite(resolveAttempt) }

    /** 这一轮是否真的在列表里见到过目标：决定失败时提示"没找到"还是"发不出去"。 */
    private var everFound = false

    /** 本次等待窗口的长度：提交成功给长的，提交全灭给短的。 */
    private var inviteTimeoutMs = INVITE_TIMEOUT_MS

    /**
     * P2P 的 peer 列表只在"有变化"时广播，附近一台设备都没有时一条广播都不会来，
     * 界面就会永远停在"扫描中"。所以自己按 2 秒轮询一次，最多 15 秒，到点收工。
     */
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

    /** 邀请阶段的看门狗：到点还没连上才算失败。 */
    private val inviteWatchdog = Runnable {
        if (phase != Phase.INVITING) return@Runnable
        Log.i(TAG, "邀请等待超时 ${inviteTimeoutMs / 1000}s，撤销邀请")
        channel?.let { c -> manager?.cancelConnect(c, null) }
        finishInvite(context.getString(R.string.cast_p2p_invite_timeout))
    }

    /**
     * 邀请阶段每 1.5 秒做两件事：拉一次 peer 状态（把"已邀请"刷到列表上）、
     * 问一次组信息（连上就立刻拿地址，不必等广播）。
     */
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
        // 关掉再打开 Wi-Fi 会走到这里重建 channel，但广播已经收着了，不能再注册一遍
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) = handle(intent)
            }
            receiver = r
            // 这四个 action 都是 protected broadcast，只有系统能发，第三方伪造会抛 SecurityException，
            // 所以用 EXPORTED 注册是安全的；换成 NOT_EXPORTED 在部分 ROM 上收不到系统发的 P2P 广播。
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

    /** 看看当前是不是已经在某个组里（比如刚进配置页、或从后台回来）。 */
    fun refresh() {
        confirm()
    }

    /** 问一次连接信息：已经在组里就直接完成，否则什么都不做。 */
    private fun confirm() {
        val m = manager ?: return
        val c = channel ?: return
        m.requestConnectionInfo(c) { info ->
            if (!info.groupFormed) {
                if (phase == Phase.CONNECTED) {
                    // 之前连着，现在组没了：多半是仪表那头关了投屏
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
        // 组已经建好了，不再需要发现；系统建组时通常已经自己把发现停了，这里只同步标志，
        // 不主动 stopPeerDiscovery——那有可能把刚建好的组带掉。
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
            // 组已经建好了，再 discoverPeers 只会得到 BUSY
            listener?.onState("已连接，断开后才能重新扫描")
            return
        }
        listener?.onState("正在扫描附近设备…")
        phase = Phase.SCANNING
        scanning = true
        scanStartedAt = SystemClock.elapsedRealtime()
        // 先把已知的结果刷一次，用户不用干等广播
        m.requestPeers(c) { list -> deliver(list.deviceList) }
        discover(0)
        handler.removeCallbacks(poller)
        handler.postDelayed(poller, POLL_INTERVAL_MS)
    }

    private fun finishScan() {
        if (!scanning) return
        scanning = false
        handler.removeCallbacks(poller)
        // 注意：这里**不关发现**。列表里的设备就是 connect 的输入，关掉发现后列表会失效，
        // 用户在扫描结束后再点某一台设备就会 ERROR(0)。发现留到连上/断开/退出时再关。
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
                    // 已经在扫了：先停再重开，拿一份新的
                    discovering = false
                    m.stopPeerDiscovery(c, null)
                    handler.postDelayed({ discover(attempt + 1) }, 400L)
                } else {
                    listener?.onState("扫描失败：${reasonText(reason)}")
                }
            }
        })
    }

    // ---------- 邀请 / 加入组 ----------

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
        // 关键：不管目标是从扫描列表点来的、还是"重连上次/手动指定"给的，
        // 都先确认它出现在当前扫描列表里，再提交邀请。connect 不认识列表外的设备。
        resolveAndInvite(0)
    }

    /**
     * 先扫到目标，再邀请。
     *
     * `connect()` 的输入是系统维护的 peer 列表：设备不在列表里就立刻 ERROR(0)。
     * "重连上次 / 手动指定"没有经过扫描，列表是空的，所以以前怎么重试都失败。
     * 这里补上扫描这一步，并且**扫到之后不关发现**——一关列表就失效，紧跟的 connect 又会 ERROR。
     */
    private fun resolveAndInvite(attempt: Int) {
        val m = manager ?: return failResolve()
        val c = channel ?: return failResolve()
        if (phase != Phase.RESOLVING && phase != Phase.INVITING) return

        m.requestPeers(c) { list ->
            if (phase != Phase.RESOLVING && phase != Phase.INVITING) return@requestPeers
            // 前 3 秒只认 MAC；设备确实换了地址，才允许按名字认领（同名多台则不猜）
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

    /** MAC 优先；扫描一段时间仍找不到 MAC，才允许按设备名认领。 */
    private fun findTarget(list: Collection<WifiP2pDevice>, allowName: Boolean): WifiP2pDevice? {
        val mac = invitingMac ?: return null
        list.firstOrNull { it.deviceAddress?.equals(mac, true) == true }?.let { return it }
        if (!allowName) return null
        val want = pending?.first.orEmpty()
        if (want.isBlank()) return null
        // 同名多台时不猜，避免连到别人的设备
        return list.filter { it.deviceName?.equals(want, true) == true }.singleOrNull()
    }

    /** 发起发现；已经在扫就不重复调（会拿 BUSY）。 */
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
                // BUSY = 发现本来就在跑，正合适；其它错误下一轮再试
                if (reason != WifiP2pManager.BUSY) {
                    Log.w(TAG, "discoverPeers 失败 reason=$reason")
                    discovering = false
                }
            }
        })
    }

    /** 只有"不再需要 connect"时才关发现：连上之后、断开、退出页面。 */
    private fun stopDiscovery() {
        discovering = false
        discoveringSince = 0L
        channel?.let { c -> manager?.stopPeerDiscovery(c, null) }
    }

    /**
     * 提交邀请。此时目标一定已经在扫描列表里（见 [resolveAndInvite]），
     * 剩下的失败只有两类：系统忙、列表又过期了。
     */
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
                    // 系统忙（多半是上一次请求还没收尾）：撤掉它，稍等再提交。
                    // 不要停发现——停了列表就空，下一次 connect 还是 ERROR。
                    reason == WifiP2pManager.BUSY && attempt < MAX_ATTEMPTS -> {
                        listener?.onState(context.getString(R.string.cast_p2p_busy_retry))
                        m.cancelConnect(c, null)
                        handler.postDelayed({ invite(address, attempt + 1) }, BUSY_RETRY_MS)
                    }

                    // 列表可能又过期了：重新扫，等目标重新出现再连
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

    /** 到点还没结果：分清"根本没找到设备"和"找到了但发不出去"，给出的下一步不一样。 */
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
        // 用传统构造函数而不是 Builder：API 36 起 Builder 只收 MacAddress，并且把
        // setGroupOwnerIntent 拿掉了，而"不想当组主"这件事恰恰必须靠它。
        // 也不设 WpsInfo：普通连接不需要 WPS，系统直连页同样不传，少一个失败面。
        @Suppress("DEPRECATION")
        return WifiP2pConfig().apply {
            deviceAddress = address
            // 0 = 最不愿意当组主。仪表必须是 GO，否则组主地址变成手机自己，画面发不出去。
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

    /** 邀请以失败收场：清干净状态，给一句能操作的话。 */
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
        // 先撤掉可能还在飞的邀请，再解散组；只 removeGroup 在部分机型上会留下半截邀请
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
                // 连上/掉线都交给 confirm() 判断；邀请期间 groupFormed=false 是常态，不能当失败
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

        // 邀请阶段把真实协商结果回显出来：已邀请 → 已连接，和系统页面一致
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

        /** 邀请阶段的轮询间隔：够快能看到"已邀请"，又不至于把系统刷累。 */
        private const val INVITE_POLL_MS = 1_500L

        /** "先找到设备"这一轮最多等多久。够扫到一台刚开机/刚开投屏的仪表。 */
        private const val RESOLVE_TIMEOUT_MS = 12_000L
        private const val RESOLVE_POLL_MS = 1_000L

        /** 先只认 MAC；超过这个时间还找不到，才允许按设备名认领（仪表可能换了 P2P 地址）。 */
        private const val NAME_FALLBACK_MS = 3_000L

        /** 系统忙之后等多久再提交。 */
        private const val BUSY_RETRY_MS = 800L

        /** ERROR（列表过期）之后，等多久重新找目标。 */
        private const val RECHECK_DELAY_MS = 900L

        /** 一次发现的有效期。超过就重新发起，避免系统自己超时停了我们还以为在扫。 */
        private const val DISCOVERY_TTL_MS = 60_000L

        /**
         * 邀请等待窗口。系统直连页一般几秒完成协商，仪表作为 GO 有时要十几秒，
         * 所以给 30 秒——期间任何动静（peer 变已邀请、组建成）都能提前结束等待。
         */
        private const val INVITE_TIMEOUT_MS = 30_000L

        /** connect 最多尝试次数（含首次）。 */
        private const val MAX_ATTEMPTS = 4

        private val MAC = Regex("^([0-9a-f]{2}:){5}[0-9a-f]{2}$")

        fun isMac(value: String): Boolean = MAC.matches(value.trim().lowercase())
    }
}
