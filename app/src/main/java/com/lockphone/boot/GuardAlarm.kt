package com.lockphone.boot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lockphone.time.TimeGuardService

/**
 * 防冻结心跳：vivo 智能冻结会把守护进程连 tick 循环一起停掉（服务记录还在、外表正常），
 * 计时/清扫全部静默失效。精确闹钟送达时系统会解冻目标进程，借此每 5 分钟把服务拉活一次，
 * 作为守护循环的硬兜底；闹钟在 onReceive 里递归重排形成链。
 */
object GuardAlarm {
    const val INTERVAL_MS = 5 * 60_000L
    private const val REQUEST_CODE = 4001

    /**
     * 排定下一发心跳。幂等（`FLAG_UPDATE_CURRENT` 覆盖同一 PendingIntent），可以随便重复调用。
     *
     * 用 `ELAPSED_REALTIME_WAKEUP` 而不是 `RTC_WAKEUP`：RTC 排的是绝对墙钟时刻，
     * 时钟回拨 N 小时就把这一发心跳推迟 N 小时 + 5 分钟，而链条是自递归的——
     * 迟到期间没有任何东西能重排它。开机计时不受任何时钟调整影响。
     */
    fun schedule(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, GuardAlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            am.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                android.os.SystemClock.elapsedRealtime() + INTERVAL_MS,
                pi,
            )
        }.onFailure { android.util.Log.w("GuardAlarm", "心跳闹钟排定失败", it) }
    }
}

class GuardAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // startForegroundService 幂等：服务活着等于空操作，被冻结/被杀则重新拉起。
        // 音量守护必须一起拉：它只由 MainActivity 的 LaunchedEffect(screen) 启动，
        // 而进入锁定桌面后 screen 不再变化（踢回只递增 resumeTick），被 vivo 冻结后
        // 除重启手机或家长进出设置页外永不重启——媒体音量 clamp 会静默失效。
        runCatching {
            context.startForegroundService(Intent(context, TimeGuardService::class.java))
        }
        runCatching {
            context.startForegroundService(
                Intent(context, com.lockphone.audio.VolumeGuardService::class.java),
            )
        }
        GuardAlarm.schedule(context)
    }
}
