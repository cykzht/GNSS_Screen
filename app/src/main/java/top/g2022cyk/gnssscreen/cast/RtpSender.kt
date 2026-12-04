package top.g2022cyk.gnssscreen.cast

import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.Arrays
import kotlin.concurrent.thread

/**
 * 九号仪表的私有 RTP 发送器。
 *
 * 格式不是 RFC 6184，是从九号官方 App 抓包逆出来的自定义扩展头：20 字节固定头 + 裸 H.264 字节流，
 * 负载按 [CHUNK] 硬切，不对齐 NALU。字段含义（与 NinebotCast 的 RTPPacker 逐字节一致）：
 *
 * ```
 * [0]     0x90            V=2, X=1（带扩展头）
 * [1]     marker|32       payload type 固定 32，一帧的最后一个包置 marker
 * [2..3]  序号 BE16       逐包递增
 * [4..7]  时间戳 BE32     单位毫秒（不是 RTP 标准的 90kHz）
 * [8..14] 0
 * [15]    1
 * [16]    0
 * [17]    flags          0x10 帧首包 / 0x08 帧尾包 / 0x01 关键帧
 * [18..19] BE16(1024 | (时间戳低 10 位))
 * [20..]  负载
 * ```
 *
 * 控制通道走 5013，内容是 RTCP APP：子类型 5、payload type 204(0xCC)、length 4、app data [0,2]。
 * 仪表回 20 字节 pong（`85 CC 00 04` 开头），收到就说明链路通了。
 *
 * 本地端口故意不绑 5012/5013：九号出行在后台会占住这两个端口，绑了必然失败，用临时端口即可。
 */
class RtpSender(host: String) : Closeable {

    companion object {
        private const val TAG = "RtpSender"
        const val VIDEO_PORT = 5012
        const val CONTROL_PORT = 5013
        const val CHUNK = 1400
        private const val PT = 32

        /**
         * 关键帧发包的节流粒度：每发这么多个包让出 1 ms。
         *
         * 一个 IDR 在 2 Mbps 下是 30~70 KB，也就是 22~50 个包。原来这些包在一毫秒内被
         * `send` 连珠炮一样全塞进内核，仪表那边收缓冲小的就会丢尾部的包 —— 丢一个包
         * 整帧就废了，后续 P 帧一路引用坏参考，一直花到下一个 IDR（最长 1 秒）。
         *
         * 6 个包 ≈ 8.4 KB/ms（约 67 Mbps），刚好把突发摊平到接近空口实际能力，
         * 又不至于给关键帧加上肉眼能感知的延迟（50 个包也就多 8 ms，每秒才一次）。
         */
        private const val KEY_PACE_PACKETS = 6
        private const val KEY_PACE_MS = 1L
    }

    private val address = InetAddress.getByName(host)

    /**
     * 视频 socket。
     *
     * 发送缓冲放大到 512 KB：一个关键帧 30～70 KB，原来会在一毫秒内连发几十个包，
     * 缓冲太小的机型（有些默认只有 64 KB）会在内核里就丢掉，表现是"突然糊一下再等一秒"。
     * 放太大反而会让包在本地排队、把延迟堆起来，所以只到 512 KB，不追到底。
     */
    private val videoSocket = DatagramSocket().apply {
        soTimeout = 200
        runCatching { sendBufferSize = 512 * 1024 }
    }
    private val controlSocket = DatagramSocket().apply { soTimeout = 200 }

    private val buffer = ByteArray(20 + CHUNK)
    private val videoPacket = DatagramPacket(buffer, buffer.size, address, VIDEO_PORT)
    private val controlPacket = DatagramPacket(ByteArray(20), 20, address, CONTROL_PORT)
    private val receiveBuffer = ByteArray(64)
    private val receivePacket = DatagramPacket(receiveBuffer, receiveBuffer.size)

    private var sequence = 0
    private var heartbeatSeq = 0
    private var startMs = 0L

    @Volatile private var running = true

    /**
     * 最近一次收到 pong 的时刻，**elapsedRealtime 基准**（不是墙上时间）。
     *
     * 用 [System.currentTimeMillis] 会和调用方（CastEngine 拿 elapsedRealtime 做减法）
     * 混成两个时基，差值永远是负数，"链路还活着"就恒为真，断线永远发现不了。
     */
    @Volatile var lastPongAt: Long = -1L
        private set

    @Volatile var pongCount: Long = 0
        private set

    @Volatile var packetsSent: Long = 0
        private set

    @Volatile var bytesSent: Long = 0
        private set

    /** 发送段累计耗时（纳秒），由投屏线程每秒回读一次后清零。 */
    var sendNsAcc = 0L

    private val receiveThread = thread(name = "cast-pong", isDaemon = true) {
        while (running) {
            try {
                controlSocket.receive(receivePacket)
                if (isPong(receiveBuffer, receivePacket.length)) {
                    pongCount++
                    lastPongAt = SystemClock.elapsedRealtime()
                }
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                if (running) Log.w(TAG, "pong 接收失败: ${e.javaClass.simpleName}")
            }
        }
    }

    private val heartbeatThread = thread(name = "cast-heartbeat", isDaemon = true) {
        while (running) {
            try {
                sendHeartbeat()
                // 官方两种心跳格式都见过，每 5 拍补一个带计数器的变体
                if (heartbeatSeq % 5 == 0) sendPing()
            } catch (e: Exception) {
                if (running) Log.w(TAG, "心跳发送失败: ${e.javaClass.simpleName}")
            }
            try {
                Thread.sleep(1_000L)
            } catch (_: InterruptedException) {
                return@thread
            }
        }
    }

    fun begin() {
        startMs = System.currentTimeMillis()
    }

    /** 毫秒时间戳，从本次投屏开始计时，直接塞进 RTP 头。 */
    fun timestamp(): Int = (System.currentTimeMillis() - startMs).toInt()

    /** 把一个完整访问单元（Annex-B 字节流）切成若干 RTP 包发出去。 */
    fun sendFrame(data: ByteArray, timestampMs: Int, keyframe: Boolean) {
        if (data.isEmpty()) return
        val tSend = System.nanoTime()
        var offset = 0
        var paced = 0
        while (offset < data.size) {
            val length = minOf(CHUNK, data.size - offset)
            val first = offset == 0
            val last = offset + length >= data.size
            sequence = (sequence + 1) and 0xFFFF

            buffer[0] = 0x90.toByte()
            buffer[1] = ((if (last) 0x80 else 0x00) or PT).toByte()
            buffer[2] = (sequence shr 8).toByte()
            buffer[3] = (sequence and 0xFF).toByte()
            buffer[4] = (timestampMs ushr 24).toByte()
            buffer[5] = (timestampMs ushr 16).toByte()
            buffer[6] = (timestampMs ushr 8).toByte()
            buffer[7] = timestampMs.toByte()
            for (i in 8..14) buffer[i] = 0
            buffer[15] = 1
            buffer[16] = 0
            buffer[17] = (
                (if (first) 0x10 else 0x00) or
                    (if (keyframe) 0x01 else 0x00) or
                    (if (last) 0x08 else 0x00)
                ).toByte()
            val tag = 1024 or (timestampMs and 1023)
            buffer[18] = (tag shr 8).toByte()
            buffer[19] = (tag and 0xFF).toByte()
            System.arraycopy(data, offset, buffer, 20, length)

            videoPacket.length = 20 + length
            videoSocket.send(videoPacket)
            packetsSent++
            bytesSent += (20 + length).toLong()

            // 只有关键帧需要节流：P 帧一共就十几个包，攒不出突发
            if (keyframe && ++paced >= KEY_PACE_PACKETS) {
                paced = 0
                try {
                    Thread.sleep(KEY_PACE_MS)
                } catch (_: InterruptedException) {
                    // 停止投屏：剩下的包没人要了，直接放弃这一帧
                    break
                }
            }

            offset += length
        }
        sendNsAcc += System.nanoTime() - tSend
    }

    private fun sendHeartbeat() {
        val data = controlPacket.data
        Arrays.fill(data, 0)
        data[0] = 0x85.toByte()
        data[1] = 0xCC.toByte()
        data[2] = 0
        data[3] = 4
        data[19] = 2
        controlPacket.length = 20
        controlSocket.send(controlPacket)
        heartbeatSeq++
    }

    private fun sendPing() {
        val data = controlPacket.data
        Arrays.fill(data, 0)
        data[0] = 0x85.toByte()
        data[1] = 0xCC.toByte()
        data[2] = 0
        data[3] = 4
        data[12] = (heartbeatSeq and 0xFF).toByte()
        data[13] = ((heartbeatSeq shr 8) and 0xFF).toByte()
        data[14] = ((heartbeatSeq shr 16) and 0xFF).toByte()
        data[15] = ((heartbeatSeq shr 24) and 0xFF).toByte()
        data[16] = 2
        controlPacket.length = 20
        controlSocket.send(controlPacket)
    }

    /** 只认 `85 CC 00 04` + 20 字节，别的一律当噪声：官方回包字段和抓包假设并不完全一致。 */
    private fun isPong(data: ByteArray, length: Int): Boolean =
        length == 20 &&
            data[0] == 0x85.toByte() &&
            data[1] == 0xCC.toByte() &&
            data[2] == 0.toByte() &&
            data[3] == 4.toByte()

    override fun close() {
        running = false
        runCatching { receiveThread.interrupt() }
        runCatching { heartbeatThread.interrupt() }
        runCatching { videoSocket.close() }
        runCatching { controlSocket.close() }
    }
}
