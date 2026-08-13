package com.lockphone.mail

import android.content.Context
import com.lockphone.audit.AuditFormatter
import com.lockphone.audit.AuditLog
import com.lockphone.data.SettingsRepository
import com.lockphone.time.appLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 邮件调度：紧急事件合并限流后立即发，每日固定时刻发汇总。
 * 由守护 tick 驱动（无需额外定时器），发送走 IO 线程且失败不抛——
 * 网络不通时事件留在日志里，下次 tick 重试，不能让守护循环受影响。
 */
class ReportDispatcher(
    private val context: Context,
    private val repo: SettingsRepository,
    private val audit: AuditLog,
) {
    suspend fun dispatch(nowMillis: Long, zone: ZoneId) {
        val config = repo.mailConfigNow()
        if (!config.usable) return
        sendUrgentIfDue(config, nowMillis, zone)
        sendDailyIfDue(config, nowMillis, zone)
    }

    private suspend fun sendUrgentIfDue(config: MailConfig, now: Long, zone: ZoneId) {
        val pending = audit.pendingUrgent()
        if (pending.isEmpty()) return
        // 合并窗口：首个紧急事件后等一会儿再发，把同一波连锁事件并进一封；
        // 同时限流，避免反复触发把 163 的发信频率打爆
        val newest = pending.maxOf { it.timestampMillis }
        val oldest = pending.minOf { it.timestampMillis }
        if (now - oldest < MERGE_WINDOW_MS) return
        if (now - audit.lastUrgentSentAt() < MIN_INTERVAL_MS) return

        val ok = send(config, AuditFormatter.urgentSubject(pending), AuditFormatter.urgentBody(pending, zone))
        if (ok) audit.markUrgentSent(newest, now)
    }

    private suspend fun sendDailyIfDue(config: MailConfig, now: Long, zone: ZoneId) {
        val zdt = Instant.ofEpochMilli(now).atZone(zone)
        val today = zdt.toLocalDate().toString()
        if (zdt.hour < config.dailyHour) return
        val lastSent = audit.lastDailySentDate()
        if (lastSent == today) return

        // 覆盖「上次汇总之后的全部事件」而非仅今天：设备在汇总时刻处于关机/服务未存活时，
        // 那天的事件从未进过任何一封邮件，若只取今天再 prune 就被永久删除了
        val cutoff = runCatching {
            LocalDate.parse(lastSent).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        }.getOrDefault(0L)
        val snapshot = repo.usageSnapshot()
        val events = audit.all().filter { it.timestampMillis >= cutoff }
        val labels = snapshot.used.keys.associateWith { appLabel(context, it) }
        val dateLabel = if (lastSent.isBlank() || lastSent == yesterdayOf(today)) {
            today
        } else {
            "$today（含 $lastSent 之后未发送的记录）"
        }
        val body = AuditFormatter.dailyBody(dateLabel, events, snapshot.used, snapshot.quota, labels, zone)
        val ok = send(config, "[手机管控] $today 每日汇总", body)
        if (ok) {
            audit.markDailySent(today)
            // 本封已覆盖 cutoff 之后的全部事件，可安全清掉今天 0 点以前的历史
            audit.pruneBefore(zdt.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli())
        }
    }

    private fun yesterdayOf(date: String): String =
        runCatching { LocalDate.parse(date).minusDays(1).toString() }.getOrDefault("")

    private suspend fun send(config: MailConfig, subject: String, body: String): Boolean =
        withContext(Dispatchers.IO) {
            MailSender.send(config, subject, body)
                .onFailure { android.util.Log.w(TAG, "邮件发送失败，稍后重试", it) }
                .isSuccess
        }

    companion object {
        private const val TAG = "ReportMail"
        private const val MERGE_WINDOW_MS = 60_000L
        private const val MIN_INTERVAL_MS = 10 * 60_000L
    }
}
