package com.lockphone.time

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AppSchedulePolicyTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    /** 2023-11-14 是周二；2023-11-18 是周六 */
    private fun weekdayAt(hour: Int, minute: Int = 0): Long =
        ZonedDateTime.of(2023, 11, 14, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private fun weekendAt(hour: Int, minute: Int = 0): Long =
        ZonedDateTime.of(2023, 11, 18, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private fun min(hour: Int, minute: Int = 0): Int = hour * 60 + minute

    private val weekdayMap = mapOf("com.a" to listOf(TimeWindow(min(18), min(20))))
    private val weekendMap = mapOf("com.a" to listOf(TimeWindow(min(9), min(12))))

    @Test
    fun `工作日时段内不封锁`() {
        val blocked = AppSchedulePolicy.blocked(weekdayAt(19), zone, weekdayMap, weekendMap)
        assertEquals(emptySet<String>(), blocked)
    }

    @Test
    fun `工作日时段外封锁`() {
        val blocked = AppSchedulePolicy.blocked(weekdayAt(10), zone, weekdayMap, weekendMap)
        assertEquals(setOf("com.a"), blocked)
    }

    @Test
    fun `周六按周末组判定`() {
        assertEquals(emptySet<String>(), AppSchedulePolicy.blocked(weekendAt(10), zone, weekdayMap, weekendMap))
        assertEquals(setOf("com.a"), AppSchedulePolicy.blocked(weekendAt(19), zone, weekdayMap, weekendMap))
    }

    @Test
    fun `当天组无该应用条目视为全天可用`() {
        val blocked = AppSchedulePolicy.blocked(weekendAt(19), zone, weekdayMap, emptyMap())
        assertEquals(emptySet<String>(), blocked)
    }

    @Test
    fun `空时段列表视为全天可用`() {
        val blocked = AppSchedulePolicy.blocked(
            weekdayAt(3), zone, mapOf("com.a" to emptyList()), emptyMap(),
        )
        assertEquals(emptySet<String>(), blocked)
    }

    @Test
    fun `边界左闭右开`() {
        assertEquals(emptySet<String>(), AppSchedulePolicy.blocked(weekdayAt(18), zone, weekdayMap, weekendMap))
        assertEquals(setOf("com.a"), AppSchedulePolicy.blocked(weekdayAt(20), zone, weekdayMap, weekendMap))
    }

    @Test
    fun `跨午夜时段覆盖`() {
        val map = mapOf("com.b" to listOf(TimeWindow(min(22), min(6))))
        assertEquals(emptySet<String>(), AppSchedulePolicy.blocked(weekdayAt(23), zone, map, emptyMap()))
        assertEquals(emptySet<String>(), AppSchedulePolicy.blocked(weekdayAt(2), zone, map, emptyMap()))
        assertEquals(setOf("com.b"), AppSchedulePolicy.blocked(weekdayAt(12), zone, map, emptyMap()))
    }

    @Test
    fun `多应用各自独立判定`() {
        val weekday = mapOf(
            "com.a" to listOf(TimeWindow(min(18), min(20))),
            "com.b" to listOf(TimeWindow(min(8), min(22))),
        )
        val blocked = AppSchedulePolicy.blocked(weekdayAt(10), zone, weekday, emptyMap())
        assertEquals(setOf("com.a"), blocked)
    }
}
