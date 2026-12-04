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

class BatteryPickerActivity : AppCompatActivity() {

    private lateinit var listContainer: LinearLayout
    private lateinit var listScroll: ScrollView
    private lateinit var tvScanState: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var etSearch: EditText
    private lateinit var spBrand: Spinner

    private var brand: BatteryBrand = BatteryBrand.XIAOHA

    private var query = ""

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
                query = s?.toString().orEmpty().filter { it.isDigit() }
                rebuild()
            }
        })
        findViewById<View>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<View>(R.id.btnRescan).setOnClickListener {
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

    private fun applyBrand(next: BatteryBrand) {
        if (Prefs.batterySerial() != null) {
            Prefs.setBatterySerial(null)
            Prefs.setBatteryName(null)
            TripTracker.resetBaseline()
        }
        brand = next
        Prefs.setBatteryBrand(next)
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

    private fun rebuildBroadcast() {
        val all = BatteryBle.all()
        val keyword = query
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
                    TripTracker.resetBaseline()
                }
                BmsGatt.unbind()
                finish()
            }
            listContainer.addView(item, itemParams())
        }
    }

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
        BmsGatt.bind(this, peer.address, brand)
        finish()
    }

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
