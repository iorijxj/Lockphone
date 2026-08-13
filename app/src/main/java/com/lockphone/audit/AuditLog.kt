package com.lockphone.audit

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.auditStore by preferencesDataStore(name = "lockphone_audit")

/**
 * 审计事件持久化。与主配置分库，避免高频写入拖累守护的配置读取。
 * 容量上限 MAX_EVENTS 条，超出丢弃最早的；同类型同详情在 DEDUP_WINDOW_MS 内只记一条，
 * 防止每 30 秒一次的强杀之类把日志刷爆。
 */
class AuditLog(private val context: Context) {
    private object Keys {
        val EVENTS = stringPreferencesKey("events")
        val LAST_URGENT_SENT_AT = longPreferencesKey("last_urgent_sent_at")
        val URGENT_SENT_UP_TO = longPreferencesKey("urgent_sent_up_to")
        val LAST_DAILY_SENT_DATE = stringPreferencesKey("last_daily_sent_date")
    }

    suspend fun record(type: AuditType, detail: String = "", nowMillis: Long = System.currentTimeMillis()) {
        val clean = detail.replace('|', '/').replace('\n', ' ').take(MAX_DETAIL_LEN)
        context.auditStore.edit { prefs ->
            val existing = decode(prefs[Keys.EVENTS])
            // 去重键含 detail：只按类型去重会吞掉可见性——孩子 5 分钟内连开 5 个不同的
            // 非白名单应用，只留下第一条 SETTINGS_BLOCKED，家长在 21 点汇总里看不到他到底
            // 试了什么，而这类事件 urgent=false，那条记录就是唯一信息源。
            // 写放大仍被窗口挡住：强杀类事件的 detail 组合在数分钟内是稳定的，同 key 只记一条。
            val duplicate = existing.lastOrNull { it.type == type && it.detail == clean }
                ?.let { nowMillis - it.timestampMillis < DEDUP_WINDOW_MS } ?: false
            if (duplicate) return@edit
            val updated = (existing + AuditEvent(nowMillis, type, clean)).takeLast(MAX_EVENTS)
            prefs[Keys.EVENTS] = updated.joinToString("\n") { it.encode() }
        }
    }

    suspend fun all(): List<AuditEvent> = decode(context.auditStore.data.first()[Keys.EVENTS])

    /** 尚未通过紧急邮件发出的 urgent 事件 */
    suspend fun pendingUrgent(): List<AuditEvent> {
        val prefs = context.auditStore.data.first()
        val sentUpTo = prefs[Keys.URGENT_SENT_UP_TO] ?: 0L
        return decode(prefs[Keys.EVENTS]).filter { it.type.urgent && it.timestampMillis > sentUpTo }
    }

    suspend fun lastUrgentSentAt(): Long =
        context.auditStore.data.first()[Keys.LAST_URGENT_SENT_AT] ?: 0L

    suspend fun markUrgentSent(upToMillis: Long, nowMillis: Long) {
        context.auditStore.edit {
            it[Keys.URGENT_SENT_UP_TO] = upToMillis
            it[Keys.LAST_URGENT_SENT_AT] = nowMillis
        }
    }

    suspend fun lastDailySentDate(): String =
        context.auditStore.data.first()[Keys.LAST_DAILY_SENT_DATE] ?: ""

    suspend fun markDailySent(date: String) {
        context.auditStore.edit { it[Keys.LAST_DAILY_SENT_DATE] = date }
    }

    /** 汇总发出后清掉已覆盖的事件，控制存储体积 */
    suspend fun pruneBefore(cutoffMillis: Long) {
        context.auditStore.edit { prefs ->
            val kept = decode(prefs[Keys.EVENTS]).filter { it.timestampMillis >= cutoffMillis }
            prefs[Keys.EVENTS] = kept.joinToString("\n") { it.encode() }
        }
    }

    private fun decode(raw: String?): List<AuditEvent> =
        raw?.lineSequence()?.filter { it.isNotBlank() }?.mapNotNull { AuditEvent.decode(it) }?.toList()
            ?: emptyList()

    companion object {
        private const val MAX_EVENTS = 500
        private const val MAX_DETAIL_LEN = 120
        private const val DEDUP_WINDOW_MS = 5 * 60_000L
    }
}
