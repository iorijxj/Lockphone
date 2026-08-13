package com.lockphone.security

/**
 * PIN 试错闸门。
 *
 * 两处状态都必须能跨 Activity 重建存活：连错计数与退避档位。原实现把 `failures` 放在纯内存里，
 * 连错 4 次后切深色模式 / 改字体 / 接蓝牙键盘触发 Activity 重建就清零，可以无限「4 连猜」——
 * 真机已有 71 次试错记录，这不是理论问题。调用方负责把 [onStateChanged] 的两个值落盘，
 * 并在构造后用 [restore] 灌回。
 *
 * 退避按累计触发轮次递增（1 分钟 → 5 → 30 → 2 小时），封顶后保持最大值。
 */
class PinGate(
    private val clock: () -> Long,
    private val maxFailures: Int = 5,
    initialLockedUntil: Long = 0L,
    initialStrikes: Int = 0,
    initialFailures: Int = 0,
    private val onStateChanged: (lockedUntil: Long, strikes: Int, failures: Int) -> Unit =
        { _, _, _ -> },
) {
    private var failures = initialFailures
    private var lockedUntil = initialLockedUntil
    private var strikes = initialStrikes

    fun canAttempt(): Boolean = clock() >= lockedUntil

    fun remainingLockMs(): Long = (lockedUntil - clock()).coerceAtLeast(0)

    /**
     * 从持久化状态恢复。三个值都必须灌回：
     * - `lockedUntil` 决定当前是否还在冷却；
     * - `strikes` 决定下一次锁定的退避档位（丢了就退回 1 分钟，连错到死也不升级）；
     * - `failures` 是本轮已错次数（丢了就能靠重建无限「4 连猜」——只差一次就锁定时重建即清零）。
     */
    fun restore(lockedUntil: Long, strikes: Int = 0, failures: Int = 0) {
        this.lockedUntil = lockedUntil
        this.strikes = strikes.coerceAtLeast(0)
        this.failures = failures.coerceIn(0, maxFailures - 1)
    }

    /** 每次失败都要落盘，不能只在触发锁定时落——中间状态丢了等于没有计数 */
    fun recordFailure() {
        failures++
        if (failures < maxFailures) {
            onStateChanged(lockedUntil, strikes, failures)
            return
        }
        failures = 0
        lockedUntil = clock() + backoffMs(strikes)
        strikes++
        onStateChanged(lockedUntil, strikes, 0)
    }

    fun recordSuccess() {
        failures = 0
        lockedUntil = 0
        strikes = 0
        onStateChanged(0, 0, 0)
    }

    private fun backoffMs(strikeIndex: Int): Long =
        BACKOFF_MS[strikeIndex.coerceIn(0, BACKOFF_MS.lastIndex)]

    companion object {
        val BACKOFF_MS = longArrayOf(60_000L, 5 * 60_000L, 30 * 60_000L, 2 * 3600_000L)
    }
}
