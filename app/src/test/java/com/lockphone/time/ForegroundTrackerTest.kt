package com.lockphone.time

import org.junit.Assert.assertEquals
import org.junit.Test

private const val SELF = "com.lockphone"

class ForegroundTrackerTest {
    private val tracker = ForegroundTracker(SELF)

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
    fun `事件缺失导致包数膨胀时只丢最旧的包`() {
        repeat(ForegroundTracker.MAX_VISIBLE + 1) { resume("com.p$it") }
        // 整体 clear 会把分屏另一侧永久忘掉（它不会再发 RESUMED），只淘汰最旧的那个
        assertEquals(
            (1..ForegroundTracker.MAX_VISIBLE).mapTo(mutableSetOf()) { "com.p$it" },
            tracker.visiblePackages,
        )
    }

    @Test
    fun `同包多 Activity 不占溢出配额`() {
        // 阈值数不同包数而非 pkg-class 条目数：同包内跳转产生的多条记录不该挤掉别的包
        repeat(ForegroundTracker.MAX_VISIBLE * 2) { resume("com.a", "Screen$it") }
        resume("com.b")
        assertEquals(setOf("com.a", "com.b"), tracker.visiblePackages)
    }

    @Test
    fun `className 为空的条目不挤占槽位`() {
        repeat(ForegroundTracker.MAX_VISIBLE) { resume("com.p$it", "") }
        assertEquals(
            (0 until ForegroundTracker.MAX_VISIBLE).mapTo(mutableSetOf()) { "com.p$it" },
            tracker.visiblePackages,
        )
    }

    @Test
    fun `本 APP 不占用可见集合的溢出配额`() {
        // 分屏 A+B + 小窗 C + self 共 4 个 key，self 若计一格就会在下一个 RESUMED 时误溢出
        resume(SELF)
        repeat(ForegroundTracker.MAX_VISIBLE) { resume("com.p$it") }
        assertEquals(
            (0 until ForegroundTracker.MAX_VISIBLE).mapTo(mutableSetOf()) { "com.p$it" } + SELF,
            tracker.visiblePackages,
        )
    }

    @Test
    fun `溢出后可见集合绝不为空`() {
        repeat(ForegroundTracker.MAX_VISIBLE * 3) { resume("com.p$it") }
        // 塌缩后若只剩自身，visiblePkgs 会变空 → 计时/踢回/police 全部失明
        assertEquals(ForegroundTracker.MAX_VISIBLE, tracker.visiblePackages.size)
    }

    @Test
    fun `离开前台的包仍是后台播放候选`() {
        resume("com.music")
        pause("com.music"); stop("com.music")
        // 息屏听歌：应用已不可见但仍在放，必须继续扣配额
        assertEquals(setOf("com.music"), tracker.backgroundCandidates)
    }

    @Test
    fun `强杀后不再是后台播放候选`() {
        resume("com.music")
        pause("com.music"); stop("com.music")
        tracker.onKilled(listOf("com.music"))
        assertEquals(emptySet<String>(), tracker.backgroundCandidates)
    }

    @Test
    fun `最近列表溢出后淘汰最旧的包`() {
        repeat(ForegroundTracker.MAX_RECENT + 1) { resume("com.p$it"); pause("com.p$it") }
        // 溢出淘汰的是最旧的那个，其余候选保留
        assertEquals(
            setOf("com.p1", "com.p2", "com.p3"),
            tracker.backgroundCandidates,
        )
    }

    @Test
    fun `可见集合溢出不影响最近列表`() {
        val count = ForegroundTracker.MAX_VISIBLE + 1
        repeat(count) { resume("com.p$it") }
        // 全部离开前台后 resumed 清空，剩下的候选只能来自独立维护的最近列表
        repeat(count) { pause("com.p$it"); stop("com.p$it") }
        assertEquals(
            setOf("com.p2", "com.p3", "com.p4"),
            tracker.backgroundCandidates,
        )
    }

    @Test
    fun `本 APP 回到前台使可见集合只剩自己`() {
        resume("com.a")
        // 按 HOME 的真实事件序列；本 APP 的 RESUMED 是「没有第三方应用可见」的唯一信号，
        // 滤掉它会让 com.a 靠回退值永久可见 → 亮屏放着不动也一路扣配额
        pause("com.a"); resume(SELF); stop("com.a")
        assertEquals(setOf(SELF), tracker.visiblePackages)
    }

    @Test
    fun `本 APP 不占用最近列表槽位`() {
        repeat(ForegroundTracker.MAX_RECENT) { resume("com.p$it"); pause("com.p$it") }
        // MainActivity 是持久 HOME 又被踢回频繁拉起，若占一格就会把真正在放歌的应用挤出候选
        resume(SELF)
        assertEquals(
            setOf("com.p0", "com.p1", "com.p2", SELF),
            tracker.backgroundCandidates,
        )
    }

    @Test
    fun `息屏后回退值不再让上一个应用可见`() {
        resume("com.a")
        // 息屏时栈顶应用真的会收到 PAUSED/STOPPED
        pause("com.a"); stop("com.a")
        tracker.onScreenOff()
        // 通知点亮锁屏时 isInteractive 为真，但应用不会 RESUMED，不能继续算它可见
        assertEquals(emptySet<String>(), tracker.visiblePackages)
    }

    @Test
    fun `息屏不影响后台播放归因`() {
        resume("com.music")
        pause("com.music"); stop("com.music")
        tracker.onScreenOff()
        assertEquals(setOf("com.music"), tracker.backgroundCandidates)
    }

    @Test
    fun `销毁事件同样移除`() {
        resume("com.a")
        tracker.onEvent(ForegroundTracker.DESTROYED, "com.a", "Main")
        resume("com.b")
        assertEquals(setOf("com.b"), tracker.visiblePackages)
    }
}
