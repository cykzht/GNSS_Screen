package top.g2022cyk.gnssscreen

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import top.g2022cyk.gnssscreen.cast.CastBitrate
import top.g2022cyk.gnssscreen.cast.CastPreset
import top.g2022cyk.gnssscreen.cast.CastProfile

object Prefs {

    private const val FILE = "dash"

    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    fun bgPath(): String? = sp.getString("bg_path", null)

    fun setBgPath(path: String?) = sp.edit {
        if (path.isNullOrBlank()) remove("bg_path") else putString("bg_path", path)
    }

    fun overlay(): Int = sp.getInt("overlay", 62)

    fun setOverlay(value: Int) = sp.edit { putInt("overlay", value.coerceIn(0, 100)) }

    fun limitEnabled(): Boolean = sp.getBoolean("limit_on", false)

    fun setLimitEnabled(value: Boolean) = sp.edit { putBoolean("limit_on", value) }

    fun limitKmh(): Int = sp.getInt("limit_kmh", 60)

    fun setLimitKmh(value: Int) = sp.edit { putInt("limit_kmh", value.coerceIn(10, 150)) }

    fun limitHold(): Boolean = sp.getBoolean("limit_hold", false)

    fun setLimitHold(value: Boolean) = sp.edit { putBoolean("limit_hold", value) }

    fun batteryBrand(): BatteryBrand = BatteryBrand.of(sp.getString("battery_brand", null))

    fun setBatteryBrand(brand: BatteryBrand) = sp.edit { putString("battery_brand", brand.name) }

    fun batterySerial(): String? = sp.getString("battery_serial", null)

    fun setBatterySerial(serial: String?) = sp.edit {
        if (serial.isNullOrBlank()) remove("battery_serial") else putString("battery_serial", serial)
    }

    fun batteryName(): String? = sp.getString("battery_name", null)

    fun setBatteryName(name: String?) = sp.edit {
        if (name.isNullOrBlank()) remove("battery_name") else putString("battery_name", name)
    }

    fun batteryUuids(): List<String> = sp.getString("battery_uuids", null)
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?: emptyList()

    fun setBatteryUuids(uuids: List<String>) = sp.edit {
        if (uuids.isEmpty()) remove("battery_uuids") else putString("battery_uuids", uuids.joinToString(","))
    }

    fun batteryMac(): String? = sp.getString("battery_mac", null)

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

    fun tripMeters(): Float = sp.getFloat("trip_m", 0f)

    fun setTripMeters(value: Float) = sp.edit { putFloat("trip_m", value) }

    fun tripConsumed(): Int = sp.getInt("trip_consumed", 0)

    fun setTripConsumed(value: Int) = sp.edit { putInt("trip_consumed", value) }

    fun tripLastSoc(): Int = sp.getInt("trip_last_soc", -1)

    fun setTripLastSoc(value: Int) = sp.edit { putInt("trip_last_soc", value) }

    fun castHost(): String = sp.getString("cast_host", "") ?: ""

    fun setCastHost(value: String) = sp.edit { putString("cast_host", value.trim()) }

    fun castDeviceName(): String = sp.getString("cast_dev_name", "") ?: ""

    fun castDeviceMac(): String = sp.getString("cast_dev_mac", "") ?: ""

    fun setCastDevice(name: String, mac: String) = sp.edit {
        putString("cast_dev_name", name.trim())
        putString("cast_dev_mac", mac.trim().lowercase())
    }

    fun castPreset(): CastPreset = CastPreset.of(sp.getString("cast_preset", null))

    fun setCastPreset(value: CastPreset) = sp.edit { putString("cast_preset", value.name) }

    fun castFps(): Int {
        val preset = castPreset()
        val stored = sp.getInt("cast_fps", 0)
        return if (stored in preset.fpsOptions) stored else preset.defaultFps
    }

    fun setCastFps(value: Int) = sp.edit { putInt("cast_fps", value) }

    fun castBitrate(): CastBitrate = CastBitrate.of(sp.getString("cast_bitrate", null))

    fun setCastBitrate(value: CastBitrate) = sp.edit { putString("cast_bitrate", value.name) }

    fun castProfile(): CastProfile = CastProfile(castPreset(), castFps(), castBitrate())

    fun castAuto(): Boolean = sp.getBoolean("cast_auto", false)

    fun setCastAuto(value: Boolean) = sp.edit { putBoolean("cast_auto", value) }

    fun powerPrompted(): Boolean = sp.getBoolean("power_prompted", false)

    fun setPowerPrompted() = sp.edit { putBoolean("power_prompted", true) }

    fun dashClock(): Boolean = sp.getBoolean("dash_clock", false)

    fun setDashClock(value: Boolean) = sp.edit { putBoolean("dash_clock", value) }

    fun dashBattery(): Boolean = sp.getBoolean("dash_battery", true)

    fun setDashBattery(value: Boolean) = sp.edit { putBoolean("dash_battery", value) }

    fun dashClockDx(): Int = sp.getInt("dash_clock_dx", CLOCK_OFFSET_DEFAULT_X)

    fun setDashClockDx(value: Int) =
        sp.edit { putInt("dash_clock_dx", value.coerceIn(0, CLOCK_OFFSET_MAX)) }

    fun dashClockDy(): Int = sp.getInt("dash_clock_dy", CLOCK_OFFSET_DEFAULT_Y)

    fun setDashClockDy(value: Int) =
        sp.edit { putInt("dash_clock_dy", value.coerceIn(0, CLOCK_OFFSET_MAX)) }

    const val CLOCK_OFFSET_MAX = 40
    const val CLOCK_OFFSET_DEFAULT_X = 6
    const val CLOCK_OFFSET_DEFAULT_Y = 0

    fun cardsOn(): Boolean = sp.getBoolean("cards_on", false)

    fun setCardsOn(value: Boolean) = sp.edit { putBoolean("cards_on", value) }

    fun cardOrder(): List<String> =
        (sp.getString("card_order", DEFAULT_CARD_ORDER) ?: DEFAULT_CARD_ORDER)
            .split(",")
            .filter { it.isNotBlank() }

    fun setCardOrder(order: List<String>) = sp.edit {
        putString("card_order", order.filter { it.isNotBlank() }.joinToString(","))
    }

    fun messageApps(): Set<String> =
        sp.getStringSet("msg_apps", setOf("com.tencent.mm")) ?: setOf("com.tencent.mm")

    fun setMessageApps(apps: Set<String>) = sp.edit { putStringSet("msg_apps", apps) }

    fun messagePin(): Boolean = sp.getBoolean("msg_pin", true)

    fun setMessagePin(value: Boolean) = sp.edit { putBoolean("msg_pin", value) }

    fun fusionOn(): Boolean = sp.getBoolean("fusion_on", false)

    fun setFusionOn(value: Boolean) = sp.edit { putBoolean("fusion_on", value) }

    fun touchControl(): Boolean = sp.getBoolean("touch_on", true)

    fun setTouchControl(value: Boolean) = sp.edit { putBoolean("touch_on", value) }

    fun touchSleep(): Boolean = sp.getBoolean("touch_sleep_on", false)

    fun setTouchSleep(value: Boolean) = sp.edit { putBoolean("touch_sleep_on", value) }

    fun noticeAccepted(): Boolean = sp.getBoolean("notice_accepted", false)

    fun setNoticeAccepted(value: Boolean) = sp.edit { putBoolean("notice_accepted", value) }

    private const val DEFAULT_CARD_ORDER = "MUSIC,MESSAGE"
}
