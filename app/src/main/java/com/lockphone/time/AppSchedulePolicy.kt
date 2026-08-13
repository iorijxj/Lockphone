package com.lockphone.time

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId

/**
 * 每应用可用时段判定，纯数据、无 Android 依赖。
 * 工作日/周末各一组时段（周六日归周末组）；当天组无条目或时段列表为空 = 全天可用。
 */
object AppSchedulePolicy {

    /** 当前被时段封锁的应用集合：当天组配了非空时段、且当前分钟不在任一时段内 */
    fun blocked(
        nowMillis: Long,
        zoneId: ZoneId,
        weekdayWindows: Map<String, List<TimeWindow>>,
        weekendWindows: Map<String, List<TimeWindow>>,
    ): Set<String> {
        val zdt = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
        val isWeekend = zdt.dayOfWeek == DayOfWeek.SATURDAY || zdt.dayOfWeek == DayOfWeek.SUNDAY
        val applicable = if (isWeekend) weekendWindows else weekdayWindows
        val minute = zdt.hour * 60 + zdt.minute
        return applicable
            .filter { (_, windows) -> windows.isNotEmpty() && !CurfewPolicy.isCovered(minute, windows) }
            .keys
    }
}
