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
    private const val INTERVAL_MS = 5 * 60_000L
    private const val REQUEST_CODE = 4001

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
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + INTERVAL_MS,
                pi,
            )
        }.onFailure { android.util.Log.w("GuardAlarm", "心跳闹钟排定失败", it) }
    }
}

class GuardAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // startForegroundService 幂等：服务活着等于空操作，被冻结/被杀则重新拉起
        runCatching {
            context.startForegroundService(Intent(context, TimeGuardService::class.java))
        }
        GuardAlarm.schedule(context)
    }
}
