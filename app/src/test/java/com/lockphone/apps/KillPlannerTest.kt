package com.lockphone.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KillPlannerTest {
    private fun input(
        candidates: Set<String> = setOf("com.music", "com.game", "android", "com.lockphone", "com.ime"),
        self: String = "com.lockphone",
        system: Set<String> = setOf("android"),
        exempt: Set<String> = setOf("com.ime"),
    ) = KillFilterInput(candidates, self, system, exempt)

    @Test
    fun `普通第三方包保留`() {
        assertEquals(setOf("com.music", "com.game"), KillPlanner.killable(input()))
    }

    @Test
    fun `系统包被排除`() {
        assertFalse("android" in KillPlanner.killable(input()))
    }

    @Test
    fun `本包被排除`() {
        assertFalse("com.lockphone" in KillPlanner.killable(input()))
    }

    @Test
    fun `输入法豁免被排除`() {
        assertFalse("com.ime" in KillPlanner.killable(input()))
    }

    @Test
    fun `空候选集返回空`() {
        assertTrue(KillPlanner.killable(input(candidates = emptySet())).isEmpty())
    }

    @Test
    fun `首次清扫立即执行`() {
        // lastSweep=0 时 now-0 远超任何间隔（now 为真实 epoch 毫秒）
        assertTrue(KillPlanner.sweepDue(nowMillis = 1_700_000_000_000L, lastSweepMillis = 0L, intervalSeconds = 30))
    }

    @Test
    fun `间隔未到不清扫`() {
        assertFalse(KillPlanner.sweepDue(nowMillis = 100_000L, lastSweepMillis = 80_000L, intervalSeconds = 30))
    }

    @Test
    fun `间隔刚好到执行清扫`() {
        assertTrue(KillPlanner.sweepDue(nowMillis = 60_000L, lastSweepMillis = 30_000L, intervalSeconds = 30))
    }
}
