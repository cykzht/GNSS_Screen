package top.g2022cyk.gnssscreen.cast

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.max

object CastEngine {

    private const val TAG = "CastEngine"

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
        val moto: Boolean = false,
        val clock: String = "",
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

    @Volatile private var lastPongAt = 0L

    @Volatile private var sessionId = 0

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    val isRunning: Boolean get() = running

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
        val frame = DashboardFrame(context.applicationContext, profile.width, profile.height)
        val session = ++sessionId
        thread = thread(name = "cast-pipeline", isDaemon = true) {
            runPipeline(frame, target, profile, session)
        }
    }

    fun stop() = stop(null)

    fun stop(reason: String?) {
        val wasRunning = running || current.running
        running = false
        thread?.interrupt()
        thread = null
        if (wasRunning) publish(Status(false, message = reason ?: "已停止投屏"))
    }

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

            val enc: H264Encoder = encoder
            val snd: RtpSender = sender

            val intervalMs = profile.frameIntervalMs
            var frames = 0L
            var lastStatsAt = SystemClock.elapsedRealtime()
            var lastBytes = 0L
            var fps = 0f
            var kbps = 0

            var renderNs = 0L
            var encodeNs = 0L

            var linkAlive = false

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
