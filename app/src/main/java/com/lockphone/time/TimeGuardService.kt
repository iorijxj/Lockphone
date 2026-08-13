package com.lockphone.time

import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import com.lockphone.MainActivity
import com.lockphone.admin.LockController
import com.lockphone.apps.AppKiller
import com.lockphone.apps.KillFilterInput
import com.lockphone.apps.KillPlanner
import com.lockphone.data.SettingsRepository
import com.lockphone.data.UsageSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId

/**
 * 强力时间限定：常驻前台服务每 5 秒 tick 一次，用 UsageStats 判定当前前台受限应用，
 * 屏幕亮着时累加其用时；超额即 Device Owner 挂起该应用（阻止再次拉起），本地零点自动清零解挂。
 */
class TimeGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var usm: UsageStatsManager
    private lateinit var power: PowerManager
    private lateinit var audio: AudioManager
    private lateinit var lock: LockController
    private lateinit var repo: SettingsRepository
    private lateinit var appKiller: AppKiller
    private lateinit var quotaNotifier: QuotaNotifier
    private lateinit var floatingHome: com.lockphone.ui.FloatingHomeButton
    private lateinit var audit: com.lockphone.audit.AuditLog
    private lateinit var reportDispatcher: com.lockphone.mail.ReportDispatcher
    private var consecutiveTickErrors = 0
    private var lastDispatchAt = 0L
    private var dispatchJob: kotlinx.coroutines.Job? = null

    // 前台包名跨 tick 记忆：仅在收到新的 RESUMED 事件时更新，空窗期保持不变，
    // 从而正确统计「停在应用里不动」的时长，堵住旧方案的绕过口子
    private lateinit var tracker: ForegroundTracker
    // 有前台服务在跑的包（API 29+ 由 UsageEvents 维护），用于识别息屏后台播放
    private val fgsRunning = mutableSetOf<String>()
    private var lastQueryTime = 0L
    private var lastCurfewActive: Boolean? = null
    private var lastNotifiedPkg: String? = null
    private var lastKillSweep = 0L
    private var serviceStartMs = 0L
    private var bootSweepDone = false
    // 可杀第三方包缓存（枚举安装包较重，不宜每 tick 两次 PM 全量查询）
    private var cachedVictims: Set<String> = emptySet()
    private var victimsCachedAt = 0L
    private var cachedLaunchable: Set<String> = emptySet()
    private var launchableCachedAt = 0L
    // 持续策略逐包杀冷却：杀不死（ROM 拒绝/事件残留）时避免每 tick 打 hide 脉冲
    private val lastPoliceKill = mutableMapOf<String, Long>()
    // 惩罚模式全量盲杀节流
    private var lastPunishKill = 0L
    // 踢回逐包冷却
    private val lastKickAt = mutableMapOf<String, Long>()
    // 亮屏即时唤醒信号：息屏慢 tick 期间点亮屏幕立刻恢复快 tick
    @Volatile private var wakeSignal: CompletableDeferred<Unit>? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) tracker.onScreenOff() else wakeSignal?.complete(Unit)
        }
    }

    /**
     * 息屏慢 tick 期间开始播放要立刻唤醒：否则后台播放最长 30 秒才被发现，
     * 比省电改动前的 5 秒明显放宽，削弱「锁屏听歌不耗额度」的封堵。
     */
    private val playbackCallback = object : android.media.AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(
            configs: MutableList<android.media.AudioPlaybackConfiguration>,
        ) {
            wakeSignal?.complete(Unit)
        }
    }

    // 服务是「刚开机」启动的（而非白天被系统杀掉后重建），决定 10 秒清扫是否连前台一起强杀
    private val isFreshBoot: Boolean
        get() = android.os.SystemClock.elapsedRealtime() < FRESH_BOOT_WINDOW_MS

    override fun onCreate() {
        super.onCreate()
        tracker = ForegroundTracker(packageName)
        usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        power = getSystemService(Context.POWER_SERVICE) as PowerManager
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        lock = LockController(applicationContext)
        repo = SettingsRepository(applicationContext)
        appKiller = AppKiller(applicationContext, lock)
        quotaNotifier = QuotaNotifier(applicationContext)
        floatingHome = com.lockphone.ui.FloatingHomeButton(this)
        audit = com.lockphone.audit.AuditLog(applicationContext)
        reportDispatcher = com.lockphone.mail.ReportDispatcher(applicationContext, repo, audit)
        serviceStartMs = System.currentTimeMillis()
        // 回放起点不早于本次开机时刻：重启后进程全死，重启前的 RESUMED/FGS 事件是脏状态，
        // 混入会把早已不在跑的包留在 fgsRunning，给持续策略制造永久误杀目标
        val bootTimeMs = serviceStartMs - android.os.SystemClock.elapsedRealtime()
        lastQueryTime = maxOf(serviceStartMs - INITIAL_LOOKBACK_MS, bootTimeMs)
        startForeground(NOTIF_ID, buildNotification())
        com.lockphone.boot.GuardAlarm.schedule(this)
        registerReceiver(
            screenReceiver,
            IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) },
        )
        audio.registerAudioPlaybackCallback(playbackCallback, null)
        scope.launch {
            // 临时退出不跨重启：重启后家长会话已不存在，残留的暂停标志会把持续策略
            // 恰好在最需要的开机空窗期关掉（慢机型上服务可能先于 MainActivity 恢复跑起来）
            if (isFreshBoot) {
                repo.setGuardPaused(false)
                // 临时退出状态下重启自愈：临时退出清掉了持久 HOME，若停在该状态重启，
                // 开机桌面会落回系统桌面、锁定完全失效——这里无条件重建全套锁定策略并夺回桌面
                lock.applyPolicies(repo.usageSnapshot().whitelist)
                kickToLauncher()
                audit.record(com.lockphone.audit.AuditType.BOOT)
            }
            // 开机空窗兜底第一步：守护刚起来先轻杀一轮纯后台进程
            // （抢开的应用此刻可能还在前台杀不掉，10 秒后的强力清杀负责收尾，见 loop）
            withContext(Dispatchers.IO) { appKiller.killBackground(killableVictims()) }
            loop()
        }
    }

    private suspend fun loop() {
        var firstRun = true
        while (scope.isActive) {
            // 单次 tick 异常不允许拖死整个守护循环（此前一次抛异常就全线停摆，
            // 锁定/计时/清扫同时失效且服务通知还挂着，外表看不出已瘫痪）
            try {
                firstRun = tickOnce(firstRun)
                consecutiveTickErrors = 0
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "tick 异常，守护继续", t)
                // 「通知栏显示运行中、实际全线瘫痪」是最坏的失败模式，连续异常必须告警
                consecutiveTickErrors++
                if (consecutiveTickErrors == TICK_ERROR_ALERT_THRESHOLD) {
                    runCatching {
                        audit.record(
                            com.lockphone.audit.AuditType.GUARD_EXCEPTION,
                            t::class.java.simpleName,
                        )
                    }
                }
            }
            // 省电：息屏且无音频播放时没有可计时/可踢回的对象，放慢到 30s；
            // 亮屏广播会立即打断慢等待恢复 5s 快 tick
            val idle = !power.isInteractive && !audio.isMusicActive
            val tickMs = (if (idle) IDLE_TICK_SECONDS else TICK_SECONDS) * 1000L
            val signal = CompletableDeferred<Unit>()
            wakeSignal = signal
            withTimeoutOrNull(tickMs) { signal.await() }
        }
    }

    /** 返回下一轮的 firstRun 值 */
    private suspend fun tickOnce(firstRun: Boolean): Boolean {
        refreshForeground()
        reconcileVisible()
        // 踢回冷却只对「仍赖在可见集合里的包」有效：踢回后入侵包收到 PAUSED 即离开集合，
        // 若冷却继续生效，孩子秒重开就能稳定白拿一轮 15 秒。顺带收敛这张 map
        lastKickAt.keys.retainAll(visiblePkgs)
        val interactive = power.isInteractive
        val fg = if (!interactive) null else visiblePkgs.firstOrNull()
        val now = System.currentTimeMillis()
        // 回收要在读快照之前完成，否则本 tick 后续判定仍拿着 guardPaused=true 的旧快照，
        // 「已恢复锁定」却整轮不执行任何管控
        val snapshot = recoverIfPauseExpired(repo.usageSnapshot(), now)

        val out = TimeAccountant.tick(
            TickInput(
                nowMillis = now,
                zoneId = ZoneId.systemDefault(),
                storedDate = snapshot.date,
                usedSeconds = snapshot.used,
                bonusSeconds = snapshot.bonus,
                suspended = snapshot.suspended,
                quotaMinutes = snapshot.quota,
                activePkgs = activePkgs(interactive),
                tickSeconds = TICK_SECONDS,
            ),
        )

        // 用 tick 计算后的配额挂起集（含本轮刚超额的）做 curfew 解挂排除，避免时序上误解挂
        handleCurfew(now, interactive, out.suspended, snapshot)
        police(now, interactive, snapshot)
        guardUsageAccess(now, snapshot, out.suspended)
        enforceSchedule(now, interactive, snapshot, out.suspended)
        if (interactive && !snapshot.guardPaused) kickIntruders(now, snapshot)
        // 锁定掉线自愈：lock task 掉线后「看起来锁着实际没锁」——通知栏、任意应用启动全放开，
        // 且没有任何迹象。每 tick 检查这个全局不变量，成本极低
        if (!snapshot.guardPaused && lock.isDeviceOwner && lock.isLockTaskInactive) {
            kickToLauncher()
            audit.record(com.lockphone.audit.AuditType.LOCKTASK_LOST, "", now)
        }
        dispatchReportsIfDue(now)

        // 重启兜底：首轮重新套用仍处挂起态的应用（含时段/惩罚挂起），并强杀防止重启后进程复活
        if (firstRun) {
            val allSuspended = out.suspended + snapshot.windowSuspended + snapshot.punishSuspended
            allSuspended.forEach { lock.setPackageSuspended(it, true) }
            forceStopTracked(allSuspended)
        }

        // 跨天解挂只解「仅因配额挂起」的：时段外/惩罚中的应用保持挂起
        (out.toUnsuspend - snapshot.windowSuspended - snapshot.punishSuspended)
            .forEach { lock.setPackageSuspended(it, false) }
        out.toSuspend.forEach { enforce(it) }
        out.warns.forEach { (pkg, remainingMin) -> warn(pkg, remainingMin) }
        if (out.changed) {
            repo.applyUsage(out.date, out.usedSeconds, out.bonusSeconds, out.suspended)
        }

        notifyIfNewlyActivated(fg, snapshot, out)
        lastNotifiedPkg = fg

        // 悬浮返回键：孩子在别的应用里时提供回锁定桌面的入口（HOME 键被 ROM 吞，见 FloatingHomeButton）；
        // 家长临时退出期间不显示，避免挡住家长操作
        floatingHome.setVisible(fg != null && !snapshot.guardPaused)

        // 开机空窗兜底第二步：启动约 10 秒后（锁定桌面已接管、抢开的应用已退到后台）
        // 强力清杀一轮，把开机空窗期预加载的应用（含带播放服务的）全部杀死
        // 刚开机（含白名单在内全杀，连前台一起，堵开机抢开的一切应用）；
        // 服务白天被系统重建时才豁免前台——孩子可能正当使用白名单应用，避免误杀
        if (!bootSweepDone && now - serviceStartMs >= BOOT_SWEEP_DELAY_MS) {
            killAllBackground(strongKillFg = isFreshBoot)
            bootSweepDone = true
        }

        return false
    }

    /**
     * 封锁一切非白名单的可打开应用（系统设置、vivo 浏览器/应用商店/快应用/游戏中心、系统桌面等）。
     * 判据用「有桌面图标或是桌面」而非包名清单：既覆盖全部系统应用，又天然排除来电界面、
     * 权限弹窗这类无图标的系统组件，不会误踢。
     */
    private suspend fun kickIntruders(now: Long, snapshot: UsageSnapshot) {
        val intruders = visiblePkgs.filter {
            it !in snapshot.whitelist && it !in ALWAYS_ALLOWED && it in cachedLaunchable(now)
        }
        // 逐包冷却：系统应用踢回后不会消失（只是回到后台），无冷却会每 tick 打一次
        // startActivity；冷却也给「白名单应用跳到选择器再返回」留出缓冲
        val due = intruders.filter { now - (lastKickAt[it] ?: 0L) >= KICK_COOLDOWN_MS }
        if (due.isEmpty()) return
        due.forEach { lastKickAt[it] = now }
        kickToLauncher()
        audit.record(
            com.lockphone.audit.AuditType.SETTINGS_BLOCKED,
            due.joinToString { appLabel(this, it) },
            now,
        )
    }

    /**
     * 临时退出自动回收：家长退出后忘记回来，锁定会无限期失效（police/惩罚/时段全停、
     * 桌面落回系统桌面）。超时则重建全套锁定并夺回桌面，返回回收后的新快照。
     */
    private suspend fun recoverIfPauseExpired(snapshot: UsageSnapshot, now: Long): UsageSnapshot {
        val expired = snapshot.guardPaused && snapshot.guardPausedAt > 0 &&
            now - snapshot.guardPausedAt >= GUARD_PAUSE_TIMEOUT_MS
        if (!expired) return snapshot
        repo.setGuardPaused(false)
        lock.applyPolicies(snapshot.whitelist)
        kickToLauncher()
        android.util.Log.i(TAG, "临时退出超时，自动恢复锁定")
        audit.record(com.lockphone.audit.AuditType.PARENT_EXIT_TIMEOUT, "", now)
        return repo.usageSnapshot()
    }

    /**
     * 邮件调度必须脱离 tick 主循环：SMTP 三段超时各 20 秒，网络不通时同步等待会把守护
     * 卡住近一分钟——恰好是重启抢跑窗口。这里 fire-and-forget 到 IO，并用 job 存活状态
     * 防止上一轮还没发完就重入。
     */
    private fun dispatchReportsIfDue(now: Long) {
        if (now - lastDispatchAt < DISPATCH_INTERVAL_MS) return
        if (dispatchJob?.isActive == true) return
        lastDispatchAt = now
        dispatchJob = scope.launch(Dispatchers.IO) {
            runCatching { reportDispatcher.dispatch(now, ZoneId.systemDefault()) }
                .onFailure { android.util.Log.w(TAG, "邮件调度异常", it) }
        }
    }

    private fun refreshForeground() {
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(lastQueryTime, now)
        val e = UsageEvents.Event()
        while (events.getNextEvent(e)) {
            when (e.eventType) {
                UsageEvents.Event.FOREGROUND_SERVICE_START -> fgsRunning += e.packageName
                UsageEvents.Event.FOREGROUND_SERVICE_STOP -> fgsRunning -= e.packageName
                else -> tracker.onEvent(e.eventType, e.packageName, e.className.orEmpty())
            }
        }
        lastQueryTime = now
    }

    /** 当前可见应用集合（不含本 APP）。分屏/小窗时可能多于一个。 */
    private val visiblePkgs: Set<String>
        get() = tracker.visiblePackages - packageName

    /**
     * 强杀统一入口：被 force-stop 的应用不再发 PAUSED/STOPPED，必须同步告知 tracker，
     * 否则死包永久留在可见集合里，每 tick 误判为「孩子还在用」→ 无限踢回 + 凭空扣配额。
     *
     * 只把 hide 策略写入成功的包立刻交给 tracker：vivo 会拒绝 hide，杀不掉却照样 onKilled 的话，
     * 应用还活在前台就已从可见集合消失，且它不会再发 RESUMED → 计时/踢回/police 全部不再命中。
     * 被拒的包留在集合里，由下一 tick 的 [reconcileTrackedState] 用真实进程状态收尾。
     */
    private fun forceStopTracked(pkgs: Collection<String>) {
        if (pkgs.isEmpty()) return
        val killed = appKiller.forceStop(pkgs)
        tracker.onKilled(killed)
        // 死进程的前台服务不会发 STOP 事件，不同步清理会让它在别的应用放音频时被当成后台播放
        fgsRunning -= killed
    }

    /**
     * 用真实进程状态校正可见集合：被强杀/崩溃/被系统回收的应用不发 PAUSED/STOPPED，服务重建时
     * 还会回放最多 24 小时事件，只靠事件会让早已不在前台的包永久驻留——孩子没开也每 tick
     * 扣 5 秒、每轮空踢。（`fgsRunning` 的同类问题在 [dropDeadTargets] 里收口。）
     *
     * 门槛是「现在真的可见」而不是「进程还在」：`getPackageImportance` 取的是整个包里最活跃的
     * 进程，很多应用带常驻推送子进程（实测多邻国的 `:pushservice`），主进程被回收后推送进程
     * 还活着，按「进程还在」判就会被永久计时。真机实测前台应用是 TOP(100)、分屏次焦最差
     * VISIBLE(200)，所以 200 这条线不会误剔正在用的应用；严格大于不能写成 >=。
     */
    private suspend fun reconcileVisible() {
        val visible = visiblePkgs
        if (visible.isEmpty()) return
        val stale = withContext(Dispatchers.IO) {
            visible.filter { appKiller.importance(it) > IMPORTANCE_VISIBLE }
        }
        if (stale.isEmpty()) return
        tracker.onKilled(stale)
        android.util.Log.i(TAG, "剔除失效可见包: ${stale.joinToString()}")
    }

    /**
     * 剔掉进程已消失的强杀目标。`fgsRunning` 只增不减：死进程的前台服务不发
     * FOREGROUND_SERVICE_STOP，24 小时事件回放还会把早就死掉的包塞回来。不筛就会每 30 秒
     * 对死包空打一发 hide 脉冲——hide/unhide 会广播 PACKAGE_REMOVED/ADDED，桌面图标闪一下、
     * 白耗电，而且 `lastPoliceKill` 永不过期，这个循环到进程重启才停。
     *
     * 在真要动手的地方筛而不是每 tick 全量扫 `fgsRunning`：binder 调用次数只等于本轮要杀的包数。
     */
    private suspend fun dropDeadTargets(pkgs: Collection<String>): List<String> {
        if (pkgs.isEmpty()) return emptyList()
        val (dead, alive) = withContext(Dispatchers.IO) {
            pkgs.partition { appKiller.importance(it) == IMPORTANCE_GONE }
        }
        if (dead.isNotEmpty()) fgsRunning -= dead.toSet()
        return alive
    }

    /**
     * 本 tick 活跃应用集合。亮屏取全部可见应用（分屏/小窗下同时计时）；息屏且仍在放音频时
     * 视为后台播放继续计时，堵住「锁屏听歌不耗额度」的绕过口子。
     * 息屏归因用「最近前台候选 ∩ 有前台服务在跑」精确锁定放歌的那个包——只用并集会把可见集合 +
     * 最近 3 个包一起计时，息屏放一首歌同时扣掉 4 个应用的配额（minSdk 29 保证有 FGS 事件可交）。
     */
    private fun activePkgs(interactive: Boolean): Set<String> {
        if (interactive) return visiblePkgs
        if (!audio.isMusicActive) return emptySet()
        return (tracker.backgroundCandidates - packageName).intersect(fgsRunning)
    }

    private suspend fun enforce(pkg: String) {
        lock.setPackageSuspended(pkg, true)
        // 挂起只禁再次打开，杀不掉已在跑的前台服务（音乐继续播的根因），补强杀
        forceStopTracked(listOf(pkg))
        kickToLauncher()
        Toast.makeText(this, "「${appLabel(this, pkg)}」今天的时间用完啦", Toast.LENGTH_LONG).show()
        audit.record(com.lockphone.audit.AuditType.QUOTA_EXCEEDED, appLabel(this, pkg))
    }

    private fun kickToLauncher() {
        startActivity(
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /**
     * 非授权时段：写回状态供 UI 观察，把仍在前台的应用踢回锁定页；
     * 按间隔全量「挂起 + 无条件强杀」清扫。挂起阻止被杀应用重开与自启复活——
     * 媒体类应用（如 DS audio）被杀后常由粘性服务自动重启续播，只杀不挂堵不住。
     * 时段结束（含临时解锁）自动解挂，配额挂起的除外。
     */
    private suspend fun handleCurfew(
        now: Long,
        interactive: Boolean,
        quotaSuspended: Set<String>,
        usage: UsageSnapshot,
    ) {
        val snap = repo.curfewSnapshot()
        val out = CurfewPolicy.evaluate(
            CurfewInput(now, ZoneId.systemDefault(), snap.enabled, snap.windows, snap.tempUnlockUntil),
        )
        if (out.curfewActive != lastCurfewActive) {
            android.util.Log.i(TAG, "curfew 状态切换 → ${out.curfewActive}")
            repo.setCurfewActive(out.curfewActive)
            lastCurfewActive = out.curfewActive
        }
        if (!out.curfewActive) {
            if (snap.suspendedByCurfew.isNotEmpty()) {
                // 时段结束解挂时，配额超额/时段外/惩罚中的应用保持挂起
                liftCurfewSuspension(
                    snap.suspendedByCurfew,
                    quotaSuspended + usage.windowSuspended + usage.punishSuspended,
                )
            }
            return
        }
        // 踢回条件放宽到「前台不是本 APP」：不依赖 fg 探测结果，startActivity 被 ROM
        // 拦截时也会每 tick 重试；真正的兜底是下面清扫把前台应用直接杀掉、跌回锁定桌面
        if (interactive && visiblePkgs.isNotEmpty()) kickToLauncher()
        if (KillPlanner.sweepDue(now, lastKillSweep, snap.killIntervalSec)) {
            curfewSweep(now, snap.suspendedByCurfew)
            lastKillSweep = now
        }
    }

    /** 锁定期清扫：先批量挂起全部第三方（防重开/防复活），再无条件逐包强杀。
     *  v8 按 fgsRunning 探测结果杀，探测漏一个（事件缺失、hide 被拒后还被移出集合）
     *  该包整个锁定期都杀不掉——DS audio 锁定期继续播放的根因。 */
    private suspend fun curfewSweep(now: Long, alreadySuspended: Set<String>) {
        val victims = cachedVictims(now)
        // 先记账再动 OS 状态：中途进程被杀也不会出现「已挂起但没记录」漏解挂的包
        if (!alreadySuspended.containsAll(victims)) {
            repo.setCurfewSuspended(alreadySuspended + victims)
        }
        withContext(Dispatchers.IO) {
            lock.setPackagesSuspended(victims, true)
            appKiller.killBackground(victims)
            forceStopTracked(victims)
        }
        android.util.Log.i(TAG, "curfew 清扫完成，共 ${victims.size} 个包")
        audit.record(com.lockphone.audit.AuditType.CURFEW_SWEEP, "${victims.size} 个应用", now)
    }

    /** 时段结束/临时解锁：解除锁定期挂起（keepSuspended 里的保持），并兜底清 hide 残留 */
    private suspend fun liftCurfewSuspension(suspendedByCurfew: Set<String>, keepSuspended: Set<String>) {
        withContext(Dispatchers.IO) {
            lock.setPackagesSuspended(suspendedByCurfew - keepSuspended, false)
            suspendedByCurfew.forEach { lock.ensureUnhidden(it) }
        }
        repo.setCurfewSuspended(emptySet())
        android.util.Log.i(TAG, "curfew 结束，解除 ${suspendedByCurfew.size} 个包的挂起")
    }

    /**
     * 权限守卫（堵「设置里关掉使用情况访问」绕过）：权限一丢守护就全线失明——
     * 计时归零、后台播放与前台探测全空，外表却一切正常。对策是把失明变成惩罚：
     * 挂起并强杀全部依赖计时的应用（配了额的 + 非白名单第三方），挂醒目常驻通知，
     * 权限恢复后自动解挂。家长临时退出期间不惩罚。
     */
    private suspend fun guardUsageAccess(now: Long, snapshot: UsageSnapshot, quotaSuspended: Set<String>) {
        val granted = hasUsageStatsAccess(this)
        if (!granted && !snapshot.guardPaused) {
            val targets = cachedVictims(now)
                .filter { it in snapshot.quota || it !in snapshot.whitelist }
                .toSet()
            // 先记账再动 OS 状态（同 curfewSweep 的崩溃安全顺序）
            if (!snapshot.punishSuspended.containsAll(targets)) {
                repo.setPunishSuspended(snapshot.punishSuspended + targets)
            }
            // 挂起幂等每 tick 补；强杀 hide 脉冲较重，按间隔节流（失明期探测不到目标，只能盲杀全量）
            withContext(Dispatchers.IO) {
                lock.setPackagesSuspended(targets, true)
                if (now - lastPunishKill >= PUNISH_KILL_INTERVAL_MS) {
                    lastPunishKill = now
                    forceStopTracked(targets)
                }
            }
            quotaNotifier.notifyPermissionLost()
            audit.record(com.lockphone.audit.AuditType.USAGE_ACCESS_LOST, "已挂起 ${targets.size} 个应用", now)
        } else if (granted && snapshot.punishSuspended.isNotEmpty()) {
            val curfewSuspended = repo.curfewSnapshot().suspendedByCurfew
            val keep = quotaSuspended + snapshot.windowSuspended + curfewSuspended
            withContext(Dispatchers.IO) {
                lock.setPackagesSuspended(snapshot.punishSuspended - keep, false)
            }
            repo.setPunishSuspended(emptySet())
            quotaNotifier.cancelPermissionLost()
            android.util.Log.i(TAG, "使用情况访问权限恢复，解除惩罚挂起")
            audit.record(com.lockphone.audit.AuditType.USAGE_ACCESS_RESTORED, "", now)
        }
    }

    /**
     * 每应用可用时段执行：时段外挂起+强杀+踢回锁定桌面，进入时段自动解挂
     * （配额超额/惩罚/锁定期挂起的保持）。家长临时退出期间暂停。
     */
    private suspend fun enforceSchedule(
        now: Long,
        interactive: Boolean,
        snapshot: UsageSnapshot,
        quotaSuspended: Set<String>,
    ) {
        if (snapshot.guardPaused) return
        val blocked = AppSchedulePolicy.blocked(
            now, ZoneId.systemDefault(), snapshot.weekdayWindows, snapshot.weekendWindows,
        )
        val newlyBlocked = blocked - snapshot.windowSuspended
        val newlyFree = snapshot.windowSuspended - blocked
        if (newlyBlocked.isNotEmpty() || newlyFree.isNotEmpty()) {
            repo.setWindowSuspended(blocked)
            val curfewSuspended = repo.curfewSnapshot().suspendedByCurfew
            // punish 集合必须现读：同 tick 前面的 guardUsageAccess 可能刚清空它，
            // 用开头的过期 snapshot 会把「惩罚刚解除+时段刚开始」的应用双向互斥成永久挂起
            val freshPunish = repo.usageSnapshot().punishSuspended
            val keep = quotaSuspended + freshPunish + curfewSuspended
            withContext(Dispatchers.IO) {
                lock.setPackagesSuspended(newlyBlocked, true)
                forceStopTracked(newlyBlocked)
                lock.setPackagesSuspended(newlyFree - keep, false)
            }
            android.util.Log.i(TAG, "时段执行：封锁 $newlyBlocked，恢复 $newlyFree")
        }
        // 持续收口：时段外应用仍在跑（挂起杀不掉存量前台服务）→ 节流强杀
        val offenders = blocked.intersect(fgsRunning + visiblePkgs)
        val due = offenders.filter { now - (lastPoliceKill[it] ?: 0L) >= POLICE_KILL_COOLDOWN_MS }
        val targets = dropDeadTargets(due)
        if (targets.isNotEmpty()) {
            targets.forEach { lastPoliceKill[it] = now }
            withContext(Dispatchers.IO) { forceStopTracked(targets) }
        }
        val blockedVisible = blocked.intersect(visiblePkgs)
        if (interactive && blockedVisible.isNotEmpty()) {
            kickToLauncher()
            val names = blockedVisible.joinToString { appLabel(this, it) }
            Toast.makeText(this, "「$names」现在不在可用时段", Toast.LENGTH_LONG).show()
            audit.record(com.lockphone.audit.AuditType.SCHEDULE_BLOCKED, names, now)
        }
    }

    /**
     * 持续策略（堵「重启抢跑」绕过）：慢机型重启后，趁本 APP 尚未接管的空窗可以抢开
     * 任意应用再退到后台，一次性开机清扫赌时点赌不赢。空窗结束后这些应用必然落入
     * 两类，每 tick 持续收口，与开机时点无关：
     * 1. 前台是非白名单第三方 → 强杀并踢回锁定桌面（任何时段都不许用）；
     * 2. 后台还挂着前台服务的第三方（典型 = 后台播放器，无法归因计时）→ 强杀。
     * 家长临时退出锁定期间暂停，避免误杀家长正常使用的应用。
     */
    private suspend fun police(now: Long, interactive: Boolean, snapshot: UsageSnapshot) {
        if (snapshot.guardPaused || !lock.isDeviceOwner) return
        val victims = cachedVictims(now)
        val visible = visiblePkgs
        val offenders = mutableSetOf<String>()
        // 分屏下可见的每个包都要判定：只看最后 resume 的那个会放过并排跑着的非白名单应用
        val visibleOffenders = visible.filter { it in victims && it !in snapshot.whitelist }
        if (visibleOffenders.isNotEmpty()) {
            offenders += visibleOffenders
            if (interactive) kickToLauncher()
        }
        offenders += victims.intersect(fgsRunning) - visible
        val due = offenders.filter { now - (lastPoliceKill[it] ?: 0L) >= POLICE_KILL_COOLDOWN_MS }
        val targets = dropDeadTargets(due)
        if (targets.isEmpty()) return
        targets.forEach { lastPoliceKill[it] = now }
        withContext(Dispatchers.IO) { forceStopTracked(targets) }
        android.util.Log.i(TAG, "police 强杀: ${targets.joinToString()}")
        audit.record(
            com.lockphone.audit.AuditType.POLICE_KILL,
            targets.joinToString { appLabel(this, it) },
            now,
        )
    }

    // 缓存 5 分钟意味着新安装的应用最长 5 分钟后才进入查杀范围（锁定期装应用本身不可行，可接受），
    // 也隐性封顶了 curfewKillIntervalSec 对「新出现的包」的响应粒度；PM 全量枚举较重，延长缓存省电
    private suspend fun cachedVictims(now: Long): Set<String> {
        if (now - victimsCachedAt >= VICTIMS_CACHE_MS) {
            cachedVictims = withContext(Dispatchers.IO) { killableVictims() }
            victimsCachedAt = now
        }
        return cachedVictims
    }

    /** 可打开应用清单同样按 PM 全量查询，缓存复用同一间隔 */
    private suspend fun cachedLaunchable(now: Long): Set<String> {
        if (now - launchableCachedAt >= VICTIMS_CACHE_MS) {
            cachedLaunchable = withContext(Dispatchers.IO) { appKiller.launchablePackages() }
            launchableCachedAt = now
        }
        return cachedLaunchable
    }

    /** 开机清扫：先轻杀全部第三方，再强杀探测到仍活跃的顽固包（前台服务，
     *  strongKillFg=true 时含前台应用）。包枚举与逐包 Binder 调用较重，切到 IO 线程避免卡桌面。 */
    private suspend fun killAllBackground(strongKillFg: Boolean) {
        val fgExtra = if (strongKillFg) visiblePkgs else emptySet()
        withContext(Dispatchers.IO) {
            val victims = killableVictims()
            appKiller.killBackground(victims)
            forceStopTracked(victims.intersect(fgsRunning + fgExtra))
        }
    }

    private fun killableVictims(): Set<String> =
        KillPlanner.killable(
            KillFilterInput(
                candidates = appKiller.installedPackages(),
                selfPackage = packageName,
                systemPackages = appKiller.systemPackages(),
                exemptPackages = setOfNotNull(appKiller.defaultImePackage()),
            ),
        )

    /** 受限应用切到前台的那个 tick，弹一次醒目限额通知 */
    private fun notifyIfNewlyActivated(fg: String?, snapshot: UsageSnapshot, out: TickOutput) {
        if (fg == null || fg == lastNotifiedPkg) return
        val quotaMin = snapshot.quota[fg] ?: return
        if (fg in out.suspended) return
        val usedSec = out.usedSeconds[fg] ?: 0
        val bonusSec = out.bonusSeconds[fg] ?: 0
        val remainingMin = ((quotaMin * 60 + bonusSec - usedSec + 59) / 60).coerceAtLeast(0)
        quotaNotifier.notifyActivated(fg, quotaMin, remainingMin)
    }

    private fun warn(pkg: String, remainingMin: Int) {
        quotaNotifier.notifyWarning(pkg, remainingMin)
    }

    private fun buildNotification(): Notification {
        val mgr = getSystemService(NotificationManager::class.java)
        // IMPORTANCE_MIN 的前台服务在 vivo 眼里近似可冻结的后台进程，是智能冻结的优先目标；
        // 升到 LOW（状态栏可见、不响铃）提高进程存活权重。渠道重要性建后不可改，换新 id
        mgr.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "时间守护", NotificationManager.IMPORTANCE_LOW),
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("时间守护运行中")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { audio.unregisterAudioPlaybackCallback(playbackCallback) }
        floatingHome.setVisible(false)
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "TimeGuard"
        private const val LEGACY_CHANNEL_ID = "time_guard"
        private const val CHANNEL_ID = "time_guard_v2"
        private const val NOTIF_ID = 1002
        private const val TICK_SECONDS = 5
        private const val IDLE_TICK_SECONDS = 30
        private const val BOOT_SWEEP_DELAY_MS = 10_000L
        private const val VICTIMS_CACHE_MS = 300_000L
        private const val POLICE_KILL_COOLDOWN_MS = 30_000L
        private const val PUNISH_KILL_INTERVAL_MS = 30_000L
        private const val GUARD_PAUSE_TIMEOUT_MS = 15 * 60_000L
        private const val TICK_ERROR_ALERT_THRESHOLD = 3
        private const val DISPATCH_INTERVAL_MS = 60_000L
        private const val KICK_COOLDOWN_MS = 15_000L

        // 通讯类应用即使不在白名单也绝不踢回：这些界面有桌面图标，踢回会导致接不了电话、
        // 关不掉闹钟——属于「手机不可用」级别的误伤，安全底线必须留出
        private val ALWAYS_ALLOWED = setOf(
            "com.android.dialer",
            "com.android.contacts",
            "com.android.incallui",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.emergency",
        )

        // 开机后 10 分钟内启动的服务视为「刚开机」（旧手机启动慢，窗口放宽）
        private const val FRESH_BOOT_WINDOW_MS = 10 * 60_000L

        // 回溯 24 小时：按时间序重放事件后 currentFg/fgsRunning 收敛到当前真实状态。
        // 若只回溯几十秒，服务重建时跑了很久的音乐前台服务不会再发 START 事件，
        // fgsRunning 缺失导致息屏播放漏计时（重启绕过口子）
        private const val INITIAL_LOOKBACK_MS = 24 * 3600_000L
    }
}
