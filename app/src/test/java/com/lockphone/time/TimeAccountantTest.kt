package com.lockphone.time

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class TimeAccountantTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day1 = 1_700_000_000_000L // 2023-11-14 22:13 +08
    private val day1Date = TimeAccountant.today(day1, zone)

    private fun input(
        now: Long = day1,
        date: String = day1Date,
        used: Map<String, Int> = emptyMap(),
        bonus: Map<String, Int> = emptyMap(),
        suspended: Set<String> = emptySet(),
        quota: Map<String, Int> = mapOf("com.game" to 30),
        active: Set<String> = setOf("com.game"),
        tick: Int = 5,
    ) = TickInput(now, zone, date, used, bonus, suspended, quota, active, tick)

    @Test
    fun `前台受限应用累加秒数`() {
        val out = TimeAccountant.tick(input(used = mapOf("com.game" to 10)))
        assertEquals(15, out.usedSeconds["com.game"])
        assertTrue(out.changed)
        assertTrue(out.toSuspend.isEmpty())
    }

    @Test
    fun `非限时应用不计时`() {
        val out = TimeAccountant.tick(input(quota = emptyMap()))
        assertFalse(out.changed)
        assertNull(out.usedSeconds["com.game"])
    }

    @Test
    fun `无活跃应用不计时`() {
        val out = TimeAccountant.tick(input(active = emptySet()))
        assertFalse(out.changed)
    }

    @Test
    fun `多个活跃限时应用同时累加`() {
        // 前台玩游戏 + 后台放音乐，两者各自累加
        val out = TimeAccountant.tick(
            input(
                used = mapOf("com.game" to 10, "com.music" to 20),
                quota = mapOf("com.game" to 30, "com.music" to 60),
                active = setOf("com.game", "com.music"),
            ),
        )
        assertEquals(15, out.usedSeconds["com.game"])
        assertEquals(25, out.usedSeconds["com.music"])
    }

    @Test
    fun `后台播放应用超额也触发挂起`() {
        val out = TimeAccountant.tick(
            input(
                used = mapOf("com.game" to 10, "com.music" to 3599),
                quota = mapOf("com.game" to 30, "com.music" to 60),
                active = setOf("com.game", "com.music"),
            ),
        )
        assertEquals(setOf("com.music"), out.toSuspend)
        assertEquals(15, out.usedSeconds["com.game"])
    }

    @Test
    fun `超额触发挂起`() {
        // 配额 30 分钟=1800 秒，已用 1799，再加 5 秒越界
        val out = TimeAccountant.tick(input(used = mapOf("com.game" to 1799)))
        assertEquals(setOf("com.game"), out.toSuspend)
        assertTrue("com.game" in out.suspended)
        assertTrue(out.changed)
    }

    @Test
    fun `加时延长后不再挂起`() {
        // 已用 1799，配额 30 分钟，但加时 60 秒 → 有效 1860 秒，仍有余量
        val out = TimeAccountant.tick(
            input(used = mapOf("com.game" to 1799), bonus = mapOf("com.game" to 60)),
        )
        assertTrue(out.toSuspend.isEmpty())
        assertEquals(1804, out.usedSeconds["com.game"])
    }

    @Test
    fun `已挂起应用不再累加`() {
        val out = TimeAccountant.tick(
            input(used = mapOf("com.game" to 1800), suspended = setOf("com.game")),
        )
        assertFalse(out.changed)
        assertTrue(out.toSuspend.isEmpty())
    }

    @Test
    fun `剩余进入 5 分钟档触发一次预警`() {
        // 配额 30 分钟=1800 秒；已用 1495（剩 305=5min01s，bucket=6），+5 → 剩 300（bucket=5）
        val out = TimeAccountant.tick(input(used = mapOf("com.game" to 1495)))
        assertEquals(mapOf("com.game" to 5), out.warns)
    }

    @Test
    fun `同一分钟档内不重复预警`() {
        // 已用 1500（剩 300 bucket=5），+5 → 剩 295（bucket=5），档位没变，不预警
        val out = TimeAccountant.tick(input(used = mapOf("com.game" to 1500)))
        assertTrue(out.warns.isEmpty())
    }

    @Test
    fun `剩余大于 5 分钟不预警`() {
        val out = TimeAccountant.tick(input(used = mapOf("com.game" to 100)))
        assertTrue(out.warns.isEmpty())
    }

    @Test
    fun `多包同 tick 各自预警`() {
        // 两个应用同 tick 分别跨入 5 分钟档，都要预警
        val out = TimeAccountant.tick(
            input(
                used = mapOf("com.game" to 1495, "com.music" to 3295),
                quota = mapOf("com.game" to 30, "com.music" to 60),
                active = setOf("com.game", "com.music"),
            ),
        )
        assertEquals(mapOf("com.game" to 5, "com.music" to 5), out.warns)
    }

    @Test
    fun `跨天清零并解挂`() {
        val nextDay = day1 + 24 * 3600 * 1000L
        val out = TimeAccountant.tick(
            input(
                now = nextDay,
                used = mapOf("com.game" to 1800),
                bonus = mapOf("com.game" to 60),
                suspended = setOf("com.game"),
            ),
        )
        assertEquals(TimeAccountant.today(nextDay, zone), out.date)
        assertTrue(out.usedSeconds.isEmpty())
        assertTrue(out.bonusSeconds.isEmpty())
        assertTrue(out.suspended.isEmpty())
        assertEquals(setOf("com.game"), out.toUnsuspend)
        assertTrue(out.changed)
    }

    @Test
    fun `时钟回拨到昨天不清零配额`() {
        val prevDay = day1 - 24 * 3600 * 1000L
        // 用 != 判跨天时，把时钟拨回昨天就能白拿一整天额度（长时间断电 RTC 复位也会触发）
        val out = TimeAccountant.tick(
            input(
                now = prevDay,
                used = mapOf("com.game" to 1800),
                bonus = mapOf("com.game" to 60),
                suspended = setOf("com.game"),
            ),
        )
        assertEquals(setOf("com.game"), out.suspended)
        assertTrue(out.toUnsuspend.isEmpty())
        assertEquals(1800, out.usedSeconds["com.game"])
        assertEquals(60, out.bonusSeconds["com.game"])
    }

    @Test
    fun `时钟回拨到当天更早时刻照常计时`() {
        val earlier = day1 - 3600 * 1000L
        val out = TimeAccountant.tick(input(now = earlier, used = mapOf("com.game" to 10)))
        assertEquals(15, out.usedSeconds["com.game"])
        assertTrue(out.changed)
    }

    @Test
    fun `首次运行 storedDate 为空时正常初始化`() {
        val out = TimeAccountant.tick(input(date = "", used = mapOf("com.game" to 1800)))
        assertEquals(day1Date, out.date)
        assertTrue(out.usedSeconds.isEmpty())
        assertTrue(out.changed)
    }
}
