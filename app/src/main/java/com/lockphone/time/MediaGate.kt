package com.lockphone.time

/**
 * 「仅播放时计时」判定，纯逻辑、无 Android 依赖。
 *
 * 音乐类应用摆在屏幕上不等于在消费内容：挑歌、看歌词、暂停后忘了退出都不该扣配额，
 * 家长要管的是「听了多久」而不是「开着多久」。被标记的应用因此改用出声与否记账。
 */
object MediaGate {

    /**
     * 本 tick 要从活跃集合里剔除的包（在集合内、但此刻没在出声）。
     *
     * @param candidates 活跃集合里被标记为「仅播放计时」的包
     * @param playing 逐包播放探测结果；`null` = 本机拿不到逐包信息
     * @param anyAudio 全局是否有音频在放，仅在逐包探测不可用时作回退判据
     *
     * 探测不可用时按宽松口径回退（有声就都算在播），与账本「宁可多扣不可漏扣」的方向一致：
     * 严格口径会让探测一失效就整类应用白听，正是这套管控最该堵死的绕过形态。
     */
    fun idlePackages(
        candidates: Set<String>,
        playing: Set<String>?,
        anyAudio: Boolean,
    ): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        if (playing == null) return if (anyAudio) emptySet() else candidates
        return candidates - playing
    }
}
