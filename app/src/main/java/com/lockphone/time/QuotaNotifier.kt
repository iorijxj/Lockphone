package com.lockphone.time

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.widget.Toast

/** 包名 → 应用显示名，解析失败回退包名 */
fun appLabel(context: Context, pkg: String): String =
    runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

/**
 * 受限 APP 醒目限额提醒：激活时展示「限时 X 分钟，还剩 Y 分钟」，剩余 ≤5 分钟逐档预警。
 *
 * **锁定态下通知栏被系统整个禁掉**（lock task 没开 `LOCK_TASK_FEATURE_NOTIFICATIONS`，
 * 开了就能长按通知进应用信息页强停应用），连 heads-up 都不弹，而 `areNotificationsEnabled()`
 * 仍返回 true——抑制发生在 lock task / StatusBar 层，不是通知权限层。所以原来「通知不可用时
 * 才降级 Toast」的分支永远不触发，v15 这一整套提醒实际上谁都没看到过。
 *
 * 现在改成：Toast 无条件发（锁定态下唯一必然可见的即时提示），通知照旧发一份——家长临时
 * 退出、或将来解除锁定时它是可见的，且能留在通知历史里。权限丢失那条改用常驻悬浮告警条
 * （[AlertBanner]），Toast 每 5 秒弹一次没法用。
 */
class QuotaNotifier(private val context: Context) {
    private val mgr = context.getSystemService(NotificationManager::class.java)
    private val banner = com.lockphone.ui.AlertBanner(context)

    init {
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "限额提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
            },
        )
    }

    fun notifyActivated(pkg: String, quotaMinutes: Int, remainingMinutes: Int) {
        show(pkg, "「${appLabel(context, pkg)}」限时 $quotaMinutes 分钟", "今天还剩 $remainingMinutes 分钟可用")
    }

    fun notifyWarning(pkg: String, remainingMinutes: Int) {
        show(pkg, "「${appLabel(context, pkg)}」只剩 $remainingMinutes 分钟了", "时间到会自动锁定，请尽快收尾")
    }

    /** 惩罚模式常驻告警：使用情况访问权限被关期间常显，恢复授权后取消 */
    fun notifyPermissionLost() {
        banner.show("⚠ 使用情况访问权限被关闭，受限应用已全部锁定，重新授权后自动恢复")
        if (!mgr.areNotificationsEnabled()) return
        val notif = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle("使用情况访问权限被关闭")
            .setContentText("受限应用已全部锁定，重新授权后自动恢复")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setColor(ALERT_COLOR)
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .build()
        mgr.notify(PERMISSION_TAG, NOTIF_ID, notif)
    }

    fun cancelPermissionLost() {
        banner.show(null)
        mgr.cancel(PERMISSION_TAG, NOTIF_ID)
    }

    private fun show(pkg: String, title: String, text: String) {
        // Toast 无条件发：锁定态下通知栏被禁，这是唯一必然可见的路径（见类注释）
        Toast.makeText(context, "$title，$text", Toast.LENGTH_LONG).show()
        if (!mgr.areNotificationsEnabled()) return
        val notif = Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setColor(ALERT_COLOR)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .build()
        // tag=完整包名（天然唯一）+ 固定 id → 同应用覆盖更新，不同应用互不影响
        mgr.notify(pkg, NOTIF_ID, notif)
    }

    companion object {
        private const val CHANNEL_ID = "quota_alert"
        private const val NOTIF_ID = 3001
        private const val PERMISSION_TAG = "usage_access_lost"
        private const val ALERT_COLOR = 0xFFFF3B30.toInt()
    }
}
