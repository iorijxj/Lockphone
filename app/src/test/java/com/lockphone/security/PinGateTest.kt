package com.lockphone.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinGateTest {
    private var now = 0L
    private val gate = PinGate(clock = { now })

    @Test
    fun `错 4 次仍可尝试`() {
        repeat(4) { gate.recordFailure() }
        assertTrue(gate.canAttempt())
    }

    @Test
    fun `错 5 次锁定 60 秒`() {
        repeat(5) { gate.recordFailure() }
        assertFalse(gate.canAttempt())
        assertEquals(60_000L, gate.remainingLockMs())
        now = 59_999
        assertFalse(gate.canAttempt())
        now = 60_000
        assertTrue(gate.canAttempt())
    }

    @Test
    fun `成功后计数清零`() {
        repeat(4) { gate.recordFailure() }
        gate.recordSuccess()
        repeat(4) { gate.recordFailure() }
        assertTrue(gate.canAttempt())
    }

    @Test
    fun `冷却结束后再错 5 次才再次锁定`() {
        repeat(5) { gate.recordFailure() }
        now = 60_000
        repeat(4) { gate.recordFailure() }
        assertTrue(gate.canAttempt())
        gate.recordFailure()
        assertFalse(gate.canAttempt())
    }

    @Test
    fun `initialLockedUntil 生效`() {
        val restoredGate = PinGate(clock = { now }, initialLockedUntil = 60_000L)
        now = 0
        assertFalse(restoredGate.canAttempt())
        now = 60_000
        assertTrue(restoredGate.canAttempt())
    }

    @Test
    fun `锁定触发时回调收到 lockedUntil 与 strikes`() {
        var lastLockedUntil = -1L
        var lastStrikes = -1
        val callbackGate = PinGate(
            clock = { now },
            onStateChanged = { until, strikes, _ -> lastLockedUntil = until; lastStrikes = strikes },
        )
        repeat(5) { callbackGate.recordFailure() }
        assertEquals(60_000L, lastLockedUntil)
        assertEquals(1, lastStrikes)
    }

    @Test
    fun `recordSuccess 回调把两个值都清零`() {
        var lastLockedUntil = -1L
        var lastStrikes = -1
        val callbackGate = PinGate(
            clock = { now },
            onStateChanged = { until, strikes, _ -> lastLockedUntil = until; lastStrikes = strikes },
        )
        repeat(5) { callbackGate.recordFailure() }
        callbackGate.recordSuccess()
        assertEquals(0L, lastLockedUntil)
        assertEquals(0, lastStrikes)
    }

    @Test
    fun `连续触发锁定时退避递增`() {
        PinGate.BACKOFF_MS.forEachIndexed { index, expected ->
            repeat(5) { gate.recordFailure() }
            assertEquals("第 ${index + 1} 轮退避", expected, gate.remainingLockMs())
            now += expected
        }
    }

    @Test
    fun `退避封顶后保持最大值`() {
        repeat(PinGate.BACKOFF_MS.size + 2) {
            repeat(5) { gate.recordFailure() }
            now += gate.remainingLockMs()
        }
        repeat(5) { gate.recordFailure() }
        assertEquals(PinGate.BACKOFF_MS.last(), gate.remainingLockMs())
    }

    @Test
    fun `restore 恢复的 strikes 决定下一次退避档位`() {
        // Activity 重建后必须接着上次的档位罚，否则重建即可把退避打回 1 分钟
        val restored = PinGate(clock = { now })
        restored.restore(lockedUntil = 0L, strikes = 2)
        repeat(5) { restored.recordFailure() }
        assertEquals(PinGate.BACKOFF_MS[2], restored.remainingLockMs())
    }

    @Test
    fun `restore 的负数 strikes 被夹到 0`() {
        val restored = PinGate(clock = { now })
        restored.restore(lockedUntil = 0L, strikes = -5)
        repeat(5) { restored.recordFailure() }
        assertEquals(PinGate.BACKOFF_MS[0], restored.remainingLockMs())
    }

    @Test
    fun `每次失败都上报计数`() {
        val seen = mutableListOf<Int>()
        val g = PinGate(clock = { now }, onStateChanged = { _, _, failures -> seen += failures })
        repeat(4) { g.recordFailure() }
        // 只在触发锁定时落盘的话，1..4 这段中间态一重建就丢，等于没有计数
        assertEquals(listOf(1, 2, 3, 4), seen)
    }

    @Test
    fun `触发锁定时上报的计数归零`() {
        var lastFailures = -1
        val g = PinGate(clock = { now }, onStateChanged = { _, _, failures -> lastFailures = failures })
        repeat(5) { g.recordFailure() }
        assertEquals(0, lastFailures)
    }

    @Test
    fun `restore 恢复的失败计数不让重建洗掉进度`() {
        // 连错 4 次后切深色模式/接蓝牙键盘触发 Activity 重建，再错 1 次就该锁定
        val restored = PinGate(clock = { now })
        restored.restore(lockedUntil = 0L, strikes = 0, failures = 4)
        restored.recordFailure()
        assertFalse(restored.canAttempt())
    }

    @Test
    fun `restore 的失败计数被夹在有效区间`() {
        val restored = PinGate(clock = { now })
        // 越界值不能让下一次失败直接跳过锁定，也不能让计数永远到不了阈值
        restored.restore(lockedUntil = 0L, strikes = 0, failures = 999)
        restored.recordFailure()
        assertFalse(restored.canAttempt())

        val negative = PinGate(clock = { now })
        negative.restore(lockedUntil = 0L, strikes = 0, failures = -3)
        repeat(4) { negative.recordFailure() }
        assertTrue(negative.canAttempt())
    }

    @Test
    fun `成功后清零使重建也无法继承进度`() {
        val g = PinGate(clock = { now })
        repeat(4) { g.recordFailure() }
        g.recordSuccess()
        g.restore(lockedUntil = 0L, strikes = 0, failures = 0)
        repeat(4) { g.recordFailure() }
        assertTrue(g.canAttempt())
    }
}
