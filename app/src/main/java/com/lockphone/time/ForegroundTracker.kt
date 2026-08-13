package com.lockphone.time

/**
 * 前台可见应用追踪，纯逻辑无 Android 依赖（这块最易错，必须可测）。
 *
 * 按 Activity 粒度（pkg/class）记账而非包粒度：同包内 A1→A2 跳转的真实事件顺序是
 * A1.PAUSED → A2.RESUMED → A1.STOPPED，按包处理净效果是「该包消失」，会让分屏里的
 * 限时应用随便点几下就永久不计时。
 *
 * 被强杀的应用不会再发 PAUSED/STOPPED，必须由杀进程方调用 [onKilled] 主动清理，
 * 否则死包永久驻留 → 每 tick 误判为可见 → 无限踢回 + 凭空扣配额。
 */
class ForegroundTracker(private val selfPackage: String) {
    private val resumed = mutableSetOf<String>()
    private var lastResumedPkg: String? = null
    // 最近前台过的包（新的在后），息屏后台播放的候选来源
    private val recentPkgs = LinkedHashSet<String>()

    fun onEvent(eventType: Int, pkg: String, className: String) {
        val key = "$pkg/$className"
        when (eventType) {
            RESUMED -> {
                resumed += key
                lastResumedPkg = pkg
                // 本 APP 不进「最近前台」：MainActivity 是持久 HOME 又被踢回频繁拉起，
                // 会白占 MAX_RECENT 的槽位、把真正在后台放歌的应用挤出候选。但它的 RESUMED
                // 必须留在 resumed 里——那是「当前没有第三方应用可见」的唯一信号，
                // 滤掉会让上一个应用靠回退值永久可见
                if (pkg != selfPackage) {
                    recentPkgs.remove(pkg)
                    recentPkgs += pkg
                    while (recentPkgs.size > MAX_RECENT) recentPkgs.remove(recentPkgs.first())
                }
                // 事件缺失（ROM 丢事件/被杀不发结束事件）会让集合只增不减，
                // 超过分屏加小窗能容纳的数量即视为脏数据，退回单值语义
                if (resumed.size > MAX_VISIBLE) {
                    resumed.clear()
                    resumed += key
                }
            }
            PAUSED, STOPPED, DESTROYED -> resumed -= key
        }
    }

    /**
     * 息屏通知：只清回退值。息屏时栈顶应用会真的收到 PAUSED/STOPPED，可见集合随之变空并回退到
     * 最后一次 RESUMED 的包——之后来条通知点亮锁屏（`isInteractive` 为真、应用却不会 RESUMED），
     * 那个包就会在锁屏后面被继续扣配额、被踢回、被 police 强杀。
     * `recentPkgs` 保留：息屏后台播放的归因还要靠它。
     */
    fun onScreenOff() {
        lastResumedPkg = null
    }

    /** 强杀通知：清掉这些包的全部 Activity 记录与回退值 */
    fun onKilled(pkgs: Collection<String>) {
        if (pkgs.isEmpty()) return
        resumed.removeAll { key -> key.substringBefore('/') in pkgs }
        recentPkgs.removeAll(pkgs.toSet())
        if (lastResumedPkg in pkgs) lastResumedPkg = null
    }

    /**
     * 当前可见包集合。集合为空时回退到最后一次 RESUMED 的包——「停在应用里不动」
     * 期间没有任何事件，不回退就会漏计时。
     */
    val visiblePackages: Set<String>
        get() {
            val pkgs = resumed.mapTo(mutableSetOf()) { it.substringBefore('/') }
            if (pkgs.isNotEmpty()) return pkgs
            return setOfNotNull(lastResumedPkg)
        }

    /**
     * 息屏后台播放的候选包（调用方再与前台服务集合求交）。
     * 用并集而非回退：息屏期间任何杂散 RESUMED（充电动画、通知拉起的透明 Activity）
     * 都会让集合非空，若沿用回退语义就会把正在放歌的应用挤出候选、漏计时。
     */
    val backgroundCandidates: Set<String>
        get() = visiblePackages + recentPkgs

    companion object {
        // UsageEvents.Event 常量：ACTIVITY_* 系列在 API 29 才公开命名，API 28 事件本身已存在
        const val RESUMED = 1
        const val PAUSED = 2
        const val STOPPED = 23
        const val DESTROYED = 24
        const val MAX_VISIBLE = 4
        const val MAX_RECENT = 3
    }
}
