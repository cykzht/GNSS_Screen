package top.g2022cyk.gnssscreen

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlin.math.roundToInt

/**
 * 连接型保护板的电量读取（单例）。
 *
 * ## 和小哈的分工
 *
 * 小哈把电量写在广播名里，[BatteryBle] 只扫不连；这几个板子必须连上去、发只读请求帧、
 * 从应答里把 SOC 抠出来。两条路的产出汇到同一个仓库（[BatteryBle.ingest]），
 * 所以界面、仪表、里程估算这些下游一行都不用改。
 *
 * ## 只读，而且是白名单式只读
 *
 * 每个品牌只允许发**几个固定帧**（轮询阶段的帧也是字面常量），没有任何
 * 「按参数拼命令」的入口。这几个板子的写指令能改保护参数、开关 MOS，
 * 拼错一个字就等于往电池上乱写，所以从结构上堵死。
 *
 * ## 协议来源
 *
 * 帧格式与字段偏移移植自 CarWithin 的 Swift 实现（`BMSReadOnlyProtocol` /
 * `BMSJBDJK` / `BMSYanYang` / `ANTBMSProtocol`），它本身移植自 maibms（MIT）。
 * 这里只保留「拿到 SOC」必需的那条路径：单体电压、温度、保护位全部不解 ——
 * 仪表上只显示一个百分比，多解一个字段就多一个出错的机会。
 *
 * 达锂不在那两个项目里，按 Daly 公开的 A5 协议实现，SOC 的缩放做成自适应
 * （见 [socFromDaly]：同一块板的不同固件用过 0.1% / 0.01% / 0.001% 三种刻度）。
 *
 * ## 没有实物验证
 *
 * 手里没有这几块板子，实现只经过「帧结构对齐 + 校验位置对齐」，**没有真机联调**。
 * 所以：所有解析失败只写日志、不抛异常；读不到就保持 `--`，绝不猜一个数字出来。
 * 换真机时先 `adb logcat -s BmsGatt`，来回两个方向都会打原始字节。
 */
object BmsGatt {

    private const val TAG = "BmsGatt"

    /** 两帧之间的最小间隔。板子处理慢，逼太紧容易丢帧。 */
    private const val REQUEST_GAP_MS = 1_500L

    /** 这么久没收到应答就复位协议状态机（换了页面/板子重启之后要重新握手）。 */
    private const val HARD_RESET_MS = 8_000L

    /** 轮询心跳。真正的发送节奏由 [REQUEST_GAP_MS] 控制。 */
    private const val TICK_MS = 400L

    /** 断线重连退避。 */
    private const val RETRY_MIN_MS = 2_000L
    private const val RETRY_MAX_MS = 30_000L

    private const val TRANSPORT_LE = 2 // BluetoothDevice.TRANSPORT_LE

    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    private val main = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var gatt: BluetoothGatt? = null
    private var brand: BatteryBrand = BatteryBrand.XIAOHA
    private var targetId: String? = null
    private var proto: Proto? = null
    private var writeChar: BluetoothGattCharacteristic? = null

    private var connected = false
    private var writeInFlight = false
    private var lastSendAt = 0L
    private var lastReplyAt = 0L
    private var retryDelay = RETRY_MIN_MS

    /** 给界面看的一句话状态。 */
    @Volatile
    private var status: String = ""

    /** 还剩几帧原始数据要打日志。连上之后打几行就够，别刷屏。 */
    private var dumpLeft = 8

    fun statusText(): String = status

    fun isLinked(): Boolean = connected

    /**
     * 绑定并连接。重复调用同一个目标等于「确保在连」。
     *
     * 小哈不走这里（[BatteryBrand.needsGatt] 为 false），调用会被直接忽略。
     */
    fun bind(context: Context, id: String, brand: BatteryBrand) {
        if (!brand.needsGatt) return
        appContext = context.applicationContext
        if (connected && targetId == id && this.brand == brand) return
        disconnectQuietly()
        this.brand = brand
        targetId = id
        proto = Proto(brand)
        retryDelay = RETRY_MIN_MS
        dumpLeft = 8
        open()
    }

    fun unbind() {
        targetId = null
        proto = null
        disconnectQuietly()
        status = ""
    }

    /** App 启动 / 换绑定之后按已保存的配置恢复连接。 */
    fun restore(context: Context) {
        val id = Prefs.batterySerial() ?: return
        val b = Prefs.batteryBrand()
        if (!b.needsGatt) {
            unbind()
            return
        }
        bind(context, id, b)
    }

    // ------------------------------------------------------------------ 连接

    @SuppressLint("MissingPermission")
    private fun open() {
        val ctx = appContext ?: return
        val id = targetId ?: return
        if (!hasPermission(ctx)) {
            status = "需要蓝牙权限"
            return
        }
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            status = "蓝牙已关闭"
            return
        }
        val device = runCatching { adapter.getRemoteDevice(id) }.getOrNull()
        if (device == null) {
            status = "设备地址无效"
            return
        }
        status = "正在连接${brand.short}…"
        connected = false
        gatt = runCatching { device.connectGatt(ctx, false, callback, TRANSPORT_LE) }.getOrNull()
        if (gatt == null) {
            status = "建立连接失败"
            scheduleRetry()
        }
    }

    private fun hasPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private val callback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g !== gatt) {
                    runCatching { g.close() }
                    return@post
                }
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    retryDelay = RETRY_MIN_MS
                    this@BmsGatt.status = "已连接，正在识别服务…"
                    runCatching { g.discoverServices() }
                } else {
                    connected = false
                    writeInFlight = false
                    this@BmsGatt.status =
                        if (newState == BluetoothProfile.STATE_DISCONNECTED) "已断开，稍后重连" else "连接失败（$status）"
                    runCatching { g.close() }
                    gatt = null
                    scheduleRetry()
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g !== gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    this@BmsGatt.status = "读取服务失败（$status）"
                    runCatching { g.disconnect() }
                    return@post
                }
                val picked = pickChannel(g)
                if (picked == null) {
                    this@BmsGatt.status = "${brand.short}没有找到可用的数据通道"
                    runCatching { g.disconnect() }
                    return@post
                }
                val (channel, notifyChar, writeCharacteristic) = picked
                writeChar = writeCharacteristic
                enableNotify(g, notifyChar)
                connected = true
                this@BmsGatt.status = "已连接${brand.short}"
                proto?.reset()
                lastReplyAt = SystemClock.elapsedRealtime()
                lastSendAt = 0L
                Log.i(TAG, "通道就绪：service=${channel.service} notify=${channel.notify}")
                main.removeCallbacks(pollTask)
                main.postDelayed(pollTask, 300L)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleNotify(value)
        }

        @Deprecated("API < 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: return
            handleNotify(value)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            main.post { writeInFlight = false }
        }
    }

    private fun pickChannel(
        g: BluetoothGatt,
    ): Triple<BatteryBrand.Channel, BluetoothGattCharacteristic, BluetoothGattCharacteristic>? {
        for (channel in brand.channels()) {
            val service = g.getService(channel.service) ?: continue
            val notify = service.getCharacteristic(channel.notify) ?: continue
            val write = service.getCharacteristic(channel.write) ?: continue
            return Triple(channel, notify, write)
        }
        return null
    }

    /** 订阅通知。个别板子的通知特征值不需要写 CCCD，失败不算致命。 */
    @SuppressLint("MissingPermission")
    private fun enableNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        val subscribed = runCatching { g.setCharacteristicNotification(ch, true) }.getOrDefault(false)
        val descriptor = ch.getDescriptor(CCCD)
        if (descriptor == null) {
            if (!subscribed) Log.w(TAG, "${brand.short} 没有 CCCD，也没订阅成功")
            return
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(descriptor)
            }
        }.onFailure { Log.w(TAG, "写 CCCD 失败", it) }
    }

    private fun scheduleRetry() {
        if (targetId == null) return
        val delay = retryDelay
        retryDelay = (retryDelay * 2).coerceAtMost(RETRY_MAX_MS)
        main.removeCallbacks(reconnectTask)
        main.postDelayed(reconnectTask, delay)
    }

    private val reconnectTask = Runnable {
        if (targetId != null && !connected) {
            Log.i(TAG, "重连 ${brand.short} $targetId")
            open()
        }
    }

    // ------------------------------------------------------------------ 轮询

    private val pollTask = object : Runnable {
        override fun run() {
            if (!connected) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastReplyAt > HARD_RESET_MS) {
                Log.w(TAG, "${brand.short} 长时间无应答，复位协议状态机")
                proto?.reset()
                lastReplyAt = now
            }
            if (!writeInFlight && now - lastSendAt >= REQUEST_GAP_MS) {
                proto?.nextRequest()?.let { write(it) }
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    @SuppressLint("MissingPermission")
    private fun write(bytes: ByteArray) {
        val g = gatt ?: return
        val ch = writeChar ?: return
        writeInFlight = true
        lastSendAt = SystemClock.elapsedRealtime()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            } else {
                @Suppress("DEPRECATION")
                ch.value = bytes
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
            Log.d(TAG, "→ ${bytes.joinToString(" ") { "%02X".format(it) }}")
        } catch (e: RuntimeException) {
            writeInFlight = false
            Log.w(TAG, "写入失败", e)
        }
    }

    private fun handleNotify(value: ByteArray) {
        lastReplyAt = SystemClock.elapsedRealtime()
        writeInFlight = false
        if (dumpLeft > 0) {
            dumpLeft--
            Log.i(TAG, "← ${value.joinToString(" ") { "%02X".format(it) }}（${value.size} 字节）")
        }
        val soc = proto?.feed(value) ?: return
        if (soc < 0) return
        val id = targetId ?: return
        Log.i(TAG, "${brand.short} SOC=$soc%（$id）")
        BatteryBle.ingest(id, soc)
        status = "已连接${brand.short} · $soc%"
    }

    private fun disconnectQuietly() {
        main.removeCallbacks(pollTask)
        main.removeCallbacks(reconnectTask)
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
        connected = false
        writeInFlight = false
    }

    // ------------------------------------------------------------------ 协议

    /**
     * 每个品牌一个小状态机：给出下一帧要发的字节、把收到的通知解成 SOC。
     *
     * 返回 -1 表示「这一帧有效，但没有电量」（比如极空 JK04 那种只报单体电压的板子），
     * 返回 null 表示「还不够一帧 / 校验没过」，两种都不该覆盖界面上的读数。
     */
    private class Proto(private val brand: BatteryBrand) {

        private val buf = ArrayList<Byte>(512)

        /** 极空主版本号：< 11 的老固件整块偏移往前挪 32 字节。 */
        private var jkVersion: Int? = null

        /** 彦阳：0 探板型 / 1 基础块 / 2 汇总块 / 3 判死（老 A 代或不认）。 */
        private var yyStage = 0
        private var yyIsB = false

        fun reset() {
            buf.clear()
            yyIsB = false
            yyStage = 0
            jkVersion = null
        }

        fun nextRequest(): ByteArray? = when (brand) {
            BatteryBrand.XIAOHA -> null
            BatteryBrand.JBD -> JBD_REQUEST
            BatteryBrand.JK -> jkRequest(if (jkVersion == null) 0x97 else 0x96)
            BatteryBrand.ANT -> ANT_REQUEST
            BatteryBrand.DALY -> DALY_REQUEST
            BatteryBrand.YY -> yyRequest()
        }

        fun feed(data: ByteArray): Int? {
            for (b in data) {
                if (buf.size >= 4096) buf.removeAt(0)
                buf.add(b)
            }
            var soc: Int? = null
            // 一包通知里可能连着好几帧，把能解的都解掉
            var guard = 0
            while (guard++ < 32) {
                val one = when (brand) {
                    BatteryBrand.JBD -> drainJbd()
                    BatteryBrand.JK -> drainJk()
                    BatteryBrand.ANT -> drainAnt()
                    BatteryBrand.DALY -> drainDaly()
                    BatteryBrand.YY -> drainYy()
                    BatteryBrand.XIAOHA -> null
                } ?: break
                if (one >= 0) soc = one
            }
            return soc
        }

        // ---------- 字节小工具 ----------

        private fun u8(i: Int) = buf[i].toInt() and 0xFF
        private fun le16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        private fun be16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        private fun le32(i: Int) =
            u8(i) or (u8(i + 1) shl 8) or (u8(i + 2) shl 16) or (u8(i + 3) shl 24)

        private fun floatAt(i: Int) = Float.fromBits(le32(i))
        private fun drop(n: Int) = repeat(n.coerceAtMost(buf.size)) { buf.removeAt(0) }

        /** 丢掉一个字节重新找帧头：板子重启或 BLE 掉一个字节后，靠逐字节滑动自救。 */
        private fun resync() = drop(1)

        private fun text(i: Int, count: Int): String {
            val sb = StringBuilder()
            for (k in i until minOf(buf.size, i + count)) {
                val c = u8(k)
                if (c == 0) break
                if (c in 32..126) sb.append(c.toChar())
            }
            return sb.toString().trim()
        }

        // ---------- 嘉佰达 / 小象（JBD，DD 协议）----------

        /**
         * 应答 `DD 03 00 <len> <data…> <sumHi> <sumLo> 77`：
         * 校验是从第 2 字节到数据末尾的字节和，用 16 位补码存在倒数第 3、2 字节。
         * 数据区 offset 19 是 SOC（0x03 帧的固定布局，厂家文档公开）。
         */
        private fun drainJbd(): Int? {
            if (buf.isEmpty()) return null
            val head = u8(0)
            if (head != 0xDD && head != 0xFF) {
                resync(); return null
            }
            if (buf.size < 4) return null
            if (head == 0xFF) {
                // 0xFFAA 是登录交互。本应用不登录：整套丢掉，宁可读不到也不去试密码
                if (u8(1) != 0xAA) { resync(); return null }
                val len = u8(3)
                if (buf.size < len + 5) return null
                drop(len + 5)
                return null
            }
            val command = u8(1)
            if (command !in 3..5 && command != 0x80 && command != 0x83) {
                resync(); return null
            }
            val len = u8(3)
            if (len > 64) { resync(); return null }
            val total = len + 7
            if (buf.size < total) return null
            var sum = 0
            for (i in 2 until 4 + len) sum = (sum + u8(i)) and 0xFFFF
            if (be16(total - 3) != ((0 - sum) and 0xFFFF)) {
                Log.w(TAG, "JBD 校验失败")
                resync(); return null
            }
            val statusByte = u8(2)
            // SOC 在数据区第 19 字节 → 帧内第 23 字节（4 字节帧头之后）
            val soc = if (command == 3 && statusByte == 0 && len >= 23) u8(23) else -1
            drop(total)
            return if (soc in 0..100) soc else -1
        }

        // ---------- 极空（JK，AA55 协议）----------

        /** `AA 55 90 EB <cmd> + 14×00 + 和校验`，固定 20 字节。 */
        private fun jkRequest(command: Int): ByteArray {
            val bytes = ByteArray(20)
            bytes[0] = 0xAA.toByte(); bytes[1] = 0x55
            bytes[2] = 0x90.toByte(); bytes[3] = 0xEB.toByte()
            bytes[4] = command.toByte()
            var sum = 0
            for (i in 0 until 19) sum = (sum + (bytes[i].toInt() and 0xFF)) and 0xFF
            bytes[19] = sum.toByte()
            return bytes
        }

        /**
         * 应答固定 300 字节，`55 AA EB 90` 开头，最后一字节是前面 299 字节的和。
         *
         * - 第 4 字节 = 3：设备信息（0x97 应答），从软件版本里取主版本号；
         * - 第 4 字节 = 2：实时数据（0x96 应答），SOC 在 173（老固件 −32）。
         *
         * JK04 是浮点布局，只报单体电压，没有 SOC —— 明说出来，不硬取一个字节充数。
         */
        private fun drainJk(): Int? {
            if (buf.size < 4) return null
            val isResponse = u8(0) == 0x55 && u8(1) == 0xAA && u8(2) == 0xEB && u8(3) == 0x90
            val isEcho = u8(0) == 0xAA && u8(1) == 0x55 && u8(2) == 0x90 && u8(3) == 0xEB
            if (!isResponse && !isEcho) {
                resync(); return null
            }
            val size = if (isResponse) 300 else 20
            if (buf.size < size) return null
            var sum = 0
            for (i in 0 until size - 1) sum = (sum + u8(i)) and 0xFF
            if (sum != u8(size - 1)) {
                Log.w(TAG, "JK 校验失败")
                resync(); return null
            }
            if (isEcho) {
                drop(size)
                return -1
            }
            val frameType = u8(4)
            var soc = -1
            when (frameType) {
                3 -> {
                    val model = text(6, 16)
                    val software = text(30, 8)
                    val major = software.trimStart('V', 'v').substringBefore('.').toIntOrNull()
                    if (model.uppercase().startsWith("JK") && major != null && major in 1..99) {
                        jkVersion = major
                        Log.i(TAG, "JK 设备：$model 软件 $software（主版本 $major）")
                    }
                }
                2 -> {
                    val major = jkVersion
                    if (major != null) {
                        val offset = if (major < 11) -32 else 0
                        // 布局判定：JK04 用 float 存单体电压（0.5~6V），JK02 用 mV 整数
                        val floats = FloatArray(24) { floatAt(6 + it * 4) }
                        val floatCount = floats.count { it >= 0.5f && it <= 6f }
                        val floatClean = floats.all { it == 0f || (it >= 0.5f && it <= 6f) }
                        val jk04 = floatCount >= 2 && floatClean
                        val socAt = 173 + offset
                        if (!jk04 && socAt in 0 until size - 1) {
                            soc = u8(socAt)
                        } else if (jk04) {
                            Log.i(TAG, "识别为 JK04 布局：只报单体电压，没有电量")
                        }
                    }
                }
            }
            drop(size)
            return if (soc in 0..100) soc else -1
        }

        // ---------- 蚂蚁（ANT，7EA1 协议）----------

        /**
         * 应答 `7E A1|C1 11 00 00 <len> <payload> <crcLo> <crcHi>`，
         * CRC16/MODBUS 覆盖从第 1 字节到 payload 末尾。
         *
         * payload 里第 2、3 字节是温度数和串数，核心块 = 28 + 2×串数 + 2×温度数，
         * SOC 在核心块 + 8（16 位小端）。
         */
        private fun drainAnt(): Int? {
            if (buf.size < 6) return null
            if (u8(0) != 0x7E || (u8(1) != 0xA1 && u8(1) != 0xC1) ||
                u8(2) != 0x11 || u8(3) != 0 || u8(4) != 0
            ) {
                resync(); return null
            }
            val len = u8(5)
            val body = 8 + len
            if (buf.size < body) return null
            var crc = 0xFFFF
            for (i in 1 until 6 + len) {
                crc = crc xor u8(i)
                repeat(8) { crc = if (crc and 1 == 0) crc shr 1 else (crc shr 1) xor 0xA001 }
            }
            if ((crc and 0xFF) != u8(body - 2) || ((crc shr 8) and 0xFF) != u8(body - 1)) {
                Log.w(TAG, "蚂蚁 CRC 校验失败")
                resync(); return null
            }
            val tempCount = u8(8)
            val cellCount = u8(9)
            val core = 28 + 2 * cellCount + 2 * tempCount
            var soc = -1
            if (cellCount in 1..64 && tempCount <= 16 && len >= core + 10) {
                soc = le16(6 + core + 8)
            }
            drop(body)
            return if (soc in 0..100) soc else -1
        }

        // ---------- 达锂 / 百衡（Daly，A5 协议）----------

        /**
         * 应答 `A5 01 90 08 | 总压 | 电流 | SOC | … | 校验`，校验是前 12 字节和的低 8 位。
         * 总压单位 0.1V；电流带 30000 偏置（这里不用）；SOC 的刻度见 [socFromDaly]。
         */
        private fun drainDaly(): Int? {
            if (buf.size < 13) return null
            if (u8(0) != 0xA5 || u8(1) != 0x01 || u8(2) != 0x90 || u8(3) != 0x08) {
                resync(); return null
            }
            var sum = 0
            for (i in 0 until 12) sum = (sum + u8(i)) and 0xFF
            if (sum != u8(12)) {
                Log.w(TAG, "达锂校验失败")
                resync(); return null
            }
            val voltage = be16(4) / 10.0
            val raw = be16(8)
            drop(13)
            // 帧错位时总压会明显离谱，先挡一道再解释 SOC
            if (voltage < 5.0 || voltage > 120.0) return -1
            return socFromDaly(raw)
        }

        // ---------- 彦阳（YYBMS，Modbus FC03）----------

        /**
         * 三步走：
         * 1. cmd 63 探板型 —— 应答里 LE32 等于 `0x4D444253` 才是 B 代；
         * 2. cmd 1 读基础块（79 寄存器，158 字节）；
         * 3. cmd 80 读汇总块（80 寄存器，160 字节），SOC 在数据区第 80 字节。
         *
         * 老 A 代直接标死不再读：它的 SOC 字段在参考实现里都被标成"未确认"，
         * 这种时候显示 `--` 比显示一个可能错的值体面。
         */
        private fun yyRequest(): ByteArray? = when (yyStage) {
            0 -> yyFrame(63, 4)
            1 -> yyFrame(1, 79)
            2 -> yyFrame(80, 80)
            else -> null    // 判死之后不再发，等用户换板子或手动重连
        }

        /** `addr 03 cmdHi cmdLo cntHi cntLo crcLo crcHi`，CRC16/MODBUS 小端附在末尾。 */
        private fun yyFrame(command: Int, count: Int): ByteArray {
            val body = byteArrayOf(
                0x01, 0x03, (command shr 8).toByte(), command.toByte(),
                (count shr 8).toByte(), count.toByte()
            )
            return body + modbusCrc(body)
        }

        private fun drainYy(): Int? {
            if (buf.size < 3) return null
            val address = u8(0)
            if (address !in 1..247) {
                resync(); return null
            }
            val func = u8(1)
            if (func != 0x03 && func != 0x83) {
                resync(); return null
            }
            if (func == 0x83) {
                // 异常应答：addr 83 code crcLo crcHi
                if (buf.size < 5) return null
                drop(5)
                return -1
            }
            val count = u8(2)
            if (count % 2 != 0 || count > 200) {
                resync(); return null
            }
            val total = count + 5
            if (buf.size < total) return null
            var crc = 0xFFFF
            for (i in 0 until total - 2) {
                crc = crc xor u8(i)
                repeat(8) { crc = if (crc and 1 == 0) crc shr 1 else (crc shr 1) xor 0xA001 }
            }
            if ((crc and 0xFF) != u8(total - 2) || ((crc shr 8) and 0xFF) != u8(total - 1)) {
                Log.w(TAG, "彦阳 CRC 校验失败")
                resync(); return null
            }
            var soc = -1
            when (yyStage) {
                0 -> if (count == 8) {
                    yyIsB = le32(3) == 0x4D444253
                    yyStage = if (yyIsB) 1 else 3
                    Log.i(TAG, if (yyIsB) "彦阳：B 代布局" else "彦阳：旧 A 代，不读电量")
                }
                1 -> when (count) {
                    158 -> yyStage = 2
                    94 -> yyStage = 3   // 老 A 的基础块长度
                }
                2 -> if (count == 160) soc = u8(3 + 80)
            }
            drop(total)
            return if (soc in 0..100) soc else -1
        }
    }

    // ------------------------------------------------------------------ 请求帧常量

    /** 嘉佰达 0x03 基础信息：`cmd=03 len=00 0xFF 补码 77`。 */
    private val JBD_REQUEST = byteArrayOf(
        0xDD.toByte(), 0xA5.toByte(), 0x03, 0x00, 0xFF.toByte(), 0xFD.toByte(), 0x77
    )

    /** 蚂蚁实时帧请求，固定 10 字节（含厂家算好的 CRC）。 */
    private val ANT_REQUEST = byteArrayOf(
        0x7E, 0xA1.toByte(), 0x01, 0x00, 0x00, 0xF5.toByte(), 0x58, 0x62,
        0xAA.toByte(), 0x55
    )

    /** 达锂 0x90（总压/电流/SOC）。 */
    private val DALY_REQUEST = run {
        val bytes = ByteArray(13)
        bytes[0] = 0xA5.toByte(); bytes[1] = 0x40
        bytes[2] = 0x90.toByte(); bytes[3] = 0x08
        var sum = 0
        for (i in 0 until 12) sum = (sum + (bytes[i].toInt() and 0xFF)) and 0xFF
        bytes[12] = sum.toByte()
        bytes
    }

    // ------------------------------------------------------------------ 工具

    private fun modbusCrc(bytes: ByteArray): ByteArray {
        var crc = 0xFFFF
        for (b in bytes) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 == 0) crc shr 1 else (crc shr 1) xor 0xA001 }
        }
        return byteArrayOf((crc and 0xFF).toByte(), ((crc shr 8) and 0xFF).toByte())
    }

    /**
     * 达锂 SOC 的刻度自适应。
     *
     * 同一块板的不同固件用过三种刻度：0.1%（满电 1000）、0.01%（10000）、0.001%（100000）。
     * 厂家文档写的是 0.1%，但真有固件发 30000 表示 30%。按数量级倒推，
     * 反正是只读显示，宁可慢一拍也不要为了一个理论上的正确值去分裂出三套配置。
     */
    private fun socFromDaly(raw: Int): Int? {
        val pct = when {
            raw in 0..1000 -> raw / 10.0
            raw in 1001..10000 -> raw / 100.0
            raw in 10001..100000 -> raw / 1000.0
            else -> return null
        }
        val value = pct.roundToInt()
        return if (value in 0..100) value else null
    }
}
