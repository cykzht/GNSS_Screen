package top.g2022cyk.gnssscreen

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * 选择电池：先选品牌，再选设备。
 *
 * ## 为什么不是「扫到什么就连什么」
 *
 * 连接型保护板的广播里只有一个名字，而 `DB`、`SP`、`DL` 这些两字母前缀各家都在用。
 * 自动猜品牌的结果是：认错 → 连上去发一帧 → 收到一堆解不开的字节 → 显示一个错的电量。
 * 所以这里让用户先声明品牌，再只信这个品牌的名字规则。选错品牌的表现是**列表空**，
 * 用户能立刻意识到选错了，而不是被一个看起来正常的数字骗一晚上。
 *
 * ## 两种设备两套交互
 *
 * - 小哈：电量在广播里，列表项直接显示百分比，点一下绑定即可，不用连接；
 * - 其余：列表项只显示名字和 MAC，点了之后写配置、建立 GATT 连接，回上一页等它读上来。
 */
class BatteryPickerActivity : AppCompatActivity() {

    private lateinit var listContainer: LinearLayout
    private lateinit var listScroll: ScrollView
    private lateinit var tvScanState: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var etSearch: EditText
    private lateinit var spBrand: Spinner

    private var brand: BatteryBrand = BatteryBrand.XIAOHA

    /** 搜索框里的序列号（只留数字，和小哈的序列号格式一致）。 */
    private var query = ""

    /** 下拉框初始化期间会回调一次 onItemSelected，这之前不要当成用户操作。 */
    private var spinnerReady = false

    private val handler = Handler(Looper.getMainLooper())
    private var rebuildScheduled = false

    private val listener = object : BatteryBle.Listener {
        override fun onScanState(state: BatteryBle.State, detail: String) = scheduleRebuild()

        override fun onReadings() = scheduleRebuild()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_battery_picker)

        listContainer = findViewById(R.id.listContainer)
        listScroll = findViewById(R.id.listScroll)
        tvScanState = findViewById(R.id.tvScanState)
        tvEmpty = findViewById(R.id.tvEmpty)
        etSearch = findViewById(R.id.etSearch)
        spBrand = findViewById(R.id.spBrand)

        brand = Prefs.batteryBrand()
        setupBrandSpinner()
        etSearch.visibility = if (brand.needsGatt) View.GONE else View.VISIBLE

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                // 输入框只做筛选。以前这里还兼着"敲切换码改车辆类型"，
                // 现在类型是编译期常量（见 RideMode.MODE），不再有隐藏入口
                query = s?.toString().orEmpty().filter { it.isDigit() }
                rebuild()
            }
        })
        findViewById<View>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<View>(R.id.btnRescan).setOnClickListener {
            // 手动兜底：扫描被系统掐掉后，用户不用退出重进
            tvScanState.text = getString(R.string.pk_rescanning)
            BatteryBle.forceRestart()
            if (brand.needsGatt) BmsGatt.restore(this)
            handler.postDelayed({ rebuild() }, 1_200L)
        }
    }

    private fun setupBrandSpinner() {
        val labels = BatteryBrand.all().map { it.label }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spBrand.adapter = adapter
        spBrand.setSelection(brand.ordinal, false)
        spBrand.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!spinnerReady) return
                val next = BatteryBrand.all().getOrNull(position) ?: return
                if (next != brand) applyBrand(next)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        spinnerReady = true
    }

    /**
     * 换品牌。
     *
     * 品牌换了等于换了标识体系（小哈用序列号、其余用 MAC），旧的绑定必然对不上，
     * 所以有绑定时一并解掉 —— 让用户重新选一次，好过留一个指向不存在设备的绑定，
     * 然后仪表上永远显示 `--`。
     */
    private fun applyBrand(next: BatteryBrand) {
        if (Prefs.batterySerial() != null) {
            Prefs.setBatterySerial(null)
            Prefs.setBatteryName(null)
            TripTracker.resetBaseline()
        }
        brand = next
        Prefs.setBatteryBrand(next)
        // 上一套设备的读数（序列号 / MAC）不能跟着新品牌一起显示
        BatteryBle.clearReadings()
        etSearch.visibility = if (next.needsGatt) View.GONE else View.VISIBLE
        if (next.needsGatt) BmsGatt.restore(this) else BmsGatt.unbind()
        BatteryBle.forceRestart()
        rebuild()
    }

    override fun onResume() {
        super.onResume()
        BatteryBle.addListener(listener)
        BatteryBle.ensureScanning()
        if (brand.needsGatt) BmsGatt.restore(this)
        rebuild()
    }

    override fun onPause() {
        super.onPause()
        BatteryBle.removeListener(listener)
        handler.removeCallbacksAndMessages(null)
        rebuildScheduled = false
    }

    private fun scheduleRebuild() {
        if (rebuildScheduled) return
        rebuildScheduled = true
        handler.postDelayed({
            rebuildScheduled = false
            rebuild()
        }, 600L)
    }

    private fun rebuild() {
        if (brand.needsGatt) rebuildPeers() else rebuildBroadcast()
    }

    // ---------------------------------------------------------------- 小哈：读广播

    private fun rebuildBroadcast() {
        val all = BatteryBle.all()
        val keyword = query
        // 只按前缀匹配：序列号是一长串数字，输开头几位就该把候选缩到一两块
        val readings = if (keyword.isEmpty()) all else all.filter { it.serial.startsWith(keyword) }
        val hasPermission = BatteryBle.hasPermissions(this)

        tvScanState.text = when {
            !hasPermission -> getString(R.string.pk_permission)
            all.isEmpty() && BatteryBle.state == BatteryBle.State.SCANNING ->
                getString(R.string.pk_scanning)
            all.isEmpty() -> BatteryBle.stateText().ifBlank { getString(R.string.pk_empty) }
            keyword.isNotEmpty() && readings.isEmpty() -> getString(R.string.pk_empty_filtered)
            keyword.isEmpty() -> getString(R.string.pk_found, all.size)
            else -> getString(R.string.pk_found_filtered, readings.size, all.size)
        }

        listContainer.removeAllViews()
        tvEmpty.text = getString(
            if (keyword.isEmpty()) R.string.pk_empty_hint else R.string.pk_empty_filtered
        )
        tvEmpty.visibility = if (readings.isEmpty()) View.VISIBLE else View.GONE
        listScroll.visibility = if (readings.isEmpty()) View.GONE else View.VISIBLE

        val bound = Prefs.batterySerial()
        readings.forEach { reading ->
            val item = layoutInflater.inflate(R.layout.item_battery, listContainer, false)
            val tvSoc = item.findViewById<TextView>(R.id.tvItemSoc)
            val tvSerial = item.findViewById<TextView>(R.id.tvItemSerial)
            val tvMeta = item.findViewById<TextView>(R.id.tvItemMeta)
            val tvAction = item.findViewById<TextView>(R.id.tvItemAction)

            tvSoc.text = getString(R.string.soc_value, reading.soc)
            tvSoc.setTextColor(socColor(reading.soc))
            tvSerial.text = reading.serial
            val isBound = reading.serial == bound
            tvMeta.text = "${reading.rssiSmooth} dBm" +
                if (isBound) " · " + getString(R.string.pk_bound) else ""
            tvAction.text = if (isBound) getString(R.string.pk_bound) else getString(R.string.pk_bind)
            tvAction.setTextColor(if (isBound) 0xFFA8AEAC.toInt() else 0xFF35E0A1.toInt())

            item.setOnClickListener {
                if (Prefs.batterySerial() != reading.serial) {
                    Prefs.setBatterySerial(reading.serial)
                    Prefs.setBatteryName(null)
                    // 换了电池，旧的"每 1% 能跑多远"不再成立
                    TripTracker.resetBaseline()
                }
                BmsGatt.unbind()
                finish()
            }
            listContainer.addView(item, itemParams())
        }
    }

    // ---------------------------------------------------------------- 连接型：先筛名字

    private fun rebuildPeers() {
        val found = BatteryBle.peers()
        val hasPermission = BatteryBle.hasPermissions(this)

        tvScanState.text = when {
            !hasPermission -> getString(R.string.pk_permission)
            found.isEmpty() && BatteryBle.state == BatteryBle.State.SCANNING ->
                getString(R.string.pk_scanning_brand, brand.label)
            found.isEmpty() -> BatteryBle.stateText().ifBlank {
                getString(R.string.pk_empty_brand, brand.label)
            }
            else -> getString(R.string.pk_found_brand, found.size, brand.label)
        }

        listContainer.removeAllViews()
        tvEmpty.text = getString(R.string.pk_empty_hint_brand, brand.label)
        tvEmpty.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
        listScroll.visibility = if (found.isEmpty()) View.GONE else View.VISIBLE

        val bound = Prefs.batterySerial()
        found.forEach { peer ->
            val item = layoutInflater.inflate(R.layout.item_battery, listContainer, false)
            val tvSoc = item.findViewById<TextView>(R.id.tvItemSoc)
            val tvSerial = item.findViewById<TextView>(R.id.tvItemSerial)
            val tvMeta = item.findViewById<TextView>(R.id.tvItemMeta)
            val tvAction = item.findViewById<TextView>(R.id.tvItemAction)

            // 这几块的电量要连上去才知道，列表里不猜，先摆一个占位
            tvSoc.text = "--"
            tvSoc.setTextColor(0xFFA8AEAC.toInt())
            tvSerial.text = peer.name
            val isBound = peer.address == bound
            tvMeta.text = peer.address + " · ${peer.rssiSmooth} dBm" +
                if (isBound) " · " + getString(R.string.pk_bound) else ""
            tvAction.text = if (isBound) getString(R.string.pk_bound) else getString(R.string.pk_bind)
            tvAction.setTextColor(if (isBound) 0xFFA8AEAC.toInt() else 0xFF35E0A1.toInt())

            item.setOnClickListener { bindPeer(peer) }
            listContainer.addView(item, itemParams())
        }
    }

    private fun bindPeer(peer: Peer) {
        val changed = Prefs.batterySerial() != peer.address
        Prefs.setBatteryBrand(brand)
        Prefs.setBatterySerial(peer.address)
        Prefs.setBatteryName(peer.name)
        if (changed) TripTracker.resetBaseline()
        // 绑完就开始连，用户回到控制台那一秒它已经在握手了
        BmsGatt.bind(this, peer.address, brand)
        finish()
    }

    // ---------------------------------------------------------------- 小工具

    private fun socColor(soc: Int): Int = when {
        soc < 12 -> 0xFFFF5F5F.toInt()
        soc < 30 -> 0xFFFFB74D.toInt()
        else -> 0xFF35E0A1.toInt()
    }

    private fun itemParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )
}
