package top.g2022cyk.gnssscreen.cast

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private var bitrate: Int,
    private val onAccessUnit: (data: ByteArray, keyframe: Boolean, ptsUs: Long) -> Unit,
) {

    companion object {
        private const val TAG = "H264Encoder"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        private const val TIMEOUT_US = 10_000L

        private const val DRAIN_TIMEOUT_US = 8_000L

        private const val PRIORITY_REALTIME = 0

        @Volatile
        var dumpTo: java.io.File? = null

        private val Y_R = IntArray(256) { 66 * it }
        private val Y_G = IntArray(256) { 129 * it }
        private val Y_B = IntArray(256) { 25 * it }
        private val U_R = IntArray(256) { -38 * it }
        private val U_G = IntArray(256) { -74 * it }
        private val U_B = IntArray(256) { 112 * it }
        private val V_R = IntArray(256) { 112 * it }
        private val V_G = IntArray(256) { -94 * it }
        private val V_B = IntArray(256) { -18 * it }
    }

    private var codec: MediaCodec? = null
    private var spsPps: ByteArray? = null
    private var argb = IntArray(width * height)
    private val bufferInfo = MediaCodec.BufferInfo()
    private var started = false
    private var frameIndex = 0L

    var pixelsNsAcc = 0L
    var yuvNsAcc = 0L

    private var yRow = ByteArray(0)
    private var uvRow = ByteArray(0)

    private var uvUFirst: Boolean? = null

    private var uvChecked = false

    private var planeChecked = false

    private var tailWrites = 0L

    private val CHECK_X = IntArray(8)
    private val CHECK_U = IntArray(8)
    private val CHECK_V = IntArray(8)

    fun start() {
        codec = open()
        started = true
    }

    private fun open(): MediaCodec {
        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            runCatching {
                setInteger(MediaFormat.KEY_PRIORITY, PRIORITY_REALTIME)
                setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
            }
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            setInteger(
                MediaFormat.KEY_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
            )
            setInteger(
                MediaFormat.KEY_LEVEL,
                MediaCodecInfo.CodecProfileLevel.AVCLevel31
            )
        }
        val encoder = MediaCodec.createEncoderByType(MIME)
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w(TAG, "Flexible 被拒，改用默认 YUV 格式: ${e.javaClass.simpleName}")
            format.removeKey(MediaFormat.KEY_COLOR_FORMAT)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        encoder.start()
        return encoder
    }

    fun encode(bitmap: Bitmap): Boolean {
        val c = codec ?: return false
        if (!started) return false
        val inputIndex = try {
            c.dequeueInputBuffer(TIMEOUT_US)
        } catch (e: Exception) {
            Log.w(TAG, "取输入缓冲失败: ${e.javaClass.simpleName}")
            -1
        }
        if (inputIndex >= 0) {
            val ptsUs = frameIndex * 1_000_000L / fps
            val image: Image? = try {
                c.getInputImage(inputIndex)
            } catch (e: Exception) {
                Log.w(TAG, "getInputImage 不可用: ${e.javaClass.simpleName}")
                null
            }
            if (image == null) {
                throw IllegalStateException("这台手机的编码器不支持 YUV 直写")
            }
            fillYuv(bitmap, image)
            c.queueInputBuffer(inputIndex, 0, imageSize(image), ptsUs, 0)
            frameIndex++
        }
        drain()
        return inputIndex >= 0
    }

    private fun imageSize(image: Image): Int {
        return width * height * 3 / 2
    }

    private fun drain() {
        val c = codec ?: return
        var first = true
        while (true) {
            val index = try {
                c.dequeueOutputBuffer(bufferInfo, if (first) DRAIN_TIMEOUT_US else 0L)
            } catch (e: Exception) {
                return
            }
            first = false
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = c.outputFormat
                    val sps = format.getByteBuffer("csd-0")?.let { toArray(it) }
                    val pps = format.getByteBuffer("csd-1")?.let { toArray(it) }
                    if (sps != null && pps != null) {
                        spsPps = sps + pps
                    }
                }
                index >= 0 -> {
                    val out = c.getOutputBuffer(index) ?: continue
                    val keyframe = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (bufferInfo.size > 0) {
                        out.position(bufferInfo.offset)
                        out.limit(bufferInfo.offset + bufferInfo.size)
                        var data = toArray(out)
                        data = toAnnexB(data)
                        if (keyframe) {
                            val params = spsPps
                            if (params != null && !data.containsSps()) data = params + data
                        }
                        onAccessUnit(data, keyframe, bufferInfo.presentationTimeUs)
                        dump(data)
                    }
                    c.releaseOutputBuffer(index, false)
                }
                else -> return
            }
        }
    }

    private fun dump(data: ByteArray) {
        val file = dumpTo ?: return
        runCatching {
            if (file.length() > 24L * 1024 * 1024) return
            java.io.FileOutputStream(file, true).use { it.write(data) }
        }
    }

    fun requestKeyFrame() {
        val c = codec ?: return
        runCatching {
            c.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        }
    }

    fun setBitrate(bps: Int) {
        if (bps == bitrate) return
        bitrate = bps
        val c = codec ?: return
        runCatching {
            c.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps)
            })
        }
        requestKeyFrame()
    }

    fun release() {
        started = false
        val c = codec ?: return
        codec = null
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    private fun fillYuv(bitmap: Bitmap, image: Image) {
        val tPixels = System.nanoTime()
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        pixelsNsAcc += System.nanoTime() - tPixels

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val tYuv = System.nanoTime()
        if (yPlane.pixelStride == 1 && uPlane.pixelStride == 2 && vPlane.pixelStride == 2 &&
            uPlane.rowStride == vPlane.rowStride && width % 2 == 0 && height % 2 == 0
        ) {
            fillFlat(
                yPlane.buffer, yPlane.rowStride,
                uPlane.buffer, vPlane.buffer, uPlane.rowStride,
            )
        } else {
            fillGeneric(yPlane, uPlane, vPlane)
        }
        yuvNsAcc += System.nanoTime() - tYuv
    }

    private fun fillFlat(
        yBuffer: ByteBuffer,
        yRowStride: Int,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        uvRowStride: Int,
    ) {
        if (yRow.size < width) yRow = ByteArray(width)
        if (uvRow.size < uvRowStride) uvRow = ByteArray(uvRowStride)
        val yLine = yRow
        val uvLine = uvRow
        val halfW = width / 2
        val rows = height / 2

        var src = 0
        var yOff = 0
        for (y in 0 until height) {
            var x = 0
            while (x < width) {
                val c = argb[src++]
                val luma = (
                    (Y_R[(c shr 16) and 0xFF] + Y_G[(c shr 8) and 0xFF] +
                        Y_B[c and 0xFF] + 128) shr 8
                    ) + 16
                yLine[x] = luma.toByte()
                x++
            }
            if (yOff + width <= yBuffer.limit()) {
                yBuffer.position(yOff)
                yBuffer.put(yLine, 0, width)
            } else {
                tailWrites++
                var i = 0
                while (i < width && yOff + i < yBuffer.limit()) {
                    yBuffer.put(yOff + i, yLine[i])
                    i++
                }
            }
            yOff += yRowStride
        }

        val uFirst = uvUFirst ?: detectInterleave(uBuffer, vBuffer)
        val target = if (uFirst) uBuffer else vBuffer
        val uSlot = if (uFirst) 0 else 1
        val vSlot = if (uFirst) 1 else 0

        var uvOff = 0
        val verify = !uvChecked
        var badUv = 0
        for (cy in 0 until rows) {
            var s = cy * 2 * width
            var cx = 0
            var sampleN = 0
            while (cx < halfW) {
                val c = argb[s]
                s += 2
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                var u = ((U_R[r] + U_G[g] + U_B[b] + 128) shr 8) + 128
                var v = ((V_R[r] + V_G[g] + V_B[b] + 128) shr 8) + 128
                if (u < 0) u = 0 else if (u > 255) u = 255
                if (v < 0) v = 0 else if (v > 255) v = 255
                uvLine[cx * 2 + uSlot] = u.toByte()
                uvLine[cx * 2 + vSlot] = v.toByte()
                if (verify && cy == 0 && sampleN < 8 && cx % 100 == 0) {
                    CHECK_X[sampleN] = cx
                    CHECK_U[sampleN] = u
                    CHECK_V[sampleN] = v
                    sampleN++
                }
                cx++
            }
            if (uvOff + uvRowStride <= target.limit()) {
                target.position(uvOff)
                target.put(uvLine, 0, uvRowStride)
            } else {
                tailWrites++
                var k = 0
                while (k < halfW) {
                    val idx = uvOff + k * 2
                    if (idx < uBuffer.limit()) uBuffer.put(idx, uvLine[k * 2 + uSlot])
                    if (idx < vBuffer.limit()) vBuffer.put(idx, uvLine[k * 2 + vSlot])
                    k++
                }
            }
            if (verify && cy == 0) {
                for (i in 0 until sampleN) {
                    val k = CHECK_X[i] * 2
                    if (uBuffer.get(k) != CHECK_U[i].toByte() ||
                        vBuffer.get(k) != CHECK_V[i].toByte()
                    ) {
                        badUv++
                    }
                }
            }
            uvOff += uvRowStride
        }
        if (verify) {
            uvChecked = true
            Log.i(TAG, "色度自检：不一致 ${badUv}px（应为 0）")
        }
        if (!planeChecked) {
            planeChecked = true
            val lastY = height - 1
            val cx = 4
            val src = argb[lastY * width + cx]
            val wantY = ((Y_R[(src shr 16) and 0xFF] + Y_G[(src shr 8) and 0xFF] +
                Y_B[src and 0xFF] + 128) shr 8) + 16
            val gotY = yBuffer.get(lastY * yRowStride + cx).toInt() and 0xFF
            val lastCy = rows - 1
            val gotU = uBuffer.get(lastCy * uvRowStride + 4).toInt() and 0xFF
            val gotV = vBuffer.get(lastCy * uvRowStride + 4).toInt() and 0xFF
            Log.i(
                TAG,
                "平面 Y stride=$yRowStride limit=${yBuffer.limit()} | " +
                    "U stride=$uvRowStride limit=${uBuffer.limit()} | V limit=${vBuffer.limit()}",
            )
            Log.i(
                TAG,
                "末行 源=#${Integer.toHexString(src)} 应写Y=$wantY 读回Y=$gotY " +
                    "读回U=$gotU 读回V=$gotV（128=灰） 逐点兜底=${tailWrites}行",
            )
        }
    }

    private fun detectInterleave(uBuffer: ByteBuffer, vBuffer: ByteBuffer): Boolean {
        val probe = 0x5A.toByte()
        val uFirst = runCatching {
            uBuffer.put(1, probe)
            vBuffer.get(0) == probe
        }.getOrDefault(true)
        uvUFirst = uFirst
        Log.i(TAG, "色度交错顺序 ${if (uFirst) "UV（NV12）" else "VU（NV21）"}")
        return uFirst
    }

    private fun fillGeneric(yPlane: Image.Plane, uPlane: Image.Plane, vPlane: Image.Plane) {
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        var index = 0
        for (y in 0 until height) {
            val rowBase = y * yRowStride
            val uvRow = (y shr 1)
            for (x in 0 until width) {
                val color = argb[index++]
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF

                val luma = ((Y_R[r] + Y_G[g] + Y_B[b] + 128) shr 8) + 16
                yBuffer.put(rowBase + x * yPixelStride, luma.toByte())

                if ((y and 1) == 0 && (x and 1) == 0) {
                    val u = ((U_R[r] + U_G[g] + U_B[b] + 128) shr 8) + 128
                    val v = ((V_R[r] + V_G[g] + V_B[b] + 128) shr 8) + 128
                    val uIndex = uvRow * uRowStride + (x shr 1) * uPixelStride
                    val vIndex = uvRow * vRowStride + (x shr 1) * vPixelStride
                    uBuffer.put(uIndex, u.coerceIn(0, 255).toByte())
                    vBuffer.put(vIndex, v.coerceIn(0, 255).toByte())
                }
            }
        }
    }

    private fun toArray(buffer: ByteBuffer): ByteArray {
        val copy = buffer.duplicate()
        val out = ByteArray(copy.remaining())
        copy.get(out)
        return out
    }

    private fun toAnnexB(data: ByteArray): ByteArray {
        if (data.size < 5) return data
        if (isStartCode(data, 0)) return data
        val out = ByteArrayOutputStream(data.size + 16)
        var offset = 0
        while (offset + 4 <= data.size) {
            val length = ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
            if (length <= 0 || offset + 4 + length > data.size) return data
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(data, offset + 4, length)
            offset += 4 + length
        }
        return if (offset == data.size) out.toByteArray() else data
    }

    private fun isStartCode(data: ByteArray, offset: Int): Boolean =
        data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
            (data[offset + 2] == 1.toByte() ||
                (data.size > offset + 3 && data[offset + 2] == 0.toByte() && data[offset + 3] == 1.toByte()))

    private fun ByteArray.containsSps(): Boolean {
        var i = 0
        while (i + 4 < size) {
            if (isStartCode(this, i)) {
                val header = i + if (this[i + 2] == 1.toByte()) 3 else 4
                if (header < size && (this[header].toInt() and 0x1F) == 7) return true
            }
            i++
        }
        return false
    }
}
