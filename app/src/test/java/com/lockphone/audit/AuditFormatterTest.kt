package com.lockphone.audit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AuditFormatterTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun at(hour: Int, minute: Int): Long =
        ZonedDateTime.of(2026, 8, 13, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun `事件编解码往返一致`() {
        val e = AuditEvent(at(10, 30), AuditType.PIN_FAILURE, "第 3 次")
        assertEquals(e, AuditEvent.decode(e.encode()))
    }

    @Test
    fun `详情含分隔符时解码不串位`() {
        val decoded = AuditEvent.decode("${at(10, 0)}|POLICE_KILL|抖音|额外")
        assertEquals(AuditType.POLICE_KILL, decoded?.type)
        assertEquals("抖音|额外", decoded?.detail)
    }

    @Test
    fun `非法行解码返回 null`() {
        assertEquals(null, AuditEvent.decode("garbage"))
        assertEquals(null, AuditEvent.decode("abc|PIN_FAILURE|x"))
        assertEquals(null, AuditEvent.decode("123|NOT_A_TYPE|x"))
    }

    @Test
    fun `紧急标题单条与多条`() {
        val one = listOf(AuditEvent(at(9, 0), AuditType.USAGE_ACCESS_LOST))
        assertTrue(AuditFormatter.urgentSubject(one).contains("使用情况访问权限被关闭"))
        val many = one + AuditEvent(at(9, 1), AuditType.LOCKTASK_LOST)
        assertTrue(AuditFormatter.urgentSubject(many).contains("2 条"))
    }

    @Test
    fun `紧急正文含时间与详情`() {
        val body = AuditFormatter.urgentBody(
            listOf(AuditEvent(at(21, 5), AuditType.PIN_FAILURE_BURST, "连续 5 次")),
            zone,
        )
        assertTrue(body.contains("21:05"))
        assertTrue(body.contains("连续 5 次"))
    }

    @Test
    fun `每日汇总含用时与限额`() {
        val body = AuditFormatter.dailyBody(
            dateLabel = "2026-08-13",
            events = listOf(AuditEvent(at(20, 0), AuditType.QUOTA_EXCEEDED, "汽水音乐")),
            usedSeconds = mapOf("com.luna.music" to 3600),
            quotaMinutes = mapOf("com.luna.music" to 60),
            labels = mapOf("com.luna.music" to "汽水音乐"),
            zone = zone,
        )
        assertTrue(body.contains("汽水音乐"))
        assertTrue(body.contains("60 分钟"))
        assertTrue(body.contains("限额 60 分钟"))
        assertTrue(body.contains("应用限额用完已锁定：1 次"))
    }

    @Test
    fun `无使用记录与无事件时给出明确说明`() {
        val body = AuditFormatter.dailyBody(
            "2026-08-13", emptyList(), emptyMap(), emptyMap(), emptyMap(), zone,
        )
        assertTrue(body.contains("没有产生受限应用的使用记录"))
        assertTrue(body.contains("无异常事件"))
    }
}
