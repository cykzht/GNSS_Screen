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

/**
 * H.264 硬编码。
 *
 * 输入用 Bitmap（仪表画面就是一张一张画出来的），所以走 ByteBuffer 模式而不是 Surface：
 * 每帧把 ARGB 转成编码器的 YUV 平面，交给 MediaCodec。这样不需要 EGL/OpenGL，
 * 对 848×480 这种小尺寸来说 CPU 转换的开销完全可接受。
 *
 * 输出统一成 Annex-B（`00 00 00 01` 起始码）：九号仪表只认这种裸流，它没有容器层帮你解
 * 长度前缀，也没有 SDP 去做参数集协商，所以关键帧必须自带 SPS/PPS。
 */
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

        /** 等输入缓冲的上限。编码器真的忙时，宁可这一拍不画，也别把队列堆起来。 */
        private const val TIMEOUT_US = 10_000L

        /**
         * 取编码结果的等待上限。
         *
         * 原来给 0（不等）：刚 queueInputBuffer 完硬件编码器必然还在算，这一帧只能等下一拍才被
         * 取出来发送 —— 白搭一整拍（15 fps 下 67 ms）。给 8 ms 基本能在这拍内拿到；拿不到时的
         * 行为和原来完全一样（TRY_AGAIN_LATER 直接返回），只是多阻塞 8 ms。
         * 输入 10 ms + 这里 8 ms = 18 ms，只占一拍的三分之一，余量足够。
         */
        private const val DRAIN_TIMEOUT_US = 8_000L

        /** 0 = 实时。不少 SoC 不声明就按省电档跑编码器，单帧耗时随机拉长 → fps 锯齿。 */
        private const val PRIORITY_REALTIME = 0

        /**
         * RGB→YUV 的三张系数表（每个通道各一张，256 项）。
         *
         * 内层循环里每像素原本要做 3 次乘法（亮度）再每 2×2 做 6 次（色度），407k 像素实测
         * 要 23 ms —— 比硬件编码本身还贵五倍。查表把乘法换成一次取数，代价是 9 KB 常驻。
         */
        /**
         * 调试用：非空时把这个码流按 Annex-B 追加写入该文件。
         *
         * 只给桌面验证「RGB→YUV 写进去的字节到底对不对」用：拿到的裸流用 ffmpeg 解一张图，
         * 偏色 / 行错位一眼就能看出来。默认 null，正式路径上不会有一次文件 IO。
         */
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

    /**
     * 分段耗时累计（纳秒），由投屏线程每秒回读一次后清零。
     *
     * 投屏流水线是单线程串行的：渲染 → 取像素 → 转 YUV → 编码 → 发送，全挤在一拍（66 ms）里。
     * 只看到"一帧 50 ms"是没用的，得知道哪一段吃的，所以这里拆成三段各自累加。
     *
     * [pixelsNsAcc] 只是 `getPixels` 那次全画面拷贝，[yuvNsAcc] 是后面的逐像素换算 ——
     * 两者混在一起的话，就没法判断该先动拷贝还是先动算法。
     */
    var pixelsNsAcc = 0L
    var yuvNsAcc = 0L

    /** 整行写 Y / UV 用的中转缓冲。只在第一次用到时按实际 stride 分配一次。 */
    private var yRow = ByteArray(0)
    private var uvRow = ByteArray(0)

    /** 色度交错是 U 在前（NV12）还是 V 在前（NV21）。null = 还没探过。 */
    private var uvUFirst: Boolean? = null

    /** 首帧色度自检只做一次。 */
    private var uvChecked = false

    /** 首帧平面布局 / 末行回读只打一次。 */
    private var planeChecked = false

    /**
     * 因"平面 limit 比整行字节数少一个"而退化成逐点写的行数。
     *
     * 正常情况每帧只有最后一行色度会走这条路（= 帧数），所以它不是异常计数，
     * 而是"这段兜底逻辑确实在生效"的证据。
     */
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
            // 声明实时档：编码器默认可能按省电档跑，单帧耗时忽长忽短，画面一顿一顿。
            // 这两个 key 只是提示，个别编码器不认，失败也不该影响出图，所以单独兜一层。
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
        // 少数编码器不认 Flexible，退回到默认颜色格式再试一次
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

    /** 喂一帧。返回是否成功送进编码器（编码器忙时丢帧比堆积更好）。 */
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
                // 编码器只接受 Surface 输入，或者不支持 Flexible YUV：明确报错，别把空帧喂进去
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
        // 编码器按 format 里的 stride 自己算，这里给一个足够大的值即可
        return width * height * 3 / 2
    }

    private fun drain() {
        val c = codec ?: return
        // 只有第一次值得等：等不到说明这一拍还没出结果，早退；等到了就把后面排队的一并掏空，
        // 之后一律用 0 超时，绝不因为积压了几帧就把这一拍拖长。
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

    /** 只在 [dumpTo] 非空时才落盘（见该字段注释）。 */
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
        // 码率变了，下一帧的量化参数跟着变，旧的关键帧已经不能当干净的参考帧用
        requestKeyFrame()
    }

    fun release() {
        started = false
        val c = codec ?: return
        codec = null
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    // ---------- 像素转换 ----------

    /**
     * ARGB -> 编码器的 YUV 平面。
     *
     * 用 [Image] 而不是固定 NV12：不同编码器的 plane 数量和步长不一样，交给系统描述最省事。
     * 半平面（pixelStride=2）时 U/V 两个 plane 指向同一块内存，按各自 plane 的 index 写就行。
     */
    private fun fillYuv(bitmap: Bitmap, image: Image) {
        val tPixels = System.nanoTime()
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        pixelsNsAcc += System.nanoTime() - tPixels

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val tYuv = System.nanoTime()
        // 真实机型（Qualcomm / MTK 的 YUV420Flexible）都是 NV12/NV21：Y 平面 pixelStride=1、
        // 色度两个 plane 交错在同一块内存里（pixelStride=2）。走整行写法，一批写完一行；
        // 别的排布（平面式 YUV420P、带 padding 的怪布局）退回逐点绝对索引，功能不受影响。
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

    /**
     * 半平面（NV12/NV21）快速路径：查表算色差 + 整行写。
     *
     * 相比原来逐点 `put(index, byte)`：亮度每行只调一次 `put(byte[])`，色度也是每行一次
     * （U/V 交错在同一块内存里，拼成一行一起写）。407k 次绝对索引写 + 611k 次乘法变成
     * 480 + 240 次批量写 + 查表加法。
     *
     * 顺序（UV 还是 VU）靠一次探针判断，见 [uvUFirst]。
     */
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
            // 缓冲够才整行写。写不下的那一行改用逐点绝对索引 —— 编码器给平面的 limit
            // 可能比"整行字节数"少一个（见下面色度那段），整行写会越界，绝不能强写。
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

        // NV12 是 U 在前（物理上 u,v,u,v），NV21 是 V 在前。两个 plane 各自的第 k 个样本
        // 在物理上是相邻的两个字节，差别只在谁在前 —— 把 UV 拼行时顺序必须对，否则整片偏色。
        val uFirst = uvUFirst ?: detectInterleave(uBuffer, vBuffer)
        val target = if (uFirst) uBuffer else vBuffer
        val uSlot = if (uFirst) 0 else 1
        val vSlot = if (uFirst) 1 else 0

        var uvOff = 0
        val verify = !uvChecked
        var badUv = 0
        for (cy in 0 until rows) {
            // 色度取每个 2×2 块的左上角像素，和原来逐点版本的取法一致（不是取平均）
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
                // 首帧留几个样本，写完本行后回读核对"交错顺序 / 槽位"到底对不对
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
                // 最后一行整行写不下。原因是编码器把 U 平面的 limit 设成
                // `stride*rows - 1`（实测 848×240-1 = 203519）：交错拼起来的一整行有
                // 848 字节，最后那个字节物理上属于 V 平面第 (row*848+846) 位，
                // 已经越过 U 平面的 limit 了。v1.33 逐点写时每个平面各写各的（最大索引
                // 203518），碰不到这条边；改成整行写之后会被 check 拦下整行跳过，
                // 那一行色度留在 0 —— Y=16、U=V=0 解出来正好是一条亮绿边。
                // 这里退回逐点写：每平面第 k 个样本都在自己平面偏移 2k 处（见 detectInterleave）。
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
                // U/V 各自第 k 个样本就在自己 plane 的 2k 处 —— 回读能验证顺序，是最直接的证据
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
            // 末行到底是被写掉了、还是源图本身就是绿的：这两条一打就能分清，
            // 不用再靠"底部有绿线"这种间接现象猜。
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

    /**
     * 判断半平面的交错顺序：往 U 平面的第 1 个字节写一个哨兵，看 V 平面的第 0 个字节是不是它。
     *
     * 能这么做的前提就是 `pixelStride == 2`：这时两个 plane 必然指向同一块内存，只是错开一格。
     * 写坏的这两个字节紧接着就被整帧覆盖掉，没有副作用。判完缓存住，不再重复。
     */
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

    /** 通用路径：任意 plane 排布，逐点绝对索引写。慢，但只在非半平面机型上跑。 */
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

    // ---------- 字节流处理 ----------

    private fun toArray(buffer: ByteBuffer): ByteArray {
        val copy = buffer.duplicate()
        val out = ByteArray(copy.remaining())
        copy.get(out)
        return out
    }

    /**
     * 有的编码器输出 4 字节长度前缀（AVC），有的直接给 Annex-B。仪表只吃 Annex-B，
     * 这里统一转一次；已经是起始码开头的原样返回。
     */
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
