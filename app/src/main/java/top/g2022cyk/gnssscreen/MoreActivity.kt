package top.g2022cyk.gnssscreen

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat

import top.g2022cyk.gnssscreen.cast.CastBitrate
import top.g2022cyk.gnssscreen.cast.CastEngine
import top.g2022cyk.gnssscreen.cast.CastPreset
import top.g2022cyk.gnssscreen.cast.Net
import kotlin.concurrent.thread

class MoreActivity : AppCompatActivity() {

    private companion object {
        const val TOKEN = "more-ui"
        const val LIMIT_MIN = 25
        const val LIMIT_STEP = 5
        const val LIMIT_STEPS = 19
    }

    private lateinit var moreScroll: ScrollView
    private lateinit var etHost: EditText
    private lateinit var tvProbe: TextView
    private lateinit var groupPreset: RadioGroup
    private lateinit var switchFusion: com.google.android.material.switchmaterial.SwitchMaterial
    private lateinit var seekLimit: SeekBar
    private lateinit var tvLimitValue: TextView
    private lateinit var switchLimit: com.google.android.material.switchmaterial.SwitchMaterial
    private lateinit var switchHold: com.google.android.material.switchmaterial.SwitchMaterial
    private lateinit var tvDataSat: TextView
    private lateinit var tvDataNet: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refreshInfoData()
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_more)

        moreScroll = findViewById(R.id.moreScroll)
        moreScroll.applySystemBarInsets()
        etHost = findViewById(R.id.etHost)
        tvProbe = findViewById(R.id.tvProbe)
        groupPreset = findViewById(R.id.groupPreset)
        switchFusion = findViewById(R.id.switchFusion)
        seekLimit = findViewById(R.id.seekLimit)
        tvLimitValue = findViewById(R.id.tvLimitValue)
        switchLimit = findViewById(R.id.switchLimit)
        switchHold = findViewById(R.id.switchHold)
        tvDataSat = findViewById(R.id.tvDataSat)
        tvDataNet = findViewById(R.id.tvDataNet)

        findViewById<View>(R.id.cardLimit).visibility =
            if (RideMode.isMoto()) View.VISIBLE else View.GONE

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnDetect).setOnClickListener { detect() }
        findViewById<View>(R.id.btnProbe).setOnClickListener { probe() }
        etHost.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) Prefs.setCastHost(etHost.text.toString())
        }

        setupLimitControls()
        setupFusion()
        setupPresets()
        setupFpsOptions()
        setupBitrateOptions()
        refreshInfoData()
    }

    override fun onStart() {
        super.onStart()
        DashHub.hold(TOKEN, this)
    }

    override fun onResume() {
        super.onResume()
        etHost.setText(Prefs.castHost())
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        DashHub.release(TOKEN)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
        Prefs.setCastHost(etHost.text.toString())
    }

    private fun setupFusion() {
        switchFusion.isChecked = Prefs.fusionOn()
        switchFusion.setOnCheckedChangeListener { _, checked ->
            Prefs.setFusionOn(checked)
        }
    }

    private fun setupLimitControls() {
        val enabled = Prefs.limitEnabled()
        switchLimit.isChecked = enabled
        seekLimit.max = LIMIT_STEPS
        seekLimit.progress = ((Prefs.limitKmh() - LIMIT_MIN) / LIMIT_STEP).coerceIn(0, LIMIT_STEPS)
        tvLimitValue.text = getString(R.string.st_limit_value, Prefs.limitKmh())
        seekLimit.isEnabled = enabled
        seekLimit.alpha = if (enabled) 1f else 0.35f

        switchHold.isChecked = Prefs.limitHold()
        switchHold.isEnabled = enabled
        switchHold.alpha = if (enabled) 1f else 0.35f

        switchLimit.setOnCheckedChangeListener { _, checked ->
            Prefs.setLimitEnabled(checked)
            seekLimit.isEnabled = checked
            seekLimit.alpha = if (checked) 1f else 0.35f
            switchHold.isEnabled = checked
            switchHold.alpha = if (checked) 1f else 0.35f
            DashHub.refresh()
        }
        switchHold.setOnCheckedChangeListener { _, checked ->
            Prefs.setLimitHold(checked)
            DashHub.refresh()
        }
        seekLimit.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                val kmh = LIMIT_MIN + progress * LIMIT_STEP
                Prefs.setLimitKmh(kmh)
                tvLimitValue.text = getString(R.string.st_limit_value, kmh)
                DashHub.refresh()
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) = Unit
        })
    }

    private fun refreshInfoData() {
        val snapshot = DashState.current
        tvDataSat.text = if (snapshot.satUsed < 0) {
            getString(R.string.data_sat_none)
        } else {
            getString(R.string.data_sat_value, snapshot.satUsed) +
                if (snapshot.satState.isNotBlank()) " · ${snapshot.satState}" else ""
        }

        val status = CastEngine.status()
        tvDataNet.text = if (status.running) {
            getString(R.string.data_net_value, status.kbps, status.fps)
        } else {
            getString(R.string.data_net_idle)
        }
    }

    private fun detect() {
        val gateway = Net.wifiGateway(this)
        val local = Net.localWifiIp(this)
        if (gateway == null) {
            tvProbe.text = getString(R.string.cast_probe_no_wifi)
            return
        }
        etHost.setText(gateway)
        Prefs.setCastHost(gateway)
        tvProbe.text = getString(R.string.cast_probe_detected, gateway, local ?: "--")
    }

    private fun probe() {
        val host = etHost.text.toString().trim()
        if (host.isEmpty()) {
            toast(getString(R.string.cast_probe_need_host))
            return
        }
        Prefs.setCastHost(host)
        tvProbe.text = getString(R.string.cast_probe_running)
        thread(name = "cast-probe", isDaemon = true) {
            val ok = Net.probe(host)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                tvProbe.text = if (ok) {
                    getString(R.string.cast_probe_ok, host)
                } else {
                    getString(R.string.cast_probe_fail, host)
                }
            }
        }
    }

    private fun setupPresets() {
        val buttons = listOf<RadioButton>(
            findViewById(R.id.rbPreset0),
            findViewById(R.id.rbPreset1),
            findViewById(R.id.rbPreset2),
        )
        val presets = CastPreset.entries
        buttons.forEachIndexed { index, button ->
            val preset = presets.getOrNull(index) ?: run {
                button.visibility = View.GONE
                return@forEachIndexed
            }
            button.text = preset.label
            button.isChecked = preset == Prefs.castPreset()
            button.setOnCheckedChangeListener { _, checked ->
                if (!checked) return@setOnCheckedChangeListener
                Prefs.setCastPreset(preset)
                Prefs.setCastFps(Prefs.castFps())
                renderFpsOptions()
            }
        }
        if (groupPreset.checkedRadioButtonId == -1) buttons.firstOrNull()?.isChecked = true
    }

    private fun setupFpsOptions() {
        renderFpsOptions()
    }

    private fun renderFpsOptions() {
        val buttons = listOf<RadioButton>(
            findViewById(R.id.rbFps0),
            findViewById(R.id.rbFps1),
            findViewById(R.id.rbFps2),
        )
        val options = Prefs.castPreset().fpsOptions
        val current = Prefs.castFps()
        buttons.forEachIndexed { index, button ->
            button.setOnCheckedChangeListener(null)
            val fps = options.getOrNull(index)
            if (fps == null) {
                button.visibility = View.GONE
                button.isChecked = false
                return@forEachIndexed
            }
            button.visibility = View.VISIBLE
            button.text = getString(R.string.cast_fps_option, fps)
            button.isChecked = fps == current
            button.setOnCheckedChangeListener { _, checked ->
                if (checked) Prefs.setCastFps(fps)
            }
        }
    }

    private fun setupBitrateOptions() {
        val buttons = listOf<RadioButton>(
            findViewById(R.id.rbBr0),
            findViewById(R.id.rbBr1),
        )
        val current = Prefs.castBitrate()
        buttons.forEachIndexed { index, button ->
            button.setOnCheckedChangeListener(null)
            val bitrate = CastBitrate.entries.getOrNull(index)
            if (bitrate == null) {
                button.visibility = View.GONE
                return@forEachIndexed
            }
            button.visibility = View.VISIBLE
            button.text = bitrate.label
            button.isChecked = bitrate == current
            button.setOnCheckedChangeListener { _, checked ->
                if (checked) Prefs.setCastBitrate(bitrate)
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
