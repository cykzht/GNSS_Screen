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

class RtpSender(host: String) : Closeable {

    companion object {
        private const val TAG = "RtpSender"
        const val VIDEO_PORT = 5012
        const val CONTROL_PORT = 5013
        const val CHUNK = 1400
        private const val PT = 32

        private const val KEY_PACE_PACKETS = 6
        private const val KEY_PACE_MS = 1L
    }

    private val address = InetAddress.getByName(host)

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

    @Volatile var lastPongAt: Long = -1L
        private set

    @Volatile var pongCount: Long = 0
        private set

    @Volatile var packetsSent: Long = 0
        private set

    @Volatile var bytesSent: Long = 0
        private set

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

    fun timestamp(): Int = (System.currentTimeMillis() - startMs).toInt()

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

            if (keyframe && ++paced >= KEY_PACE_PACKETS) {
                paced = 0
                try {
                    Thread.sleep(KEY_PACE_MS)
                } catch (_: InterruptedException) {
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
