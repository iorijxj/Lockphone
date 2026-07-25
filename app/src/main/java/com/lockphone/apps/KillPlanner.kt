package com.lockphone.apps

/** 杀进程范围过滤的输入，纯数据、无 Android 依赖。 */
data class KillFilterInput(
    val candidates: Set<String>,
    val selfPackage: String,
    val systemPackages: Set<String>,
    /** 额外豁免（如当前默认输入法），保证系统正常运行 */
    val exemptPackages: Set<String>,
)

object KillPlanner {
    /** 过滤出可以安全杀死的第三方包：排除系统包、本包、豁免包 */
    fun killable(input: KillFilterInput): Set<String> =
        input.candidates
            .filter { it !in input.systemPackages }
            .filter { it != input.selfPackage }
            .filter { it !in input.exemptPackages }
            .toSet()

    /** 定时清扫节流：距上次清扫是否已满设定间隔（首次 lastSweepMillis=0 立即执行） */
    fun sweepDue(nowMillis: Long, lastSweepMillis: Long, intervalSeconds: Int): Boolean =
        nowMillis - lastSweepMillis >= intervalSeconds * 1000L
}
