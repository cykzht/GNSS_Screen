package top.g2022cyk.gnssscreen.notify

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import top.g2022cyk.gnssscreen.Prefs
import top.g2022cyk.gnssscreen.cards.CardHub
import top.g2022cyk.gnssscreen.cards.MessageStore

class CardNotifyService : NotificationListenerService() {

    companion object {
        private const val TAG = "CardNotifyService"

        const val WECHAT = "com.tencent.mm"

        private const val SEED_MAX = 12

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var lastMessageAt: Long = 0L
            private set

        private val seen = HashSet<String>()

        fun component(context: Context): ComponentName =
            ComponentName(context, CardNotifyService::class.java)

        fun isGranted(context: Context): Boolean = runCatching {
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        }.getOrDefault(false)

        fun reconnect(context: Context, label: String) {
            if (!isGranted(context)) return
            val result = runCatching { requestRebind(component(context)) }
            Log.i(
                TAG,
                if (result.isSuccess) "已请求系统重绑通知监听（$label）"
                else "请求重绑失败（$label）：${result.exceptionOrNull()?.javaClass?.simpleName}"
            )
        }

        fun ensureBound(context: Context, label: String) {
            if (!isGranted(context)) return
            if (isConnected) return
            reconnect(context, label)
            val app = context.applicationContext
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isConnected && isGranted(app)) reconnect(app, "$label·重试")
            }, 3_000L)
        }

        fun openSettings(context: Context) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure { Log.w(TAG, "打不开通知使用权页面", it) }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        Log.i(TAG, "通知监听已连接")
        seedFromActive()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        isConnected = false
        Log.i(TAG, "通知监听已断开")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sbn = sbn ?: return
        if (!consume(sbn, seed = false)) return
        lastMessageAt = System.currentTimeMillis()
        CardHub.onMessageArrived(Prefs.messagePin())
    }

    private fun seedFromActive() {
        if (Prefs.messageApps().isEmpty()) return
        val active = runCatching { activeNotifications }.getOrNull() ?: return
        val picked = active
            .filter { it.packageName != packageName }
            .sortedBy { it.postTime }
            .takeLast(SEED_MAX)
        var added = 0
        picked.forEach { if (consume(it, seed = true)) added++ }
        if (added > 0) {
            Log.i(TAG, "补录已有通知 $added 条")
            CardHub.onMessageArrived(pin = false)
        }
    }

    private fun consume(sbn: StatusBarNotification, seed: Boolean): Boolean {
        if (sbn.packageName == packageName) return false
        if (sbn.packageName !in Prefs.messageApps()) return false

        val notification = sbn.notification ?: return false
        val flags = notification.flags
        if (flags and Notification.FLAG_ONGOING_EVENT != 0) return false
        if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return false

        val extras = notification.extras ?: return false
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val body = (
            extras.getCharSequence(Notification.EXTRA_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)
            )?.toString()?.trim().orEmpty()
        if (sender.isEmpty() && body.isEmpty()) return false

        val senderName = sender.ifEmpty { "微信" }
        val key = "${sbn.packageName}#${sbn.key}#${senderName}#$body"
        synchronized(seen) {
            if (!seen.add(key)) return false
            if (seen.size > 400) seen.clear()
        }

        NotifyIcons.remember(sbn.packageName, notification.smallIcon, this)

        val added = MessageStore.push(
            pkg = sbn.packageName,
            sender = senderName,
            text = body,
        )
        if (added && !seed) {
            Log.i(TAG, "收到消息：$senderName / ${body.take(20)}")
        }
        return added
    }
}
