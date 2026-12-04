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

        findViewById<android.widget.ScrollView>(R.id.scrollConfig).applySystemBarInsets()

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        btnAccess.setOnClickListener { CardNotifyService.openSettings(this) }
        tvListener.setOnClickListener { fixListener() }

        setupTouch()
    }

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
        renderAccess()
        renderListener()
        renderLists()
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
