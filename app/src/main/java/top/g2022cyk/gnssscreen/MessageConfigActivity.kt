package top.g2022cyk.gnssscreen

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.google.android.material.switchmaterial.SwitchMaterial
import top.g2022cyk.gnssscreen.notify.CardNotifyService

class MessageConfigActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_message_config)

        findViewById<android.widget.ScrollView>(R.id.scrollMsg).applySystemBarInsets()

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        val switchWechat = findViewById<SwitchMaterial>(R.id.switchWechat)
        val switchPin = findViewById<SwitchMaterial>(R.id.switchPin)

        switchWechat.isChecked = CardNotifyService.WECHAT in Prefs.messageApps()
        switchWechat.setOnCheckedChangeListener { _, checked ->
            val apps = Prefs.messageApps().toMutableSet()
            if (checked) apps.add(CardNotifyService.WECHAT) else apps.remove(CardNotifyService.WECHAT)
            Prefs.setMessageApps(apps)
        }

        switchPin.isChecked = Prefs.messagePin()
        switchPin.setOnCheckedChangeListener { _, checked -> Prefs.setMessagePin(checked) }
    }

    override fun onResume() {
        super.onResume()
        val granted = CardNotifyService.isGranted(this)
        findViewById<TextView>(R.id.tvAccess).visibility = if (granted) View.GONE else View.VISIBLE
    }
}
