package com.lockphone.audit

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 邮件正文拼装，纯逻辑无 Android 依赖，便于单测。 */
object AuditFormatter {
    private val TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
    private const val MAX_DETAIL_LINES = 60

    private fun time(ts: Long, zone: ZoneId): String =
        TIME_FMT.format(Instant.ofEpochMilli(ts).atZone(zone))

    /** 紧急告警：逐条列出，最多 MAX_DETAIL_LINES 条 */
    fun urgentBody(events: List<AuditEvent>, zone: ZoneId): String = buildString {
        appendLine("检测到 ${events.size} 条需要注意的事件：")
        appendLine()
        events.takeLast(MAX_DETAIL_LINES).forEach { e ->
            append("· ").append(time(e.timestampMillis, zone)).append("  ").append(e.type.label)
            if (e.detail.isNotBlank()) append("（").append(e.detail).append("）")
            appendLine()
        }
        if (events.size > MAX_DETAIL_LINES) {
            appendLine()
            appendLine("（另有 ${events.size - MAX_DETAIL_LINES} 条较早事件已省略）")
        }
    }

    fun urgentSubject(events: List<AuditEvent>): String {
        val first = events.firstOrNull()?.type?.label ?: "异常"
        return if (events.size > 1) "[手机管控告警] $first 等 ${events.size} 条" else "[手机管控告警] $first"
    }

    /**
     * 每日汇总：使用报告（各应用用时/限额）+ 事件统计（按类型计数）+ 需注意事件明细。
     * usedSeconds/quotaMinutes 用包名→值，labels 提供包名→应用名。
     */
    fun dailyBody(
        dateLabel: String,
        events: List<AuditEvent>,
        usedSeconds: Map<String, Int>,
        quotaMinutes: Map<String, Int>,
        labels: Map<String, String>,
        zone: ZoneId,
    ): String = buildString {
        appendLine("== $dateLabel 使用报告 ==")
        appendLine()
        if (usedSeconds.isEmpty()) {
            appendLine("今日没有产生受限应用的使用记录。")
        } else {
            usedSeconds.entries
                .sortedByDescending { it.value }
                .forEach { (pkg, sec) ->
                    val name = labels[pkg] ?: pkg
                    val quota = quotaMinutes[pkg]
                    append("· ").append(name).append("  ").append(sec / 60).append(" 分钟")
                    if (quota != null) append(" / 限额 ").append(quota).append(" 分钟")
                    appendLine()
                }
        }
        appendLine()
        appendLine("== 事件统计 ==")
        appendLine()
        if (events.isEmpty()) {
            appendLine("今日无异常事件。")
        } else {
            events.groupingBy { it.type }.eachCount()
                .entries.sortedByDescending { it.value }
                .forEach { (type, count) ->
                    append("· ").append(type.label).append("：").append(count).append(" 次").appendLine()
                }
            val notable = events.filter { it.type.urgent || it.type == AuditType.PIN_FAILURE }
            if (notable.isNotEmpty()) {
                appendLine()
                appendLine("== 需要注意的事件 ==")
                appendLine()
                notable.takeLast(MAX_DETAIL_LINES).forEach { e ->
                    append("· ").append(time(e.timestampMillis, zone)).append("  ").append(e.type.label)
                    if (e.detail.isNotBlank()) append("（").append(e.detail).append("）")
                    appendLine()
                }
            }
        }
    }
}
