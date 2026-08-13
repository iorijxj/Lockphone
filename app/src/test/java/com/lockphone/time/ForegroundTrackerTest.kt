package com.lockphone.time

import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundTrackerTest {
    private val tracker = ForegroundTracker()

    private fun resume(pkg: String, cls: String = "Main") =
        tracker.onEvent(ForegroundTracker.RESUMED, pkg, cls)

    private fun pause(pkg: String, cls: String = "Main") =
        tracker.onEvent(ForegroundTracker.PAUSED, pkg, cls)

    private fun stop(pkg: String, cls: String = "Main") =
        tracker.onEvent(ForegroundTracker.STOPPED, pkg, cls)

    @Test
    fun `单应用切换只保留最新`() {
        resume("com.a")
        pause("com.a"); resume("com.b"); stop("com.a")
        assertEquals(setOf("com.b"), tracker.visiblePackages)
    }

    @Test
    fun `分屏两应用同时可见`() {
        resume("com.a")
        resume("com.b")
        assertEquals(setOf("com.a", "com.b"), tracker.visiblePackages)
    }

    @Test
    fun `同包内 Activity 跳转后该包仍可见`() {
        resume("com.a", "Splash")
        // 真实顺序：A1 PAUSED → A2 RESUMED → A1 STOPPED，按包粒度会净删除该包
        pause("com.a", "Splash")
        resume("com.a", "Detail")
        stop("com.a", "Splash")
        assertEquals(setOf("com.a"), tracker.visiblePackages)
    }

    @Test
    fun `分屏中一侧内部跳转不影响另一侧`() {
        resume("com.a"); resume("com.b")
        pause("com.a"); resume("com.a", "Detail"); stop("com.a")
        assertEquals(setOf("com.a", "com.b"), tracker.visiblePackages)
    }

    @Test
    fun `强杀后该包立即从可见集合移除`() {
        resume("com.a")
        // 被 force-stop 的应用不会再发 PAUSED/STOPPED，必须由杀进程方主动通知
        tracker.onKilled(listOf("com.a"))
        assertEquals(emptySet<String>(), tracker.visiblePackages)
    }

    @Test
    fun `强杀后残留不会靠回退值复活`() {
        resume("com.a")
        tracker.onKilled(listOf("com.a"))
        resume("com.lockphone")
        pause("com.lockphone")
        // 集合空时回退到最后一次 RESUMED，但被杀的包不能作为回退值
        assertEquals(setOf("com.lockphone"), tracker.visiblePackages)
    }

    @Test
    fun `集合为空时回退到最后一次 RESUMED`() {
        resume("com.a")
        pause("com.a"); stop("com.a")
        // 停在应用里不动时事件空窗，仍应视为该应用可见（原有计时语义）
        assertEquals(setOf("com.a"), tracker.visiblePackages)
    }

    @Test
    fun `息屏候选含集合与回退值的并集`() {
        resume("com.music")
        pause("com.music"); stop("com.music")
        resume("com.overlay")
        // 息屏期间的杂散 RESUMED 不应把正在后台播放的应用挤出候选
        assertEquals(setOf("com.overlay", "com.music"), tracker.backgroundCandidates)
    }

    @Test
    fun `事件缺失导致集合膨胀时退回单值`() {
        repeat(ForegroundTracker.MAX_VISIBLE + 1) { resume("com.p$it") }
        assertEquals(setOf("com.p${ForegroundTracker.MAX_VISIBLE}"), tracker.visiblePackages)
    }

    @Test
    fun `销毁事件同样移除`() {
        resume("com.a")
        tracker.onEvent(ForegroundTracker.DESTROYED, "com.a", "Main")
        resume("com.b")
        assertEquals(setOf("com.b"), tracker.visiblePackages)
    }
}
