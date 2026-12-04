package top.g2022cyk.gnssscreen

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * GPS 多普勒速度 + 50 Hz 惯导的融合器（Smith Predictor + ZUPT 的精简版）。
 *
 * ## 为什么要它
 *
 * GNSS 测出来的速度本身很准（多普勒频移，稳态误差通常不到 0.5 km/h），
 * 但**拿到它的时候已经晚了**：定位解算、系统调度、1 Hz 采样叠加起来，
 * 从车真正到这个速度，到回调里读到它，通常过了 1 到 1.5 秒。
 *
 * 反映到表盘上就是两个很刺眼的毛病：
 *  - 拧油门，人已经到速了，读数还在后面慢慢爬；
 *  - 松油门站定，读数还要往回掉一两秒才归零。
 *
 * ## 怎么解决
 *
 * 经典的 Smith Predictor：既然知道延迟是 τ，那就在等待新 GPS 的这段时间里，
 * 用惯导把 `[现在-τ, 现在]` 的速度增量积分出来，补到 GPS 读数上：
 *
 * ```
 * 目标速度 ≈ GPS(τ 秒前的速度) + ∫加速度 dt    // 积分区间 = [t-τ, t]
 * ```
 *
 * 这样读数就跟得上手的动作了，代价是引入了加速度积分的漂移。
 *
 * ## 两道闸
 *
 *  - **ZUPT（零速修正）**：车身持续静止时直接把速度泄放到 0。不这么做的话，
 *    零偏 + 路面震动积分出来的假速度会让表盘在停车时"自己爬"。
 *  - **转弯门控**：压弯时侧向加速度会被投影进纵向。用陀螺仪角速度把
 *    这些样本的权重压下去，避免过弯时读数虚高。
 *
 * 惯导不可用时自动退化成纯 GPS + 显示层平滑，接口不变。
 */
class SpeedFusionEngine {

    // ---- 对外状态 ----------------------------------------------------------

    /** 融合后的速度，km/h。 */
    var speedKmh = 0.0
        private set

    /** 纵向加速度，单位 g。以后要做 G 值显示直接取它。 */
    var forwardG = 0.0
        private set

    /** 是否正处在静止锁零状态（ZUPT 生效中）。 */
    var zuptLocked = false
        private set

    /** 最近一次 GPS 原始速度，km/h；还没有有效定位时是 -1。 */
    var rawGpsKmh = -1.0
        private set

    /** 惯导是否已经就绪。false 表示走纯 GPS 分支。 */
    val imuReady: Boolean get() = lastImuT > 0.0

    /**
     * 惯导被自检判死。true 之后这个行程里不再参与补延迟。
     *
     * 判死条件见 [checkImuHealth]：惯导积分出来的速度增量比 GPS 实测的大 3 倍以上，
     * 说明这台机器给的线性加速度噪声太大或方向不可信，硬用只会让读数乱飞。
     */
    var imuRejected = false
        private set

    /** 惯导最近 0.5 s 内有没有送数据。false = 被系统掐了（锁屏省电、后台限流）。 */
    val imuFresh: Boolean
        get() = lastImuT > 0.0 && lastGpsT > 0.0 && lastImuT >= lastGpsT - IMU_STALE_SEC

    // ---- 可调参数 ----------------------------------------------------------

    /**
     * GPS 解算链路的固有延迟，秒。
     *
     * 这个数取决于 GNSS 芯片解算耗时，**各机型不一样**，不能照抄别人的标定值：
     *  - NinebotDash 那台车机标出来是 1.4 s（老芯片 + 系统调度重）；
     *  - 手机上实测 `fixAge` 常年在 20~30 ms，说明回调不慢，剩下的全是芯片解算，
     *    量级在 0.3~0.6 s。
     *
     * 所以默认取 **0.6**。宁可补不够（只是慢半拍，和老版本观感一致），
     * 也不能补过头——过头的表现是刹车时读数先冲低再弹回来，看着比慢更像故障。
     *
     * 调大了：刹车时数字先掉到 0 再弹回；调小了：还是慢半拍。
     */
    var gpsInternalLagSeconds = 0.6

    /**
     * 总开关。默认**关**，由用户在「更多 → 测速」里打开。
     *
     * 放在这里而不是只放 Prefs，是因为本类不依赖 Android，单测/回放脚本里
     * 可以直接 new 出来喂数据；App 侧每条定位会用 `Prefs.fusionOn()` 覆盖它。
     */
    var fusionEnabled = false

    // ---- GNSS 侧状态 -------------------------------------------------------

    private var v = 0.0                 // 融合速度，m/s（标量，不区分方向）
    private var pendingCorr = 0.0       // 还没消化完的修正量，m/s
    private var lastGpsT = 0.0
    private var lastGpsSpeed = 0.0      // m/s
    private var prevGpsSpeed = 0.0      // m/s
    private var hasGps = false

    // ---- 惯导侧状态 -------------------------------------------------------

    /** 设备系里的重力单位向量，用来把加速度拆成"水平 + 垂直"。 */
    private var gx = 0.0
    private var gy = 0.0
    private var gz = 0.0
    private var hasGravity = false

    /**
     * 设备系里"车头方向"的单位向量，且已经投影到水平面上。
     *
     * 车机是固定在车上的，所以车头方向在**设备坐标系里是常量**，
     * 只要安装方式不变就不用重算。第一次明显加速时标定出来。
     */
    private var fwdX = 0.0
    private var fwdY = 0.0
    private var fwdZ = 0.0
    private var fwdKnown = false

    private var lastImuT = 0.0
    private var filtAx = 0.0           // 低通后的水平加速度（设备系）
    private var filtAy = 0.0
    private var filtAz = 0.0
    private var biasX = 0.0            // 静止时学出来的零偏
    private var biasY = 0.0
    private var biasZ = 0.0
    private var lastFwdAccel = 0.0

    private var lowMotionSince: Double? = null
    private var calmSince: Double? = null

    /** 标定反了的自愈计数。 */
    private var oppositeStreak = 0
    private var oppositeCheckedAt = 0.0

    // ---- 惯导健康自检 -----------------------------------------------------

    /** 累计的 GPS 增量 / 惯导增量，单位 m/s。每攒够 8 个周期比一次。 */
    private var healthGpsDelta = 0.0
    private var healthImuDelta = 0.0
    private var healthSamples = 0

    private class Sample(val t: Double, val a: Double)

    /** 最近 5 秒的纵向加速度，用于按延迟窗口积分。50 Hz × 5 s = 250 条。 */
    private val accelTrace = ArrayList<Sample>(300)

    // ---- 生命周期 ---------------------------------------------------------

    fun reset() {
        speedKmh = 0.0
        forwardG = 0.0
        zuptLocked = false
        rawGpsKmh = -1.0
        v = 0.0
        pendingCorr = 0.0
        lastGpsT = 0.0
        lastGpsSpeed = 0.0
        prevGpsSpeed = 0.0
        hasGps = false
        lastImuT = 0.0
        filtAx = 0.0
        filtAy = 0.0
        filtAz = 0.0
        biasX = 0.0
        biasY = 0.0
        biasZ = 0.0
        lastFwdAccel = 0.0
        lowMotionSince = null
        calmSince = null
        oppositeStreak = 0
        oppositeCheckedAt = 0.0
        healthGpsDelta = 0.0
        healthImuDelta = 0.0
        healthSamples = 0
        // imuRejected 不清：它是"这台机器靠不靠得住"的结论，不随一次行程重置
        accelTrace.clear()
        // fwd / gravity 不清：它们描述的是安装几何，跟一次行程无关
    }

    // ---- 输入：GPS --------------------------------------------------------

    /**
     * 喂一条 GNSS 速度。
     *
     * @param speedMps   多普勒速度，m/s
     * @param speedAcc   速度精度，m/s（没有就传 1.0）
     * @param fixAgeSec  这条定位"多大岁数"了，秒。定位回调里用
     *                   `elapsedRealtimeNanos - location.elapsedRealtimeNanos` 算
     * @param uptime     当前的 `SystemClock.elapsedRealtime` 秒
     */
    fun ingestGps(
        speedMps: Double,
        speedAcc: Double,
        fixAgeSec: Double,
        uptime: Double,
    ) {
        val gps = max(0.0, speedMps)
        rawGpsKmh = gps * 3.6

        // 第一次拿到定位：直接把速度设过去，别从 0 慢慢爬
        if (!hasGps) {
            v = if (gps < 0.28) 0.0 else gps
            pendingCorr = 0.0
            hasGps = true
            prevGpsSpeed = gps
            lastGpsSpeed = gps
            lastGpsT = uptime
            publish()
            return
        }

        val stillFor = lowMotionSince?.let { uptime - it } ?: 0.0
        // 只有 GPS 也说"基本不动"才敢锁零。阈值卡在 1.5 m/s（5.4 km/h）而不是原版的
        // 6 m/s：万一某台车机的线性加速度被系统低通得厉害、骑行中被误判成静止，
        // 6 m/s 那个宽条件会把 20 km/h 的读数直接清零。宁可少锁，也不能假锁。
        val gpsQuiet = gps < 1.5 && gps <= lastGpsSpeed + 0.35

        // 车确实停着，GPS 也说没动 —— 直接锁 0，不要走后面的积分
        if (stillFor > 0.65 && v < 0.35 && gpsQuiet) {
            v = 0.0
            pendingCorr = 0.0
            prevGpsSpeed = lastGpsSpeed
            lastGpsSpeed = gps
            lastGpsT = uptime
            publish()
            return
        }

        // 惯导不可用：没装 / 卡住超过 [IMU_STALE_SEC] / 被自检判死。
        // 卡住这条是给"锁屏后被系统掐掉传感器"准备的——数据一停，积分窗口里全是旧值，
        // 硬算出来的补偿是错的，不如干脆退回纯 GPS。
        val imuUsable = lastImuT > 0.0 &&
            (uptime - lastImuT) <= IMU_STALE_SEC &&
            !imuRejected

        // 没有惯导：GPS 就是全部。1 Hz 的台阶交给显示层抹平
        if (!fusionEnabled || !imuUsable) {
            val target = if (gps < 0.28) 0.0 else gps
            val dt = (uptime - lastGpsT).coerceIn(0.05, 5.0)
            // 时间常数 0.9 s 的一阶跟随，比直接赋值柔和，又比原来的固定系数稳
            val alpha = 1.0 - exp(-dt / 0.9)
            v += (target - v) * alpha
            if (v < 0.22 && target <= 0.0) v = 0.0
            // 残留的修正量在这里没有消化者，丢掉，免得惯导恢复时突然跳一下
            pendingCorr = 0.0
            prevGpsSpeed = lastGpsSpeed
            lastGpsSpeed = gps
            lastGpsT = uptime
            publish()
            return
        }

        // ---- Smith Predictor ---------------------------------------------

        // 先用 GPS 这把尺子量一量惯导还靠不靠得住
        checkImuHealth(gps, uptime)

        val tau = effectiveLag(fixAgeSec)
        val rawDelta = integrateForward(uptime - tau, uptime)

        // 物理上限：τ 秒内能加多少、能减多少。防止一次路面冲击把读数甩飞
        val maxAccelDelta = min(7.5, 4.6 * tau)
        val maxBrakeDelta = min(9.5, 6.2 * tau)

        val calmFor = calmSince?.let { uptime - it } ?: 0.0
        var deltaV = if (calmFor > 1.6) {
            // 长时间平稳巡航，加速度里剩的基本是噪声，别往读数上加
            0.0
        } else {
            rawDelta.coerceIn(-maxBrakeDelta, maxAccelDelta)
        }

        // GPS 明说在加速，但惯导算出个负的 —— 信 GPS，别把加速写成刹车
        if (gps - lastGpsSpeed >= 1.0 && deltaV < 0.0 && lastFwdAccel > -1.5) {
            deltaV = 0.0
        }

        val target = if (gps < 0.30 && stillFor > 0.40 && abs(lastFwdAccel) < 0.45) {
            0.0
        } else {
            max(0.0, gps + deltaV)
        }

        // 收敛速度分档：差得远就追快点，平稳巡航时追慢点免得抖
        var gain = when {
            abs(target - v) >= 2.2 -> 0.88
            calmFor > 1.5 -> 0.85
            abs(lastFwdAccel) > 0.65 -> 0.55   // 正在猛烈加减速，别追太急
            else -> 0.70
        }
        if (speedAcc > 2.5) gain *= 0.78       // 定位本身就烂，少信一点

        pendingCorr = (target - v) * gain

        prevGpsSpeed = lastGpsSpeed
        lastGpsSpeed = gps
        lastGpsT = uptime
        publish()
    }

    // ---- 输入：惯导 -------------------------------------------------------

    /**
     * 喂一帧惯导。**只喂水平分量**：调用方先把线性加速度按重力方向拆好。
     *
     * @param ax 设备系里、垂直于重力方向的加速度分量，m/s²
     * @param ay 同上，另一个正交分量
     * @param az 同上
     * @param rotMag 三轴角速度的模，rad/s。转弯门控用；没有陀螺仪传 0
     * @param uptime `SystemClock.elapsedRealtime` 秒
     */
    fun ingestImu(
        ax: Double,
        ay: Double,
        az: Double,
        rotMag: Double,
        uptime: Double,
    ) {
        val dt = if (lastImuT > 0.0) (uptime - lastImuT).coerceIn(0.0, 0.12) else 0.0
        lastImuT = uptime
        if (dt <= 0.0) return

        // 70 ms 低通，把电机和路面带来的高频抖动滤掉
        val lp = dt / (0.07 + dt)
        filtAx += (ax - filtAx) * lp
        filtAy += (ay - filtAy) * lp
        filtAz += (az - filtAz) * lp

        val cx = filtAx - biasX
        val cy = filtAy - biasY
        val cz = filtAz - biasZ
        val mag = sqrt(cx * cx + cy * cy + cz * cz)

        // 静止判定：加速度小、而且没在转
        val stillSample = mag < 0.34 && rotMag < 0.22
        if (stillSample) {
            if (lowMotionSince == null) lowMotionSince = uptime
        } else {
            lowMotionSince = null
        }
        if (mag < 0.42 && rotMag < 0.65) {
            if (calmSince == null) calmSince = uptime
        } else {
            calmSince = null
        }

        val stillFor = lowMotionSince?.let { uptime - it } ?: 0.0

        // 静止够久就学着更新零偏，否则积分出来的都是假速度
        if (stillFor > 0.60 && v < 0.6 && lastGpsSpeed < 1.2) {
            val rate = min(0.06, dt * 0.6)
            biasX += (filtAx - biasX) * rate
            biasY += (filtAy - biasY) * rate
            biasZ += (filtAz - biasZ) * rate
            biasX = biasX.coerceIn(-1.2, 1.2)
            biasY = biasY.coerceIn(-1.2, 1.2)
            biasZ = biasZ.coerceIn(-1.2, 1.2)
        }

        // ---- 标定车头方向 ------------------------------------------------
        // 只有"确实在加速"的时候才能标：减速时加速度方向是车尾。
        if (!fwdKnown && mag > 1.0) {
            val gpsRising = hasGps && lastGpsSpeed > prevGpsSpeed + 0.2
            val starting = v < 0.5
            if (gpsRising || starting) {
                fwdX = cx / mag
                fwdY = cy / mag
                fwdZ = cz / mag
                fwdKnown = true
            }
        }

        // 转弯门控：压弯时侧向加速度会漏进纵向，按角速度把这个样本压掉
        val gyroGate = if (v < 1.8) {
            when {
                rotMag > 2.2 -> 0.0
                rotMag > 1.2 -> (2.2 - rotMag) / 1.0
                else -> 1.0
            }
        } else {
            when {
                rotMag > 5.5 -> 0.0
                rotMag > 3.5 -> (5.5 - rotMag) / 2.0
                else -> 1.0
            }
        }

        // 死区随速度放宽：慢的时候震动占比大，需要更钝
        val deadband = if (v < 0.8) 0.34 else 0.18

        // 死区不是"砍掉"，是把向量按比例缩小到刚好越过阈值，方向保持
        var fwdAccel = if (fwdKnown && mag > deadband && gyroGate > 0.0) {
            val scale = ((mag - deadband) / mag) * gyroGate
            (scale * (cx * fwdX + cy * fwdY + cz * fwdZ)).coerceIn(-10.5, 10.5)
        } else {
            // 方向还没标定出来时一律当 0 处理，宁可退化成纯 GPS，
            // 也不要拿一个不知道正负的模长去积分——那样减速会被当成加速
            0.0
        }

        // 平稳巡航把残余抖动也压掉
        val calmFor = calmSince?.let { uptime - it } ?: 0.0
        if (calmFor > 0.80 && v > 1.5) {
            val fade = max(0.0, 1.0 - (calmFor - 0.80) / 0.60)
            fwdAccel *= fade
        }

        // 标定反了的自愈：GPS 说在加速、惯导却报减速，连续两个 GPS 周期就翻过来。
        // 用 lastGpsT 去重——惯导是 50 Hz，不去重的话 40 ms 就凑够两次了。
        if (fwdKnown && hasGps && lastGpsT != oppositeCheckedAt) {
            oppositeCheckedAt = lastGpsT
            if (lastGpsSpeed - prevGpsSpeed > 0.5 && fwdAccel < -0.8) {
                oppositeStreak++
                if (oppositeStreak >= 2) {
                    fwdX = -fwdX
                    fwdY = -fwdY
                    fwdZ = -fwdZ
                    fwdAccel = -fwdAccel
                    oppositeStreak = 0
                }
            } else if (fwdAccel > 0.2) {
                oppositeStreak = 0
            }
        }

        lastFwdAccel = fwdAccel
        forwardG = forwardG * 0.65 + (fwdAccel / 9.80665) * 0.35
        recordAccel(uptime, fwdAccel)

        if (!fusionEnabled) {
            publish()
            return
        }

        // ---- 积分 + ZUPT -------------------------------------------------
        var nextV = max(0.0, v + fwdAccel * dt)

        // 原版这里允许到 4.5 m/s（16 km/h），配合 nextV < 3.5 等于"12 km/h 以下都敢锁"。
        // 那个宽度依赖 IMU 判静止绝对可靠；这里收到 2.5 m/s（9 km/h），
        // 代价是停车归零慢一点点，换的是不会在骑行中途误锁。
        val gpsSlow = !hasGps || lastGpsSpeed < 1.2 ||
            (lastGpsSpeed < 2.5 && lastGpsSpeed <= prevGpsSpeed + 0.15)
        // 两条都要求 GPS 也慢。原版第一条只看惯导，5 km/h 蠕行时加速度本来就小，
        // 惯导会认成"静止"，于是把正在走的车锁到 0。
        val zupt = (stillFor > 0.45 && nextV < 1.6 && gpsSlow) ||
            (stillFor > 0.80 && gpsSlow && nextV < 3.5)
        zuptLocked = zupt

        if (zupt) {
            pendingCorr = 0.0
            nextV *= max(0.0, 1.0 - dt * 8.0)
            if (nextV < 0.25) nextV = 0.0
        } else if (hasGps && (uptime - lastGpsT) > 4.0 && stillFor > 0.8) {
            // 定位断了又在原地不动，慢慢往下收
            nextV *= 0.90
        }

        v = nextV
        if (!zupt) applyCorrection(dt)
        publish()
    }

    // ---- 内部 -------------------------------------------------------------

    /**
     * 惯导可信度自检：拿 GPS 的速度增量当尺子，量惯导积分出来的增量。
     *
     * 为什么要这个：应用要装到各种品牌手机上，没法逐台收日志、逐台标定。
     * 各 ROM 给的 `TYPE_LINEAR_ACCELERATION` 差别极大——
     *  - 有的被重度低通，积分出来只有真实增量的零头：这种不会坏事，只是白耗电；
     *  - 有的抖得厉害，积分把噪声放大成十几 km/h 的假速度：**这种必须主动放弃**。
     *
     * 判据用**累计值**而不是单周期：1 Hz 采样下单个周期受延迟影响很大，
     * 攒够 8 个"GPS 确实在变"的周期再比，惯导累计增量超过 GPS 的 3 倍就判死。
     * 宁可误杀（退回纯 GPS，只是慢半拍），也不能放过（读数乱飞）。
     */
    private fun checkImuHealth(gps: Double, uptime: Double) {
        if (imuRejected) return
        val gpsDelta = gps - lastGpsSpeed
        if (abs(gpsDelta) < 0.8) return          // GPS 没明显变化，没有可比性

        healthGpsDelta += abs(gpsDelta)
        healthImuDelta += abs(integrateForward(lastGpsT, uptime))
        healthSamples++

        if (healthSamples >= 8) {
            if (healthImuDelta > healthGpsDelta * 3.0) imuRejected = true
            healthGpsDelta = 0.0
            healthImuDelta = 0.0
            healthSamples = 0
        }
    }

    private fun applyCorrection(dt: Double) {
        if (abs(pendingCorr) > 0.005) {
            // 修正量按 0.14 s 的时间常数消化：够快（肉眼看不出滞后），
            // 又不会一步到位（避免 1 Hz 台阶感）
            val alpha = 1.0 - exp(-dt / 0.14)
            val want = pendingCorr * alpha
            val maxStep = 11.0 * dt
            val applied = want.coerceIn(-maxStep, maxStep)
            pendingCorr -= applied
            v = max(0.0, v + applied)
            if (v < 0.22 && lastGpsSpeed < 0.40 && abs(pendingCorr) < 0.2) {
                v = 0.0
                pendingCorr = 0.0
            }
        }
    }

    private fun publish() {
        val kmh = v * 3.6
        speedKmh = if (kmh < 0.8) 0.0 else kmh
    }

    private fun effectiveLag(fixAge: Double): Double {
        val age = fixAge.coerceIn(0.0, 1.5)
        val internal = gpsInternalLagSeconds.coerceIn(0.0, 2.5)
        return age + internal
    }

    private fun recordAccel(uptime: Double, a: Double) {
        accelTrace.add(Sample(uptime, a))
        if (accelTrace.size > 280) {
            val cutoff = uptime - 4.5
            val idx = accelTrace.indexOfFirst { it.t >= cutoff }
            if (idx > 0) accelTrace.subList(0, idx).clear()
        }
    }

    /** 把 `[start, end]` 内的纵向加速度积分成速度增量，m/s。 */
    private fun integrateForward(start: Double, end: Double): Double {
        if (end <= start || accelTrace.isEmpty()) return 0.0
        var total = 0.0
        var prevT = start
        var lastA = 0.0
        for (s in accelTrace) {
            if (s.t <= start) continue
            if (s.t > end) break
            total += s.a * (s.t - prevT).coerceIn(0.0, 0.10)
            prevT = s.t
            lastA = s.a
        }
        // 最后一条样本到 end 之间的空档，用最后一个值近似
        total += lastA * (end - prevT).coerceIn(0.0, 0.10)
        return total
    }

    private companion object {
        /** 惯导超过这么久没送数据，就当它被系统掐了，不再参与补延迟。 */
        const val IMU_STALE_SEC = 0.5
    }
}
