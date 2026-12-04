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

/**
 * 「更多」页：放不常改但必须能改的四块——限速、信息数据、仪表地址、画面与传输。
 *
 * 从控制台挪出来的原因不是功能不重要，而是它们改一次就固定了，天天占着首页会把
 * 「开始投屏 / 连接仪表」挤到看不见。这里没有投屏按钮，改动都写进 Prefs，
 * 返回控制台后由它下一次 [DashHub.refresh] 生效。
 *
 * 电自模式下「限速」整块不出现——刻度固定 25，没有可调的东西。电摩模式才显示，
 * 并额外给出「超速卡住」开关。
 */
class MoreActivity : AppCompatActivity() {

    private companion object {
        const val TOKEN = "more-ui"
        const val LIMIT_MIN = 25
        const val LIMIT_STEP = 5
        const val LIMIT_STEPS = 19 // 25 ~ 120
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

        // 电自模式没有限速可调，整块收起来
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
        // 这一页也要卫星数/星况，所以自己持有一份数据流（控制台此时已经放手了）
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

    // ---------- 测速 ----------

    /**
     * 融合测速开关。
     *
     * 只写配置：[GnssMonitor] 每条定位回调都会重读一次，下一个定位周期就按新状态跑，
     * 不用重启数据流，也不会把正在跑的投屏打断。
     */
    private fun setupFusion() {
        switchFusion.isChecked = Prefs.fusionOn()
        switchFusion.setOnCheckedChangeListener { _, checked ->
            Prefs.setFusionOn(checked)
        }
    }

    // ---------- 限速 ----------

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
            // 限速关掉时没有"超速"这个概念，卡住开关一并没有意义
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

    // ---------- 信息数据 ----------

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

    // ---------- 仪表地址 ----------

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

    // ---------- 画面与传输 ----------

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
                // 只写配置：正在跑的投屏仍用启动时的预设，下次开始投屏生效。
                // 控制台的模拟窗比例在返回时由它自己重新量。
                Prefs.setCastPreset(preset)
                // 换分辨率后帧率挡位跟着变（七寸有 25，五寸没有）：
                // 把存着的值夹回这块屏支持的档再重画，免得留一个选不中的状态
                Prefs.setCastFps(Prefs.castFps())
                renderFpsOptions()
            }
        }
        if (groupPreset.checkedRadioButtonId == -1) buttons.firstOrNull()?.isChecked = true
    }

    // ---------- 帧率 / 码流 ----------

    /**
     * 帧率选项。挡位来自当前分辨率的 [CastPreset.fpsOptions]，
     * 所以换分辨率时这个列表要重画一次（见 [setupPresets]）。
     *
     * 全是固定档，没有滑块：帧率是编码器的硬参数，只有那几个值和仪表对得上，
     * 中间值（比如 18）既不对齐仪表解码节奏，也没法验证，给了只会让人以为能调。
     */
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
            // 先摘掉监听：下面要改 isChecked，不摘会当成用户点了它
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

    // ---------- 投屏画面（CarLife） ----------

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
