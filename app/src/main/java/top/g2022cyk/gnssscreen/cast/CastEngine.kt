package top.g2022cyk.gnssscreen.cast

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.max

/**
 * 投屏引擎：把 [DashboardFrame] 画出来的每一帧送进 H.264 编码器，再按仪表私有 RTP 打包发出去。
 *
 * 单线程的流水线（采集渲染 → 编码 → 打包发送）按固定节拍跑，比三四个线程互相等更可控：
 * 一帧画完立刻编码发送，来不及就跳过这一拍，绝不让延迟越积越多。
 */
object CastEngine {

    private const val TAG = "CastEngine"

    /** 供 [CastEngine] 渲染的一帧数据快照。由 UI 线程写，投屏线程读。 */
    data class Values(
        val speedKmh: Float = 0f,
        val soc: Int = -1,
        val bound: Boolean = false,
        val rangeText: String = "--",
        val rangeValid: Boolean = false,
        val tripText: String = "小计 0.00 km",
        val limitKmh: Int = 60,
        val limitEnabled: Boolean = true,
        val holdAtLimit: Boolean = true,
        /** 电摩模式；false 时按电自出图（刻度 25、读数封顶、无超速提示）。 */
        val moto: Boolean = false,
        /** 仪表左上角时间，空串不画。 */
        val clock: String = "",
        /** 时间位置偏移（画面宽/高的比例）。 */
        val clockDx: Float = 0f,
        val clockDy: Float = 0f,
    )

    data class Status(
        val running: Boolean,
        val host: String = "",
        val fps: Float = 0f,
        val kbps: Int = 0,
        val pong: Boolean = false,
        val message: String = "未开始投屏",
    )

    interface Listener {
        fun onStatus(status: Status)
    }

    @Volatile private var values = Values()
    @Volatile private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var current = Status(false)

    /**
     * 最近一次收到仪表 pong 的时刻（elapsedRealtime）。0 表示这次投屏还没被回应过。
     *
     * 链路监视靠它：仪表关机、手机走远、UDP 一片石沉大海时，唯一能感知到的就是
     * 「心跳还在发，pong 不再来」。见 [pongAgeMs]。
     */
    @Volatile private var lastPongAt = 0L

    /**
     * 第几次投屏。旧流水线退出得慢一拍时，不能让它把新一轮的 `running` / `thread` 改掉——
     * 断线收尾之后用户马上再点开始，正好会撞上这个时机。
     */
    @Volatile private var sessionId = 0

    /** 界面、通知、前台服务都要订阅状态，所以用多播而不是单个回调槽。 */
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    val isRunning: Boolean get() = running

    /**
     * 距上次收到仪表 pong 有多少毫秒；-1 表示这次投屏还没收到过任何回应。
     *
     * 从来没回应过时返回 -1：那种情况分不清"链路坏了"和"仪表本来就不回 pong"，
     * 交给用户自己判断，不能拿它当断线依据。
     */
    fun pongAgeMs(): Long {
        val at = lastPongAt
        return if (at <= 0L) -1L else SystemClock.elapsedRealtime() - at
    }

    fun status(): Status = current

    fun update(values: Values) {
        this.values = values
    }

    fun start(context: Context, host: String, profile: CastProfile) {
        if (running) return
        val target = host.trim()
        if (target.isEmpty()) {
            publish(Status(false, message = "还没填仪表地址"))
            return
        }
        if (profile.needsKcp) {
            publish(Status(false, target, message = "该预设需要 KCP，本版暂未实现"))
            return
        }
        running = true
        lastPongAt = 0L
        publish(Status(true, target, message = "正在连接…"))
        // View 放在调用线程（主线程）里创建，投屏线程只负责测量、绘制和编码
        val frame = DashboardFrame(context.applicationContext, profile.width, profile.height)
        val session = ++sessionId
        thread = thread(name = "cast-pipeline", isDaemon = true) {
            runPipeline(frame, target, profile, session)
        }
    }

    fun stop() = stop(null)

    /**
     * 停止投屏。[reason] 会原样写进状态里给界面显示（"仪表连接已断开…"这类），
     * 传 null 就是用户主动结束。
     *
     * 已经是停止状态时不再重复发布，避免把链路断开的提示盖成"已停止投屏"——
     * 服务收尾时会在 `onDestroy` 里再调一次 [stop]。
     */
    fun stop(reason: String?) {
        val wasRunning = running || current.running
        running = false
        thread?.interrupt()
        thread = null
        if (wasRunning) publish(Status(false, message = reason ?: "已停止投屏"))
    }

    /** 链路没了（仪表关机 / 手机走远 / Wi-Fi 断开）：带着原因停止。 */
    fun abort(reason: String) = stop(reason)

    private fun runPipeline(
        frame: DashboardFrame,
        host: String,
        profile: CastProfile,
        session: Int,
    ) {
        var sender: RtpSender? = null
        var encoder: H264Encoder? = null
        try {
            sender = RtpSender(host)
            sender.begin()
            encoder = H264Encoder(
                width = profile.width,
                height = profile.height,
                fps = profile.fps,
                bitrate = profile.bps,
            ) { data, keyframe, ptsUs ->
                sender.sendFrame(data, (ptsUs / 1000L).toInt(), keyframe)
            }
            encoder.start()

            // 循环里用这两个非空引用：`encoder` / `sender` 是可空的局部 var，
            // 在 lambda 与循环之间反复做智能转换既啰嗦又容易失效
            val enc: H264Encoder = encoder
            val snd: RtpSender = sender

            val intervalMs = profile.frameIntervalMs
            var frames = 0L
            var lastStatsAt = SystemClock.elapsedRealtime()
            var lastBytes = 0L
            var fps = 0f
            var kbps = 0

            // 分段耗时。render / encode 在这里自己计；取像素、转 YUV、发送由两个组件内部累计
            var renderNs = 0L
            var encodeNs = 0L

            /** 上一秒链路是否还被仪表回应着。false→true 的那一刻要主动补一个关键帧。 */
            var linkAlive = false

            /** 这次投屏有没有通过 pong。用来区分"刚连上"和"断过又回来"。 */
            var everAlive = false

            Log.i(TAG, "开始投屏 $host ${profile.label}")

            while (running && sessionId == session) {
                val frameStart = SystemClock.elapsedRealtime()
                val v = values
                frame.update(
                    speedKmh = v.speedKmh,
                    soc = v.soc,
                    bound = v.bound,
                    rangeText = v.rangeText,
                    rangeValid = v.rangeValid,
                    tripText = v.tripText,
                    limitKmh = v.limitKmh,
                    limitEnabled = v.limitEnabled,
                    holdAtLimit = v.holdAtLimit,
                    moto = v.moto,
                    clock = v.clock,
                    clockDx = v.clockDx,
                    clockDy = v.clockDy,
                )
                val tRender = System.nanoTime()
                val bitmap = frame.render()
                renderNs += System.nanoTime() - tRender

                val tEncode = System.nanoTime()
                if (enc.encode(bitmap)) frames++
                encodeNs += System.nanoTime() - tEncode

                val now = SystemClock.elapsedRealtime()
                if (now - lastStatsAt >= 1000L) {
                    val elapsed = now - lastStatsAt
                    val count = frames
                    fps = frames * 1000f / elapsed
                    kbps = ((sender.bytesSent - lastBytes) * 8 / elapsed).toInt()
                    frames = 0L
                    lastBytes = sender.bytesSent
                    lastStatsAt = now

                    // 分段耗时：取像素 / 转 YUV / 发送是组件内部累计的，这里读走后清零；
                    // "编码" = 整段减去这三块，剩下的才是 MediaCodec 真正花的时间
                    val n = if (count > 0L) count else 1L
                    val px = enc.pixelsNsAcc
                    val yuv = enc.yuvNsAcc
                    val send = snd.sendNsAcc
                    val encOnly = (encodeNs - px - yuv - send).coerceAtLeast(0L)
                    enc.pixelsNsAcc = 0L
                    enc.yuvNsAcc = 0L
                    snd.sendNsAcc = 0L
                    fun ms(ns: Long) = ns / 1_000_000f / n
                    val total = ms(renderNs) + ms(px) + ms(yuv) + ms(encOnly) + ms(send)
                    if (count > 0L) {
                        Log.i(
                            TAG,
                            "每帧 渲染=${"%.1f".format(ms(renderNs))} 取像素=${"%.1f".format(ms(px))} " +
                                "转YUV=${"%.1f".format(ms(yuv))} 编码=${"%.1f".format(ms(encOnly))} " +
                                "发送=${"%.1f".format(ms(send))} 合计=${"%.1f".format(total)}ms " +
                                "fps=${"%.1f".format(fps)} ${kbps}kbps",
                        )
                    }
                    renderNs = 0L
                    encodeNs = 0L

                    val alive = sender.lastPongAt > 0 &&
                        now - sender.lastPongAt < 5_000L
                    if (alive) {
                        lastPongAt = now
                        // 从"没有回应"回到"有回应"：中间多半丢过包，仪表那边已经冻在坏帧上了。
                        // 主动要一个 IDR，别让用户干等到下一个整秒的关键帧。
                        // 刚开始投屏的那一次不算（编码器本来就从 IDR 起步），否则日志会误报"恢复"。
                        if (!linkAlive && everAlive) {
                            enc.requestKeyFrame()
                            Log.i(TAG, "链路恢复，主动请求关键帧")
                        }
                        everAlive = true
                    } else if (linkAlive) {
                        Log.w(TAG, "仪表超过 5 s 没回 pong，链路疑似中断")
                    }
                    linkAlive = alive
                    publish(
                        Status(
                            running = true,
                            host = host,
                            fps = fps,
                            kbps = kbps,
                            pong = alive,
                            message = if (alive) "投屏中" else "已发送，仪表未回应",
                        )
                    )
                }

                val spent = SystemClock.elapsedRealtime() - frameStart
                val sleep = intervalMs - spent
                if (sleep > 0) {
                    try {
                        Thread.sleep(sleep)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "投屏失败", e)
            val reason = e.message ?: e.javaClass.simpleName
            publish(Status(false, host, message = "投屏失败：$reason"))
        } finally {
            // 只有还是"自己这一轮"才收全局状态；否则是上一轮在给新一轮让路
            if (sessionId == session) {
                running = false
                thread = null
                if (current.running) publish(Status(false, message = "已停止投屏"))
            }
            encoder?.release()
            sender?.close()
        }
    }

    private fun publish(next: Status) {
        current = next
        listeners.forEach { listener ->
            runCatching { listener.onStatus(next) }
        }
    }
}
