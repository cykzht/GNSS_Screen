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

/**
 * 通知监听服务。身兼两职：
 *
 * 1. **给卡片读消息**：把微信的通知抓下来塞进 [MessageStore]（只在内存里，退出即散）；
 * 2. **给音乐卡开后门**：`MediaSessionManager.getActiveSessions()` 只认「持有通知使用权的
 *    监听器」，没有这个服务就拿不到别的 App 的播放状态与控制句柄。
 *
 * 之所以合成一个服务：系统里一个 App 只会有一个通知监听器，拆不出来的。
 *
 * ## 「授权了」不等于「连上了」
 *
 * `enabled_notification_listeners` 里挂着本组件，只代表用户在设置里点了允许；
 * 真正收通知要靠系统把监听器 **bind 到这个进程** 并回调 [onListenerConnected]。
 * 两者可以不一致：
 *
 * - `MediaSessionManager.getActiveSessions()` 只看设置里的授权记录 → 音乐照样能读；
 * - `onNotificationPosted` 需要活的绑定 → 微信一条也收不到。
 *
 * 这就是「音乐正常、微信只有刚授权时能收到」的原因：刚授权时进程是热的前台进程，
 * 系统立刻绑上了；之后进程被杀 / 被 ROM 冻过，重开 App 时系统未必立刻重绑。
 *
 * 所以这里做三件事：
 * 1. 用 [isConnected] 把真实连接状态暴露给设置页，让用户看得见；
 * 2. 没连上时主动 `requestRebind()`，请系统重绑（[ensureBound]）；
 * 3. 每次连上都从 [activeNotifications] **补录**一遍已有通知 ——
 *    掉线期间来的消息不会因为回调丢了就彻底消失。
 */
class CardNotifyService : NotificationListenerService() {

    companion object {
        private const val TAG = "CardNotifyService"

        /** 微信包名。列表里目前只有它，加新应用时这里加常量、设置页加一行。 */
        const val WECHAT = "com.tencent.mm"

        /** 补录时最多往回捞几条，避免一次把 30 条的队列灌满。 */
        private const val SEED_MAX = 12

        /** 连接状态：只有系统真的绑上来过、而且没断开，才是 true。 */
        @Volatile
        var isConnected: Boolean = false
            private set

        /** 最近一次真正收到新消息的时间（补录不算），配置页用它说明"监听确实在工作"。 */
        @Volatile
        var lastMessageAt: Long = 0L
            private set

        /**
         * 已经进过队列的通知指纹。
         *
         * 主键里带 `postTime`：同一条通知被系统重复回调（重连后补录、内容更新）不会重复入栈，
         * 而「同样的内容过一会儿又发一次」是新的 postTime，会正常进队。
         */
        private val seen = HashSet<String>()

        fun component(context: Context): ComponentName =
            ComponentName(context, CardNotifyService::class.java)

        /** 是否已授予「读取设备通知」权限。 */
        fun isGranted(context: Context): Boolean = runCatching {
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        }.getOrDefault(false)

        /**
         * 请系统重新绑定监听器。
         *
         * 这是官方给的正规入口（API 24+），比自己反复开关设置项温和得多，
         * 也不会把用户刚给的授权弄丢。
         */
        fun reconnect(context: Context, label: String) {
            if (!isGranted(context)) return
            val result = runCatching { requestRebind(component(context)) }
            Log.i(
                TAG,
                if (result.isSuccess) "已请求系统重绑通知监听（$label）"
                else "请求重绑失败（$label）：${result.exceptionOrNull()?.javaClass?.simpleName}"
            )
        }

        /**
         * 回到前台时确认一次连接。
         *
         * 系统绑监听器要几秒，太早判断会误报；所以除了立刻要一次，3 秒后还没连上再要一次。
         * 已经连着就什么都不做 —— 免得把正常工作的监听器反复重绑。
         */
        fun ensureBound(context: Context, label: String) {
            if (!isGranted(context)) return
            if (isConnected) return
            reconnect(context, label)
            val app = context.applicationContext
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isConnected && isGranted(app)) reconnect(app, "$label·重试")
            }, 3_000L)
        }

        /**
         * 跳到系统的「通知使用权」列表。
         *
         * 这里**故意不**先试 `ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS`：
         * MIUI / HyperOS 会把它解析成「应用的通知权限」页（只有几个渠道开关），
         * 里面根本没有那个总的「允许通知使用权」开关，用户会一头雾水。
         * 列表页在原生和 MIUI 上都是稳的，点进本应用就能开关。
         */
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

    /**
     * 把当前还挂在通知栏里的消息补录进来。
     *
     * 掉线期间来的微信不会触发回调（那正是"收不到"的时刻），但通知本身还在系统里，
     * 连上这一刻捞一遍就能把它们补回卡片：按时间从旧到新推，最新的自然停在列表最前面。
     *
     * 补录不抢焦点（[CardHub.onMessageArrived] 传 false）：用户可能正在看音乐卡。
     */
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

    /**
     * 过滤 + 入队。返回是否真的进了队列。
     *
     * @param seed 补录模式：不记「最近收到时间」、不抢焦点，其余过滤规则和实时消息完全一致。
     */
    private fun consume(sbn: StatusBarNotification, seed: Boolean): Boolean {
        // 自己的前台服务通知不要
        if (sbn.packageName == packageName) return false
        if (sbn.packageName !in Prefs.messageApps()) return false

        val notification = sbn.notification ?: return false
        // 常驻通知（正在播放、下载中）与组摘要不是「消息」，抓进来会污染历史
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
            // 长期跑下去不至于无限涨；清空后最多少量重复，不影响正确性
            if (seen.size > 400) seen.clear()
        }

        // 顺手把对方 App 的图标记下来：卡片上的小图标就是它，比查包名可靠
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
