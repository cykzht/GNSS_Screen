package top.g2022cyk.gnssscreen

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate

class App : Application() {

    override fun onCreate() {
        super.onCreate()

        Prefs.init(this)
        TripTracker.load()
        BatteryBle.init(this)
        if (Prefs.noticeAccepted()) BmsGatt.restore(this)

        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                started++
                if (started == 1) {
                    BatteryBle.setForeground(true)
                    BatteryBle.acquire(FOREGROUND_TOKEN)
                }
            }

            override fun onActivityStopped(activity: Activity) {
                started--
                if (started <= 0) {
                    started = 0
                    TripTracker.flush()
                    BatteryBle.release(FOREGROUND_TOKEN)
                    BatteryBle.setForeground(false)
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    open fun onNoticeAccepted() {
        BmsGatt.restore(this)
    }

    companion object {
        private const val FOREGROUND_TOKEN = "app-foreground"
        private var started = 0
    }
}
