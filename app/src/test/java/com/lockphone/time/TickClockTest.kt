package com.lockphone.time

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TickClockTest {
    private val game = setOf("com.game")
    private val music = setOf("com.music")

    @Test
    fun `首轮没有可归因区间`() {
        val clock = TickClock()
        val w = clock.advance(10_000L, game)
        assertEquals(0, w.seconds)
        assertTrue(w.pkgs.isEmpty())
    }

    @Test
    fun `记的是真实经过秒数而非 tick 次数`() {
        val clock = TickClock()
        clock.advance(0L, game)
        assertEquals(5, clock.advance(5_000L, game).seconds)
        assertEquals(30, clock.advance(35_000L, game).seconds)
    }

    @Test
    fun `频繁提前唤醒不会把亚秒区间记成整轮`() {
        // 后台播放时 onPlaybackConfigChanged 密集唤醒：10 次 300ms 的 tick
        // 只该记 3 秒，旧实现按固定 TICK_SECONDS 会记成 50 秒
        val clock = TickClock()
        clock.advance(0L, music)
        var total = 0
        repeat(10) { i -> total += clock.advance(300L * (i + 1), music).seconds }
        assertEquals(3, total)
    }

    @Test
    fun `不足一秒的余数跨轮累加不丢`() {
        val clock = TickClock()
        clock.advance(0L, game)
        assertEquals(0, clock.advance(600L, game).seconds)
        assertEquals(1, clock.advance(1_200L, game).seconds)
    }

    @Test
    fun `区间归属上一轮的活跃集`() {
        // 息屏 30 秒（活跃集空）后亮屏：这 30 秒不该栽赃给刚回到前台的应用
        val clock = TickClock()
        clock.advance(0L, game)
        // 息屏那一轮结算的是息屏前的 5 秒，仍归 game
        assertEquals(game, clock.advance(5_000L, emptySet()).pkgs)
        val w = clock.advance(35_000L, game)
        assertEquals(30, w.seconds)
        assertTrue(w.pkgs.isEmpty())
        // 再下一轮才轮到亮屏后的前台应用
        assertEquals(game, clock.advance(40_000L, game).pkgs)
    }

    @Test
    fun `长睡后单轮扣减有上限`() {
        val clock = TickClock(maxTickSeconds = 60)
        clock.advance(0L, game)
        assertEquals(60, clock.advance(3_600_000L, game).seconds)
        // 上限截断后余数清零，不会在下一轮补扣
        assertEquals(0, clock.advance(3_600_100L, game).seconds)
    }

    @Test
    fun `时钟不前进时不重复计秒`() {
        val clock = TickClock()
        clock.advance(1_000L, game)
        assertEquals(0, clock.advance(1_000L, game).seconds)
    }
}
