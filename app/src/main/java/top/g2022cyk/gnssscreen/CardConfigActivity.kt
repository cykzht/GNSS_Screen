package top.g2022cyk.gnssscreen

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import top.g2022cyk.gnssscreen.cards.CardHub
import top.g2022cyk.gnssscreen.cards.CardId
import top.g2022cyk.gnssscreen.notify.CardNotifyService

/**
 * 「多功能卡片」的详细配置。
 *
 * 分三段：**读取设备通知**（权限 + 监听是否真的连上）、
 * **触摸控制**（全屏预览 / 省电锁屏上的手势盲操）、
 * 以及卡片本身的**已添加 / 未添加**（顺序即翻页顺序，用 ▲ ▼ 调）。
 * 没有用拖拽：这块界面主要在手机上、骑车前后各点两下，上下移动按钮比长按拖动更准，
 * 也不用引额外的库。
 *
 * 顶部的权限块很关键——「读取设备通知」是**一个**权限同时管两件事：
 * 音乐卡靠它拿 `MediaSessionManager` 的会话列表，消息卡靠它收通知。
 * 但「授权」和「真的连上」是两回事：系统没把监听器绑上来时，音乐照样能读、
 * 微信一条也收不到。所以这里单独显示连接状态，点一下可以请系统重绑。
 */
class CardConfigActivity : AppCompatActivity() {

    private lateinit var boxAdded: LinearLayout
    private lateinit var boxPending: LinearLayout
    private lateinit var tvAccessState: TextView
    private lateinit var btnAccess: TextView
    private lateinit var tvListener: TextView
    private lateinit var switchTouch: SwitchMaterial
    private lateinit var switchTouchSleep: SwitchMaterial
    private lateinit var boxTouchSleep: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_card_config)

        boxAdded = findViewById(R.id.boxAdded)
        boxPending = findViewById(R.id.boxPending)
        tvAccessState = findViewById(R.id.tvAccessState)
        btnAccess = findViewById(R.id.btnAccess)
        tvListener = findViewById(R.id.tvListener)
        switchTouch = findViewById(R.id.switchTouch)
        switchTouchSleep = findViewById(R.id.switchTouchSleep)
        boxTouchSleep = findViewById(R.id.boxTouchSleep)

        // 全屏边到边之后内容会钻到状态栏底下，撑一下内边距
        findViewById<android.widget.ScrollView>(R.id.scrollConfig).applySystemBarInsets()

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        btnAccess.setOnClickListener { CardNotifyService.openSettings(this) }
        // 掉线时这是最直接的补救：先请系统重绑，不成再把人送到开关那儿去
        tvListener.setOnClickListener { fixListener() }

        setupTouch()
    }

    /**
     * 「消息监听」这一行点下去做的事。
     *
     * 只是请系统重绑一次（`requestRebind`）。多数情况下几秒内就会连上；
     * 少数 ROM（MIUI / HyperOS 装完包之后）会一直拒绝绑定，日志里是
     * `AutStart Unable to bind notification listener`，这时候只有让系统重新走一遍
     * 启动流程才行 —— 把它写成提示，比把人甩到一个帮不上忙的设置页强。
     */
    private fun fixListener() {
        if (!CardNotifyService.isGranted(this)) {
            CardNotifyService.openSettings(this)
            return
        }
        if (CardNotifyService.isConnected) return

        CardNotifyService.reconnect(this, "配置页")
        tvListener.text = getString(R.string.cards_listen_wait)
        tvListener.setTextColor(Color.parseColor("#FFB74D"))
        tvListener.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (CardNotifyService.isConnected) {
                renderListener()
            } else {
                tvListener.text = getString(R.string.cards_listen_stuck)
                tvListener.setTextColor(Color.parseColor("#FFB74D"))
            }
        }, 6_000L)
    }

    /**
     * 两个触摸开关。
     *
     * 第二个只在第一个打开时显示，状态同样**一直存着**：关掉主开关只是隐藏、不清零。
     *
     * 存储和生效是分开的：这里只写 Prefs，页面各自在读手势的那一刻现取，
     * 所以改完不用重启、也不影响正在跑的投屏。
     *
     * 每次「关 → 开」都弹一次教学页：手势全是盲操，光看一行说明记不住；
     * 但只在打开的那一下弹，不是每次进页面都弹——记住了的人不该被反复打断。
     */
    private fun setupTouch() {
        switchTouch.isChecked = Prefs.touchControl()
        switchTouchSleep.isChecked = Prefs.touchSleep()
        boxTouchSleep.visibility = if (switchTouch.isChecked) View.VISIBLE else View.GONE

        switchTouch.setOnCheckedChangeListener { _, checked ->
            Prefs.setTouchControl(checked)
            boxTouchSleep.visibility = if (checked) View.VISIBLE else View.GONE
            if (checked) startActivity(Intent(this, TouchLearnActivity::class.java))
        }
        switchTouchSleep.setOnCheckedChangeListener { _, checked ->
            Prefs.setTouchSleep(checked)
            if (checked) startActivity(Intent(this, SleepLearnActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        // 授权状态可能刚在系统设置里改过，回来一定要重画
        renderAccess()
        renderListener()
        renderLists()
        // 系统绑定监听器要几秒；没绑上就请它重绑一次，避免「授权了却收不到」
        CardNotifyService.ensureBound(this, "配置页")
        tvListener.postDelayed({ renderListener() }, 2_500L)
    }

    private fun renderAccess() {
        val granted = CardNotifyService.isGranted(this)
        tvAccessState.text = getString(
            if (granted) R.string.cards_access_ok else R.string.cards_access_denied
        )
        tvAccessState.setTextColor(Color.parseColor(if (granted) "#35E0A1" else "#FFB74D"))
        btnAccess.visibility = if (granted) View.GONE else View.VISIBLE
    }

    /**
     * 监听器的真实连接状态。
     *
     * 三种情况要分开说：没授权 / 授权了但没连上 / 已连上。
     * 中间那种是「音乐能读、微信收不到」的元凶，必须让用户看见并能一键补救。
     */
    private fun renderListener() {
        val granted = CardNotifyService.isGranted(this)
        val connected = CardNotifyService.isConnected
        tvListener.text = when {
            !granted -> getString(R.string.cards_listen_none)
            connected -> getString(R.string.cards_listen_ok)
            else -> getString(R.string.cards_listen_dead)
        }
        tvListener.setTextColor(Color.parseColor(if (granted && connected) "#35E0A1" else "#FFB74D"))
    }

    private fun renderLists() {
        val added = CardId.parse(Prefs.cardOrder())
        val pending = CardId.entries.filter { it !in added }
        buildRows(boxAdded, added, isAdded = true)
        buildRows(boxPending, pending, isAdded = false)
    }

    private fun buildRows(box: LinearLayout, ids: List<CardId>, isAdded: Boolean) {
        box.removeAllViews()
        if (ids.isEmpty()) {
            box.addView(caption(getString(if (isAdded) R.string.cards_none_added else R.string.cards_none_pending)))
            return
        }

        ids.forEachIndexed { index, id ->
            val row = LayoutInflater.from(this).inflate(R.layout.item_card_row, box, false)
            row.findViewById<TextView>(R.id.tvName).text = getString(nameRes(id))
            row.findViewById<TextView>(R.id.tvDesc).text = getString(descRes(id))

            val up = row.findViewById<TextView>(R.id.btnUp)
            val down = row.findViewById<TextView>(R.id.btnDown)
            val action = row.findViewById<TextView>(R.id.btnAction)
            val detail = row.findViewById<TextView>(R.id.btnDetail)

            up.visibility = if (isAdded) View.VISIBLE else View.GONE
            down.visibility = if (isAdded) View.VISIBLE else View.GONE
            detail.visibility = if (isAdded && id == CardId.MESSAGE) View.VISIBLE else View.GONE

            up.alpha = if (index == 0) 0.35f else 1f
            down.alpha = if (index == ids.lastIndex) 0.35f else 1f
            up.setOnClickListener { if (index > 0) move(ids, index, index - 1) }
            down.setOnClickListener { if (index < ids.lastIndex) move(ids, index, index + 1) }

            if (isAdded) {
                action.text = getString(R.string.cards_remove)
                action.setOnClickListener { commit(ids - id) }
                detail.setOnClickListener {
                    startActivity(Intent(this, MessageConfigActivity::class.java))
                }
            } else {
                action.text = getString(R.string.cards_add)
                // 「未添加」这一段拿的是候选列表，加进去要落到**已添加**那一段的末尾
                action.setOnClickListener {
                    commit(CardId.parse(Prefs.cardOrder()) + id)
                }
            }

            box.addView(row)
        }
    }

    private fun move(ids: List<CardId>, from: Int, to: Int) {
        val list = ids.toMutableList()
        val item = list.removeAt(from)
        list.add(to, item)
        commit(list)
    }

    /**
     * 写盘 + 让正在跑的东西立刻跟上。
     *
     * 同一进程里 [CardHub.reload] 就够了（投屏线程下一帧就会按新顺序画）；
     * 卡片总开关的启停才需要惊动投屏服务，那个在控制台里处理。
     */
    private fun commit(ids: List<CardId>) {
        Prefs.setCardOrder(ids.map { it.name })
        CardHub.reload()
        DashHub.refresh()
        renderLists()
    }

    private fun caption(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#6E7472"))
        textSize = 12f
        setPadding(0, 8, 0, 8)
    }

    private fun nameRes(id: CardId): Int = when (id) {
        CardId.MUSIC -> R.string.card_music
        CardId.MESSAGE -> R.string.card_message
    }

    private fun descRes(id: CardId): Int = when (id) {
        CardId.MUSIC -> R.string.card_music_desc
        CardId.MESSAGE -> R.string.card_message_desc
    }
}
