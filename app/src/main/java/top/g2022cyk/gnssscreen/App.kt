package top.g2022cyk.gnssscreen

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.appcompat.app.AppCompatDelegate

/**
 * 进程级状态：
 * 1. 初始化配置 / 里程 / 蓝牙扫描；
 * 2. 用 Activity 计数驱动 BLE 扫描的生命周期——页面之间互相跳转时不会断扫；
 * 3. 固定浅色：控制台始终是白底，避免某些 OEM 跟着系统深色模式把界面染黑。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()

        Prefs.init(this)
        TripTracker.load()
        BatteryBle.init(this)
        // 连接型保护板（嘉佰达 / 极空 / 蚂蚁 / 达锂 / 彦阳）：进程起来就把连接接上。
        // 投屏是在后台跑的，界面不一定在，所以不能等某个页面 onResume 才连。
        // 但**没同意须知之前不连**：连上就等于开始读电池数据了，见 onNoticeAccepted()。
        if (Prefs.noticeAccepted()) BmsGatt.restore(this)

        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                started++
                if (started == 1) {
                    // 前台要「连续 + 无过滤」才能看见附近所有设备（绑定电池要用）
                    BatteryBle.setForeground(true)
                    BatteryBle.acquire(FOREGROUND_TOKEN)
                }
            }

            override fun onActivityStopped(activity: Activity) {
                started--
                if (started <= 0) {
                    started = 0
                    TripTracker.flush()
                    // 先交还前台凭据（若投屏服务还占着 token，扫描不会停），
                    // 再切后台口径：无过滤扫描熄屏会被系统掐掉，必须换成「窗口 + 过滤」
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

    /**
     * 用户在须知页点了「同意并继续」。
     *
     * 本工程不含任何统计 SDK，这里只补一件"同意后才能做的事"：恢复电池保护板连接
     * （启动时因为还没同意，被跳过了）。
     */
    open fun onNoticeAccepted() {
        BmsGatt.restore(this)
    }

    companion object {
        private const val FOREGROUND_TOKEN = "app-foreground"
        private var started = 0
    }
}
