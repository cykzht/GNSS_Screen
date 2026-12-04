package top.g2022cyk.gnssscreen

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import top.g2022cyk.gnssscreen.cast.CastBitrate
import top.g2022cyk.gnssscreen.cast.CastPreset
import top.g2022cyk.gnssscreen.cast.CastProfile

/**
 * 仪表的所有本地配置。数据量极小，SharedPreferences 足够，不引入 Room / DataStore。
 *
 * | 键 | 含义 |
 * |---|---|
 * | `bg_path` | 用户选的背景图在 filesDir 里的副本路径（存副本而不是 URI，避免重启后失去读权限） |
 * | `overlay` | 数据层前面的黑色遮罩不透明度，0~100 |
 * | `limit_on` / `limit_kmh` | 限速开关与限速值（只在电摩模式出现） |
 * | `limit_hold` | 超速时是否把数字和圆弧卡在限速值上 |
 * | `fusion_on` | 融合测速（GPS + 惯导补延迟）开关 |
 * | `battery_brand` | 电池品牌（小哈 / 嘉佰达 / 极空 / 蚂蚁 / 达锂 / 彦阳），决定扫什么、怎么读 |
 * | `battery_serial` | 已绑定设备的标识：小哈是序列号，其余是 MAC |
 * | `battery_name` | 已绑定设备的名字，只用于界面显示 |
 * | `trip_m` / `trip_consumed` / `trip_last_soc` | 小计里程、已耗电量、上一次看到的 SOC |
 * | `cards_on` / `card_order` | 多功能卡片总开关 / 已添加功能的顺序 |
 * | `touch_on` / `touch_sleep_on` | 全屏预览的触摸手势 / 省电锁屏下的触摸盲操（这是唯一操作方式） |
 * | `cast_preset` / `cast_fps` / `cast_bitrate` | 投屏分辨率 / 帧率 / 码流，三者合成 `CastProfile` |
 * | `dash_clock` / `dash_battery` | 仪表左上角时间 / 底部电量条 |
 *
 * 车辆类型（电自 / 电摩）**不在配置里**：它现在是编译期常量，见 [RideMode]。
 */
object Prefs {

    private const val FILE = "dash"

    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    // ---------- 背景 ----------

    fun bgPath(): String? = sp.getString("bg_path", null)

    fun setBgPath(path: String?) = sp.edit {
        if (path.isNullOrBlank()) remove("bg_path") else putString("bg_path", path)
    }

    /** 遮罩不透明度，默认 62%：既能看清照片轮廓，又能压住亮度保证数字可读。 */
    fun overlay(): Int = sp.getInt("overlay", 62)

    fun setOverlay(value: Int) = sp.edit { putInt("overlay", value.coerceIn(0, 100)) }

    // ---------- 限速 ----------

    /** 限速开关，默认关：上来就卡在 60 会让人以为表坏了，想被提醒的自己去打开。 */
    fun limitEnabled(): Boolean = sp.getBoolean("limit_on", false)

    fun setLimitEnabled(value: Boolean) = sp.edit { putBoolean("limit_on", value) }

    fun limitKmh(): Int = sp.getInt("limit_kmh", 60)

    fun setLimitKmh(value: Int) = sp.edit { putInt("limit_kmh", value.coerceIn(10, 150)) }

    /**
     * 超速时数字/圆弧是否卡在限速值上。关掉就继续往上涨，只染色。
     *
     * 默认关：卡值会让读数停在原地，第一次看到容易误判成掉帧或卡死；默认只染色更直白。
     */
    fun limitHold(): Boolean = sp.getBoolean("limit_hold", false)

    fun setLimitHold(value: Boolean) = sp.edit { putBoolean("limit_hold", value) }

    // ---------- 电池 ----------

    /**
     * 电池品牌。决定「选择电池」页扫什么、以及连上之后走哪套协议。
     *
     * 默认小哈：老用户升级上来配置不动，电量照常显示，不需要重新选一遍。
     */
    fun batteryBrand(): BatteryBrand = BatteryBrand.of(sp.getString("battery_brand", null))

    fun setBatteryBrand(brand: BatteryBrand) = sp.edit { putString("battery_brand", brand.name) }

    /**
     * 绑定的设备标识。
     *
     * 小哈用序列号（广播里带，人和电柜标签对得上）；
     * 连接型保护板用 MAC —— 它们的广播名里没有稳定可读的编号，MAC 是唯一能区分同型号的。
     */
    fun batterySerial(): String? = sp.getString("battery_serial", null)

    fun setBatterySerial(serial: String?) = sp.edit {
        if (serial.isNullOrBlank()) remove("battery_serial") else putString("battery_serial", serial)
    }

    /** 设备名，只用于界面显示（连接型的标识是 MAC，直接显示太难看）。小哈不存。 */
    fun batteryName(): String? = sp.getString("battery_name", null)

    fun setBatteryName(name: String?) = sp.edit {
        if (name.isNullOrBlank()) remove("battery_name") else putString("battery_name", name)
    }

    /**
     * 从真实广播里学到的 service UUID（型号级），只用于后台窗口扫描的过滤器。
     *
     * 这不是用户数据：丢了最多锁屏扫不到包，前台一切照常；解绑电池时也不用清。
     * 用逗号串存而不是 StringSet，是因为顺序有意义 —— 越靠后越新，超限时先淘汰前面的。
     */
    fun batteryUuids(): List<String> = sp.getString("battery_uuids", null)
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?: emptyList()

    fun setBatteryUuids(uuids: List<String>) = sp.edit {
        if (uuids.isEmpty()) remove("battery_uuids") else putString("battery_uuids", uuids.joinToString(","))
    }

    /** 绑定电池的 MAC，用来在后台把过滤器收到"只剩这一块"，省电且更稳。 */
    fun batteryMac(): String? = sp.getString("battery_mac", null)

    /** 记 MAC 时它对应的序列号：只有两者对得上才敢拿去过滤，避免锁到旁边那块电池。 */
    fun batteryMacSerial(): String? = sp.getString("battery_mac_serial", null)

    fun setBatteryMac(mac: String?, serial: String?) = sp.edit {
        if (mac.isNullOrBlank() || serial.isNullOrBlank()) {
            remove("battery_mac")
            remove("battery_mac_serial")
        } else {
            putString("battery_mac", mac)
            putString("battery_mac_serial", serial)
        }
    }

    // ---------- 小计里程 ----------

    fun tripMeters(): Float = sp.getFloat("trip_m", 0f)

    fun setTripMeters(value: Float) = sp.edit { putFloat("trip_m", value) }

    /** 小计周期内累计掉的电量（百分点），范围内一旦充满电也不回退。 */
    fun tripConsumed(): Int = sp.getInt("trip_consumed", 0)

    fun setTripConsumed(value: Int) = sp.edit { putInt("trip_consumed", value) }

    /** 上一次看到的电池 SOC，用于算相邻两次之间的掉电量。-1 表示还没有基线。 */
    fun tripLastSoc(): Int = sp.getInt("trip_last_soc", -1)

    fun setTripLastSoc(value: Int) = sp.edit { putInt("trip_last_soc", value) }

    // ---------- 仪表投屏 ----------

    /** 仪表 IP。留空表示还没配过，首页点投屏会先引导去配置。 */
    fun castHost(): String = sp.getString("cast_host", "") ?: ""

    fun setCastHost(value: String) = sp.edit { putString("cast_host", value.trim()) }

    /** 上次连过的仪表：P2P 设备名 + MAC。「重连上次」和身份核对都靠这两个值。 */
    fun castDeviceName(): String = sp.getString("cast_dev_name", "") ?: ""

    fun castDeviceMac(): String = sp.getString("cast_dev_mac", "") ?: ""

    fun setCastDevice(name: String, mac: String) = sp.edit {
        putString("cast_dev_name", name.trim())
        putString("cast_dev_mac", mac.trim().lowercase())
    }

    fun castPreset(): CastPreset = CastPreset.of(sp.getString("cast_preset", null))

    fun setCastPreset(value: CastPreset) = sp.edit { putString("cast_preset", value.name) }

    /**
     * 帧率。存在独立键里，**每次读都要拿当前分辨率的挡位校一遍**：
     * 用户可能在五寸上选了 15，之后换成七寸（25/20/15 都支持）——原样保留；
     * 反过来七寸选了 25 再换回五寸（只支持 20/15），就落回这块屏的默认帧率。
     *
     * 不在这里顺手把修正值写回去：读配置的函数应该是纯的，写盘留给设置页。
     */
    fun castFps(): Int {
        val preset = castPreset()
        val stored = sp.getInt("cast_fps", 0)
        return if (stored in preset.fpsOptions) stored else preset.defaultFps
    }

    fun setCastFps(value: Int) = sp.edit { putInt("cast_fps", value) }

    fun castBitrate(): CastBitrate = CastBitrate.of(sp.getString("cast_bitrate", null))

    fun setCastBitrate(value: CastBitrate) = sp.edit { putString("cast_bitrate", value.name) }

    /**
     * 当前生效的完整投屏参数。
     *
     * 编码器、仪表请求的画布、CarLife 会话、手机预览都从这一个地方取，
     * 免得"用户改了码流但只有编码器知道"这种一半生效的状态。
     */
    fun castProfile(): CastProfile = CastProfile(castPreset(), castFps(), castBitrate())

    /** 打开 App 就自动投屏，适合上车即用的场景。 */
    fun castAuto(): Boolean = sp.getBoolean("cast_auto", false)

    fun setCastAuto(value: Boolean) = sp.edit { putBoolean("cast_auto", value) }

    /** 是否已经提示过"锁屏保持投屏需要关闭电池优化"。 */
    fun powerPrompted(): Boolean = sp.getBoolean("power_prompted", false)

    fun setPowerPrompted() = sp.edit { putBoolean("power_prompted", true) }

    /** 信息展示 · 时间：打开后仪表左上角显示当前时间。 */
    fun dashClock(): Boolean = sp.getBoolean("dash_clock", false)

    fun setDashClock(value: Boolean) = sp.edit { putBoolean("dash_clock", value) }

    /**
     * 信息展示 · 电量：仪表底部那条「剩余里程 / 电量条 / 剩余电量」。
     *
     * 默认开。关掉之后整条不再绘制，表盘和左边的多功能卡片会往下铺满——
     * 用的是车机自己已经有的电量表时，这条就是纯占地方。
     */
    fun dashBattery(): Boolean = sp.getBoolean("dash_battery", true)

    fun setDashBattery(value: Boolean) = sp.edit { putBoolean("dash_battery", value) }

    /**
     * 时间相对**画面宽/高**的偏移百分比（0~[CLOCK_OFFSET_MAX]）。
     *
     * 存百分比而不是 dp：仪表画面有 848×480、1024×600 多种物理尺寸，手机上的模拟窗又是
     * 另一套像素，只有按比例偏移才能保证"仪表上看着偏多少，手机上也偏多少"。
     */
    fun dashClockDx(): Int = sp.getInt("dash_clock_dx", CLOCK_OFFSET_DEFAULT_X)

    fun setDashClockDx(value: Int) =
        sp.edit { putInt("dash_clock_dx", value.coerceIn(0, CLOCK_OFFSET_MAX)) }

    fun dashClockDy(): Int = sp.getInt("dash_clock_dy", CLOCK_OFFSET_DEFAULT_Y)

    fun setDashClockDy(value: Int) =
        sp.edit { putInt("dash_clock_dy", value.coerceIn(0, CLOCK_OFFSET_MAX)) }

    const val CLOCK_OFFSET_MAX = 40
    const val CLOCK_OFFSET_DEFAULT_X = 6
    const val CLOCK_OFFSET_DEFAULT_Y = 0

    // ---------- 多功能卡片 ----------

    /** 信息展示 · 多功能卡片：打开后仪表表盘左边出现卡片区。 */
    fun cardsOn(): Boolean = sp.getBoolean("cards_on", false)

    fun setCardsOn(value: Boolean) = sp.edit { putBoolean("cards_on", value) }

    /**
     * 已添加功能的顺序，逗号分隔的 [top.g2022cyk.gnssscreen.cards.CardId] 名。
     * 默认两张都加：用户只要打开总开关就能看到东西，删掉某张卡片也记得住。
     */
    fun cardOrder(): List<String> =
        (sp.getString("card_order", DEFAULT_CARD_ORDER) ?: DEFAULT_CARD_ORDER)
            .split(",")
            .filter { it.isNotBlank() }

    fun setCardOrder(order: List<String>) = sp.edit {
        putString("card_order", order.filter { it.isNotBlank() }.joinToString(","))
    }

    /** 允许把通知送进卡片的应用（目前只有微信）。 */
    fun messageApps(): Set<String> =
        sp.getStringSet("msg_apps", setOf("com.tencent.mm")) ?: setOf("com.tencent.mm")

    fun setMessageApps(apps: Set<String>) = sp.edit { putStringSet("msg_apps", apps) }

    /** 来消息时是否把卡片自动切到「消息通知」。 */
    fun messagePin(): Boolean = sp.getBoolean("msg_pin", true)

    fun setMessagePin(value: Boolean) = sp.edit { putBoolean("msg_pin", value) }

    // ---------- 测速 ----------

    /**
     * 融合测速：GPS 多普勒速度 + 惯导补延迟（[SpeedFusionEngine]）。
     *
     * **默认关**。这个功能依赖"手机给的线性加速度有没有被系统重度低通"，各品牌差别极大，
     * 没法在出厂前逐台验证；一旦某台机器给的加速度不可靠，读数会比纯 GPS 还难看。
     * 所以默认走最稳的纯 GPS 路线，想要更跟手的用户自己去「更多 → 测速」打开。
     * 关着的时候表会慢半拍，但绝对不会有加速度积分带来的漂移。
     * 车机没有线性加速度/重力传感器时这个开关没有效果（自动退化）。
     */
    fun fusionOn(): Boolean = sp.getBoolean("fusion_on", false)

    fun setFusionOn(value: Boolean) = sp.edit { putBoolean("fusion_on", value) }

    // ---------- 触摸控制 ----------

    /**
     * 全屏预览里的触摸手势：上/下滑翻卡片，左/右滑切歌翻消息，双击播放暂停。
     *
     * **默认开** —— 本工程只剩触摸一种操作方式（车把方控已整体移除），
     * 默认关掉的话卡片就只能看不能翻，等于半个功能不可用。
     * 觉得误触的用户可以在「多功能卡片 → 详细配置」里关掉。
     */
    fun touchControl(): Boolean = sp.getBoolean("touch_on", true)

    fun setTouchControl(value: Boolean) = sp.edit { putBoolean("touch_on", value) }

    /**
     * 省电锁屏下的触摸：整块黑屏当盲操面板。
     *
     * **默认关**：省电锁屏本身就是贴着口袋/支架用的，黑屏上乱划很容易误触翻卡，
     * 需要的人自己去详细配置里打开。主开关（[touchControl]）关掉时这一项只隐藏、不清零。
     * 真正生效要求两个都为 true —— 见 [top.g2022cyk.gnssscreen.PowerSaveActivity]。
     */
    fun touchSleep(): Boolean = sp.getBoolean("touch_sleep_on", false)

    fun setTouchSleep(value: Boolean) = sp.edit { putBoolean("touch_sleep_on", value) }

    // ---------- 用户须知 / 版本 ----------

    /**
     * 用户须知是否已同意。
     *
     * 没同意之前**什么都不能干**：不申请定位/蓝牙权限、不进控制台。
     * 顺序见 [App] 与 [top.g2022cyk.gnssscreen.notice.NoticeActivity]。
     */
    fun noticeAccepted(): Boolean = sp.getBoolean("notice_accepted", false)

    fun setNoticeAccepted(value: Boolean) = sp.edit { putBoolean("notice_accepted", value) }

    private const val DEFAULT_CARD_ORDER = "MUSIC,MESSAGE"
}
