package com.lockphone.time

/** 一个记账区间：这段时间有多长、这段时间里真正活跃的是哪些包。 */
data class TickWindow(val seconds: Int, val pkgs: Set<String>)

/**
 * 把守护循环的每一轮换算成「真实经过的秒数 + 该秒数归属的应用集」，纯逻辑无 Android 依赖。
 *
 * 循环的实际间隔并不等于 TICK_SECONDS：亮屏广播、后台播放配置变化都会提前打断等待，
 * 息屏时又会拉长到 IDLE_TICK_SECONDS。按固定常量记账会让计时快于（提前唤醒）或慢于
 * （息屏慢 tick）物理时间，所以这里一律用单调时钟实测。
 *
 * 归因用**上一轮**探测到的活跃集：区间是「上次探测到本次探测」之间的时间，那段时间里
 * 在跑的是上次探测到的那些包。用本轮的会把息屏空档栽赃给刚亮屏回到前台的应用。
 */
class TickClock(private val maxTickSeconds: Int = MAX_TICK_SECONDS) {
    private var lastElapsed = NOT_STARTED
    private var carryMillis = 0L
    private var pendingPkgs = emptySet<String>()

    /** @param elapsedMillis 单调时钟（SystemClock.elapsedRealtime），墙钟回拨会毁掉计时 */
    fun advance(elapsedMillis: Long, activeNow: Set<String>): TickWindow {
        val previous = lastElapsed
        val previousPkgs = pendingPkgs
        lastElapsed = elapsedMillis
        pendingPkgs = activeNow
        // 首轮（含服务被杀后重建）没有可归因的区间，记 0 而不是白扣一轮
        if (previous == NOT_STARTED) return TickWindow(0, emptySet())

        val total = carryMillis + (elapsedMillis - previous).coerceAtLeast(0)
        var seconds = total / 1000
        carryMillis = total % 1000
        // Doze 长睡后一次性暴扣配额没有意义，截断并清余数
        if (seconds > maxTickSeconds) {
            seconds = maxTickSeconds.toLong()
            carryMillis = 0
        }
        return TickWindow(seconds.toInt(), previousPkgs)
    }

    private companion object {
        const val NOT_STARTED = -1L
        /** 息屏慢 tick 正常 30 秒，留一倍余量兜住系统延迟派发 */
        const val MAX_TICK_SECONDS = 60
    }
}
