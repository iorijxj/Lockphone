package com.lockphone.time

import java.time.Instant
import java.time.ZoneId

/** 计时账本的一次 tick 输入（全部来自持久化 + 前台探测 + 屏幕状态），纯数据、无 Android 依赖。 */
data class TickInput(
    val nowMillis: Long,
    val zoneId: ZoneId,
    val storedDate: String,
    val usedSeconds: Map<String, Int>,
    val bonusSeconds: Map<String, Int>,
    val suspended: Set<String>,
    val quotaMinutes: Map<String, Int>,
    /** 本 tick 活跃应用集合：亮屏前台应用 + 息屏但仍在后台播放的应用；均不含本 APP */
    val activePkgs: Set<String>,
    /** 本区间真实经过的秒数（由 TickClock 实测得出，非固定常量） */
    val tickSeconds: Int,
)

/** 一次 tick 的决策结果：新状态 + 需要执行的副作用（挂起/解挂/预警）。 */
data class TickOutput(
    val date: String,
    val usedSeconds: Map<String, Int>,
    val bonusSeconds: Map<String, Int>,
    val suspended: Set<String>,
    val toSuspend: Set<String>,
    val toUnsuspend: Set<String>,
    /** 本 tick 需要预警的应用 → 剩余分钟数（1..5）；无预警为空 map */
    val warns: Map<String, Int>,
    /** 状态是否变化、需要落盘 */
    val changed: Boolean,
)

object TimeAccountant {
    private const val WARN_START_MIN = 5

    fun today(nowMillis: Long, zoneId: ZoneId): String =
        Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate().toString()

    private fun ceilMinutes(seconds: Int): Int =
        if (seconds <= 0) 0 else (seconds + 59) / 60

    fun tick(input: TickInput): TickOutput {
        val today = today(input.nowMillis, input.zoneId)

        // 跨天：清零计数与加时、解挂所有因配额挂起的应用。
        // 只认「日期前进」（ISO 日期串的字典序即时间序）：用 != 会让时钟回拨也触发清零，
        // 等于白送一整天额度。回拨时保持昨天的账本继续扣，宁可多扣不可漏扣。
        // storedDate 为空（首次运行）时 today > "" 成立，正常初始化。
        if (today > input.storedDate) {
            return TickOutput(
                date = today,
                usedSeconds = emptyMap(),
                bonusSeconds = emptyMap(),
                suspended = emptySet(),
                toSuspend = emptySet(),
                toUnsuspend = input.suspended,
                warns = emptyMap(),
                changed = true,
            )
        }

        // 活跃且配了额、未被挂起的应用才计时（已挂起仍活跃属防御性跳过）
        val counting = input.activePkgs
            .filter { it in input.quotaMinutes && it !in input.suspended }
        // 0 秒区间（首轮、或同一毫秒内被连唤两次）不该产生任何变更与写盘
        if (counting.isEmpty() || input.tickSeconds <= 0) {
            return TickOutput(
                date = today,
                usedSeconds = input.usedSeconds,
                bonusSeconds = input.bonusSeconds,
                suspended = input.suspended,
                toSuspend = emptySet(),
                toUnsuspend = emptySet(),
                warns = emptyMap(),
                changed = false,
            )
        }

        var used = input.usedSeconds
        val toSuspend = mutableSetOf<String>()
        val warns = mutableMapOf<String, Int>()
        for (pkg in counting) {
            val quotaSec = input.quotaMinutes.getValue(pkg) * 60 + (input.bonusSeconds[pkg] ?: 0)
            val oldUsed = used[pkg] ?: 0
            val newUsed = oldUsed + input.tickSeconds
            used = used + (pkg to newUsed)
            if (quotaSec - newUsed <= 0) {
                toSuspend += pkg
                continue
            }
            // 预警：剩余进入新的 ≤5 分钟档位时提醒一次（5/4/3/2/1 各一次）
            val oldBucket = ceilMinutes(quotaSec - oldUsed)
            val newBucket = ceilMinutes(quotaSec - newUsed)
            if (newBucket in 1..WARN_START_MIN && newBucket != oldBucket) {
                warns[pkg] = newBucket
            }
        }
        return TickOutput(
            date = today,
            usedSeconds = used,
            bonusSeconds = input.bonusSeconds,
            suspended = input.suspended + toSuspend,
            toSuspend = toSuspend,
            toUnsuspend = emptySet(),
            warns = warns,
            changed = true,
        )
    }
}
