package com.lockphone.time

import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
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
    private var dispatchJob: kotlinx.coroutines.Job? = null

    // 前台包名跨 tick 记忆：仅在收到新的 RESUMED 事件时更新，空窗期保持不变，
    // 从而正确统计「停在应用里不动」的时长，堵住旧方案的绕过口子
    private lateinit var tracker: ForegroundTracker
    // 有前台服务在跑的包（API 29+ 由 UsageEvents 维护），用于识别息屏后台播放
    private val fgsRunning = mutableSetOf<String>()
    private var lastQueryTime = 0L
    private var lastCurfewActive: Boolean? = null
    private var lastNotifiedPkgs: Set<String> = emptySet()
    // 以下全部是「间隔/冷却」量，一律用 SystemClock.elapsedRealtime()（开机以来单调递增）
    // 而不是墙钟：墙钟被回拨后 `now - lastX` 恒为负，curfew 清扫、police、惩罚、超时回收、
    // 缓存刷新会一起永久不到期，整套管控静默停摆。开机计时不受任何时钟调整影响。
    //
    // 初值必须是 [NEVER] 而不是 0：elapsedRealtime 在开机时就是个小数（BOOT_COMPLETED 时
    // 通常才几十秒），拿 0 当「从未执行」会让 `elapsed - 0` 小于间隔阈值，于是开机后头几分钟
    // 全部节流项都判定为「还没到期」——victims 缓存不填充（police/清扫/惩罚全部拿到空集合）、
    // police 逐包冷却未过期（强杀不动手），恰好废掉开机抢跑窗口这道最要紧的防线。
    private var lastKillSweep = NEVER
    private var lastAlarmRearm = NEVER
    private var lastImeCheck = NEVER
    private var lastPunishKill = NEVER
    private var victimsCachedAt = NEVER
    private var launchableCachedAt = NEVER
    private var lastDispatchAt = NEVER
    private var serviceStartElapsed = 0L
    private var bootSweepDone = false
    // 把每轮循环换算成「真实经过秒数 + 该区间的活跃包」，替代按 tick 次数记账
    private val tickClock = TickClock()
    private val mediaProbe by lazy { MediaPlaybackProbe(audio, packageManager) }
    // 本次闹钟响铃的起点与「已报过警」标记（见 watchAlarmAbuse）
    private var alarmPlayingSince = NEVER
    private var alarmAbuseReported = false
    // 可杀第三方包缓存（枚举安装包较重，不宜每 tick 两次 PM 全量查询）
    private var cachedVictims: Set<String> = emptySet()
    private var cachedLaunchable: Set<String> = emptySet()
    // 持续策略逐包杀冷却：杀不死（ROM 拒绝/事件残留）时避免每 tick 打 hide 脉冲
    private val lastPoliceKill = mutableMapOf<String, Long>()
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
        serviceStartElapsed = android.os.SystemClock.elapsedRealtime()
        // 回放起点不早于本次开机时刻：重启后进程全死，重启前的 RESUMED/FGS 事件是脏状态，
        // 混入会把早已不在跑的包留在 fgsRunning，给持续策略制造永久误杀目标。
        // 这里必须用墙钟：queryEvents 的入参是墙钟时间轴
        val nowMs = System.currentTimeMillis()
        val bootTimeMs = nowMs - serviceStartElapsed
        lastQueryTime = maxOf(nowMs - INITIAL_LOOKBACK_MS, bootTimeMs)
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
        // 集合而非 firstOrNull：firstOrNull 取的是**最早插入**的包，分屏「不限时应用 + 限时应用」
        // 时通知恒发给不限时那个，真正该提醒的限时应用永远拿不到；且顺序会因重新 RESUMED 跳变，
        // 让单值去重失效、通知反复重弹
        val foreground = if (!interactive) emptySet() else visiblePkgs
        // now = 墙钟，只用于日期/时段判定与审计时间戳；elapsed = 开机以来单调时钟，
        // 全部间隔与冷却判定都走它（见字段区注释）
        val now = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        // 回收要在读快照之前完成，否则本 tick 后续判定仍拿着 guardPaused=true 的旧快照，
        // 「已恢复锁定」却整轮不执行任何管控
        val snapshot = recoverIfPauseExpired(repo.usageSnapshot(), now, elapsed)

        // 记账秒数必须实测：循环间隔会被亮屏广播、后台播放回调提前打断，也会在息屏时
        // 拉长到 IDLE_TICK_SECONDS，按 TICK_SECONDS 常量记会快于/慢于物理时间
        val window = tickClock.advance(elapsed, activePkgs(interactive, snapshot.mediaOnly))

        val out = TimeAccountant.tick(
            TickInput(
                nowMillis = now,
                zoneId = ZoneId.systemDefault(),
                storedDate = snapshot.date,
                usedSeconds = snapshot.used,
                bonusSeconds = snapshot.bonus,
                suspended = snapshot.suspended,
                quotaMinutes = snapshot.quota,
                activePkgs = window.pkgs,
                tickSeconds = window.seconds,
            ),
        )

        // 重启兜底：首轮重新套用仍处挂起态的应用（含时段/惩罚挂起），并强杀防止重启后进程复活。
        // 必须排在 enforceSchedule 之前：它拿的是本轮开头的快照，放在后面会把 enforceSchedule
        // 刚按当前时段解封的包又封回去，而记录已写成「已解封」，此后再没有路径会解开它
        if (firstRun) {
            val allSuspended = out.suspended + snapshot.windowSuspended + snapshot.punishSuspended
            allSuspended.forEach { lock.setPackageSuspended(it, true) }
            forceStopTracked(allSuspended)
        }

        // 用 tick 计算后的配额挂起集（含本轮刚超额的）做 curfew 解挂排除，避免时序上误解挂
        handleCurfew(now, elapsed, interactive, out.suspended, snapshot)
        police(now, elapsed, interactive, snapshot)
        guardUsageAccess(now, elapsed, snapshot, out.suspended)
        enforceSchedule(now, elapsed, interactive, snapshot, out.suspended)
        if (interactive && !snapshot.guardPaused) kickIntruders(now, elapsed, snapshot)
        // 锁定掉线自愈：lock task 掉线后「看起来锁着实际没锁」——通知栏、任意应用启动全放开，
        // 且没有任何迹象。每 tick 检查这个全局不变量，成本极低
        if (!snapshot.guardPaused && lock.isDeviceOwner && lock.isLockTaskInactive) {
            kickToLauncher()
            audit.record(com.lockphone.audit.AuditType.LOCKTASK_LOST, "", now)
        }
        verifyInputMethodPolicyIfDue(now, elapsed, snapshot)
        ensureAccessibility(snapshot)
        watchAlarmAbuse(now, elapsed, snapshot)
        dispatchReportsIfDue(now, elapsed)
        rearmHeartbeatIfDue(elapsed)

        // 跨天解挂只解「仅因配额挂起」的：时段外/惩罚中的应用保持挂起。
        // 解封失败的留在挂起集里，别让账本记成「已解开」而应用其实还打不开——跨天只发生一次，
        // 记错了就得等家长手动加时才有下一次解封机会
        val quotaStuck = withContext(Dispatchers.IO) {
            lock.unsuspendVerified(out.toUnsuspend - snapshot.windowSuspended - snapshot.punishSuspended)
        }
        out.toSuspend.forEach { enforce(it) }
        out.warns.forEach { (pkg, remainingMin) -> warn(pkg, remainingMin) }
        if (out.changed) {
            repo.applyUsage(out.date, out.usedSeconds, out.bonusSeconds, out.suspended + quotaStuck)
        }

        notifyIfNewlyActivated(foreground, snapshot, out)
        lastNotifiedPkgs = foreground

        // 悬浮返回键：孩子在别的应用里时提供回锁定桌面的入口（HOME 键被 ROM 吞，见 FloatingHomeButton）；
        // 家长临时退出期间不显示，避免挡住家长操作
        floatingHome.setVisible(foreground.isNotEmpty() && !snapshot.guardPaused)

        // 开机空窗兜底第二步：启动约 10 秒后（锁定桌面已接管、抢开的应用已退到后台）
        // 强力清杀一轮，把开机空窗期预加载的应用（含带播放服务的）全部杀死
        // 刚开机（含白名单在内全杀，连前台一起，堵开机抢开的一切应用）；
        // 服务白天被系统重建时才豁免前台——孩子可能正当使用白名单应用，避免误杀
        if (!bootSweepDone && elapsed - serviceStartElapsed >= BOOT_SWEEP_DELAY_MS) {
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
    private suspend fun kickIntruders(now: Long, elapsed: Long, snapshot: UsageSnapshot) {
        val intruders = visiblePkgs.filter {
            it !in snapshot.whitelist && it !in ALWAYS_ALLOWED && it in cachedLaunchable(elapsed)
        }
        if (intruders.isEmpty()) return
        // 默认输入法整包被豁免出查杀范围（杀了就没法打字），所以 police、curfew 清扫、
        // 惩罚盲杀都碰不到它——踢回是唯一还能起作用的手段，不能再给它 15 秒的白拿窗口。
        // 真机核实千问输入法本体是带 UC/夸克内核的完整联网 App 且有独立 LAUNCHER 图标，
        // 它跑到前台等于一个不受任何限制的浏览器在前台，必须让家长当场知道。
        val exempt = appKiller.defaultImePackage()
        val (exemptIntruders, others) = intruders.partition { it == exempt }
        // 逐包冷却：系统应用踢回后不会消失（只是回到后台），无冷却会每 tick 打一次
        // startActivity；冷却也给「白名单应用跳到选择器再返回」留出缓冲
        val othersDue = others.filter { elapsed - (lastKickAt[it] ?: NEVER) >= KICK_COOLDOWN_MS }
        val due = exemptIntruders + othersDue
        if (due.isEmpty()) return
        due.forEach { lastKickAt[it] = elapsed }
        kickToLauncher()
        if (exemptIntruders.isNotEmpty()) {
            audit.record(
                com.lockphone.audit.AuditType.EXEMPT_APP_FOREGROUND,
                exemptIntruders.joinToString { appLabel(this, it) },
                now,
            )
        }
        if (othersDue.isNotEmpty()) {
            audit.record(
                com.lockphone.audit.AuditType.SETTINGS_BLOCKED,
                othersDue.joinToString { appLabel(this, it) },
                now,
            )
        }
    }

    /**
     * 临时退出自动回收：家长退出后忘记回来，锁定会无限期失效（police/惩罚/时段全停、
     * 桌面落回系统桌面）。超时则重建全套锁定并夺回桌面，返回回收后的新快照。
     */
    private suspend fun recoverIfPauseExpired(
        snapshot: UsageSnapshot,
        now: Long,
        elapsed: Long,
    ): UsageSnapshot {
        // guardPausedAt 存的是 elapsedRealtime：它只需在同一次开机内有意义（fresh boot 会
        // 无条件把 guardPaused 复位），换来的是墙钟回拨时超时回收依然会触发
        val expired = snapshot.guardPaused && snapshot.guardPausedAt > 0 &&
            elapsed - snapshot.guardPausedAt >= GUARD_PAUSE_TIMEOUT_MS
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
    private fun dispatchReportsIfDue(now: Long, elapsed: Long) {
        if (elapsed - lastDispatchAt < DISPATCH_INTERVAL_MS) return
        if (dispatchJob?.isActive == true) return
        lastDispatchAt = elapsed
        // now 仍是墙钟：每日汇总的「到点了吗」判定与邮件里的时间戳都必须按真实日期算
        dispatchJob = scope.launch(Dispatchers.IO) {
            runCatching { reportDispatcher.dispatch(now, ZoneId.systemDefault()) }
                .onFailure { android.util.Log.w(TAG, "邮件调度异常", it) }
        }
    }

    /**
     * 幂等重排心跳闹钟。闹钟链是「收到广播 → 重排下一发」的自递归结构，此外只有服务
     * `onCreate` 排过一次——链条只要断一次（排定抛异常、ROM 拦掉一次广播、PendingIntent
     * 被系统清理），就再没有任何东西会重排它，而它存在的目的恰恰是「服务被冻结时拉活」，
     * 唯一的恢复路径（服务重建）正好是它自己负责防的场景。实际只有重启能修，且毫无迹象。
     *
     * 用 elapsedRealtime 判间隔：墙钟回拨会让这个节流永久不到期。
     */
    /**
     * 复核输入法准入策略是否真的生效。`setPermittedInputMethods` 返回 false 时 AOSP 直接
     * 不做任何改动（已启用的 IME 不在清单且非系统 IME），这是**静默的整体失效**——清单里
     * 包名写错一个字母，搜狗键盘里的小游戏和内置浏览器就全开了，而本机 ROM 丢弃第三方
     * 日志，原来那条 `Log.w` 从来没人读到过。所以要走审计 + 邮件告警。
     *
     * 顺带报出「清单里的包压根没装」——那是包名写错最常见的表现。
     */
    private suspend fun verifyInputMethodPolicyIfDue(
        now: Long,
        elapsed: Long,
        snapshot: UsageSnapshot,
    ) {
        if (snapshot.guardPaused || !lock.isDeviceOwner) return
        if (elapsed - lastImeCheck < IME_CHECK_INTERVAL_MS) return
        lastImeCheck = elapsed
        val micAllowed = repo.micAllowedNow()
        val (policies, missing) = withContext(Dispatchers.IO) {
            // 顺带把麦克风封锁也补一遍：这是「装了新输入法」的唯一收口点。MainActivity 那次
            // 只在 Activity 创建时跑，装新输入法后不会自动重跑，新输入法的录音权限会漏封。
            // 时钟的铃声素材封锁、逐包录音策略同理：系统升级、应用更新、家长退出锁定期间装的新包，
            // 都可能让权限状态回到默认，这里是唯一的补齐点
            lock.ensureInputMethodPolicies()
            lock.applyMicrophonePolicy(micAllowed)
            val ok = lock.setInputMethodsRestricted(true)
            val clocks = lock.denyExternalAudioForClocks()
            (ok to clocks) to lock.missingPermittedInputMethods()
        }
        val (ok, clocks) = policies
        if (ok && missing.isEmpty() && clocks.isNotEmpty()) return
        val detail = buildString {
            if (!ok) append("策略被系统拒绝")
            if (missing.isNotEmpty()) {
                if (isNotEmpty()) append("；")
                append("清单内未安装: ${missing.joinToString()}")
            }
            // 一个时钟都没解析到 = 铃声素材封锁整体没落地，孩子可以拿有声书当闹钟铃声听故事
            if (clocks.isEmpty()) {
                if (isNotEmpty()) append("；")
                append("未解析到时钟应用，铃声素材未封锁")
            }
        }
        audit.record(com.lockphone.audit.AuditType.INPUT_METHOD_POLICY_FAILED, detail, now)
    }

    /**
     * 无障碍掉了 = 粘贴管控三层全线失效，而本机 ROM 丢弃第三方日志，掉线不会有任何可见痕迹。
     * 有 WRITE_SECURE_SETTINGS 就直接写回去（孩子在系统设置里关不掉），
     * 写不回去说明 adb 授权没做，必须走 urgent 审计让家长当场知道。
     */
    private suspend fun ensureAccessibility(snapshot: UsageSnapshot) {
        if (snapshot.guardPaused) return
        val enabled = runCatching {
            android.provider.Settings.Secure.getString(
                contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull() ?: ""
        val masterOn = runCatching {
            android.provider.Settings.Secure.getInt(
                contentResolver,
                android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                0,
            )
        }.getOrDefault(0) == 1
        val listed = enabled.split(':').any { it.trim().equals(PASTE_SERVICE_ID, ignoreCase = true) }
        if (listed && masterOn) return

        val restored = runCatching {
            // 服务已在列表里但总开关是 0 也会走到这里（OEM 总开关与服务列表不同步清空）；
            // tick 是 5 秒一轮，若无条件拼接，一天上万次 tick 会把这个 secure setting
            // 撑成巨大的重复字符串，所以已命中就不再追加，只补写总开关
            val next = when {
                listed -> enabled
                enabled.isBlank() -> PASTE_SERVICE_ID
                else -> "$enabled:$PASTE_SERVICE_ID"
            }
            val ok1 = android.provider.Settings.Secure.putString(
                contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                next,
            )
            val ok2 = android.provider.Settings.Secure.putInt(
                contentResolver,
                android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                1,
            )
            ok1 && ok2
        }.getOrDefault(false)

        if (!restored) {
            audit.record(com.lockphone.audit.AuditType.ACCESSIBILITY_LOST, "写回失败")
        }
    }

    /**
     * 闹钟滥用兜底：把有声书设成闹钟铃声，就能不耗任何配额听故事——闹钟走 `STREAM_ALARM`，
     * 不计时、不受时段管控，音量也压不住（[com.lockphone.audio.VolumeGuardService] 只管
     * `STREAM_MUSIC`）。主力封堵是拒掉时钟读外部音频（见 `LockController.denyExternalAudioForClocks`），
     * 这里只在那层被绕过时兜底。
     *
     * 判据是**持续时长**：真闹钟一两分钟内一定被人关掉，拿它当播放器会连续响很久。
     *
     * **只告警不静音**：压 `STREAM_ALARM` 会让真闹钟叫不醒人，代价比漏检大得多。家长收到
     * 紧急邮件后自己处置。同一次响铃只报一次，别把家长邮箱刷爆。
     */
    private suspend fun watchAlarmAbuse(now: Long, elapsed: Long, snapshot: UsageSnapshot) {
        if (snapshot.guardPaused) return
        val playing = mediaProbe.alarmPlaying() ?: return
        if (!playing) {
            alarmPlayingSince = NEVER
            alarmAbuseReported = false
            return
        }
        if (alarmPlayingSince == NEVER) alarmPlayingSince = elapsed
        val heldMs = elapsed - alarmPlayingSince
        if (alarmAbuseReported || heldMs < ALARM_ABUSE_MS) return
        alarmAbuseReported = true
        audit.record(com.lockphone.audit.AuditType.ALARM_ABUSE, "已持续 ${heldMs / 1000} 秒", now)
    }

    private fun rearmHeartbeatIfDue(elapsed: Long) {
        if (elapsed - lastAlarmRearm < com.lockphone.boot.GuardAlarm.INTERVAL_MS) return
        lastAlarmRearm = elapsed
        com.lockphone.boot.GuardAlarm.schedule(this)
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
     *
     * [mediaOnly] 里的应用（音乐类）再按出声与否筛一道：亮屏挑歌、暂停后忘了退出不扣配额。
     */
    private suspend fun activePkgs(interactive: Boolean, mediaOnly: Set<String>): Set<String> {
        val active = when {
            interactive -> visiblePkgs + stillOnScreen()
            !audio.isMusicActive -> emptySet()
            else -> (tracker.backgroundCandidates - packageName).intersect(fgsRunning)
        }
        // 息屏那条路已经要求在出声，只有亮屏需要再按「仅播放计时」筛一道
        if (!interactive) return active
        val idle = MediaGate.idlePackages(
            candidates = active.intersect(mediaOnly),
            playing = mediaProbe.playingPackages(),
            anyAudio = audio.isMusicActive,
        )
        return active - idle
    }

    /**
     * 事件说「已离开前台」但进程状态说「还在屏幕上」的包。补上这一类，亮屏计时才是对称的：
     * [reconcileVisible] 只用真实进程状态**剔除**幻影包，从不往回补，于是任何「画面还在、
     * 却收到了 PAUSED」的形态都能白拿时间——
     * - **画中画**：进 PiP 的 Activity 会走 `onPause`（发 ACTIVITY_PAUSED），视频照播；
     * - **分屏 / 小窗次焦侧**：Android 10 默认只有获焦 Activity 处于 RESUMED，另一侧是 PAUSED。
     *   孩子分屏摆「不限时应用 + 限时应用」、焦点留在不限时那侧，限时应用整屏可见但一秒不扣。
     *
     * **必须排除 `IMPORTANCE_FOREGROUND_SERVICE`(125)**，尽管它数值上小于 VISIBLE(200)：
     * `getPackageImportance` 返回整个包里最活跃进程的值，纯后台但挂着前台服务的应用就是 125。
     * 不排除的话，微信这类常驻 FGS 应用只要进过 `recentPkgs`，孩子在用别的应用时它也会被
     * 每 tick 扣配额——正是这份文档反复警告的「幻影扣配额」，而且是最容易逼家长关掉管控的那种。
     * 上界仍与 [reconcileVisible] 对齐（`<= IMPORTANCE_VISIBLE`），两边判据互补不抖动。
     *
     * 残留缺口（已知、可接受）：分屏次焦侧的应用如果自己也在跑前台服务，包重要度会被 125
     * 压过 200，这里认不出来，那段时间漏计时。息屏放歌走的是另一条路（`activePkgs` 的
     * `backgroundCandidates ∩ fgsRunning`），不受影响。
     *
     * 候选只取 `recentPkgs`（最多 3 个），不做全量扫描——每 tick 最多 3 次 binder。
     */
    private suspend fun stillOnScreen(): Set<String> {
        val candidates = tracker.backgroundCandidates - packageName - visiblePkgs
        if (candidates.isEmpty()) return emptySet()
        // importanceOrNull 而非 importance：读不到进程状态时必须当「不在屏幕上」，
        // 否则最近用过的 3 个包会被无条件当成一直可见、每 tick 全部扣时间（见 AppKiller 注释）
        return withContext(Dispatchers.IO) {
            candidates.filterTo(mutableSetOf()) {
                val imp = appKiller.importanceOrNull(it) ?: return@filterTo false
                imp <= IMPORTANCE_VISIBLE && imp != IMPORTANCE_FOREGROUND_SERVICE
            }
        }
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
        elapsed: Long,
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
        // 家长临时退出期间不执行（与 police / enforceSchedule / kickIntruders 对齐）。
        // 漏这一条会让 curfew 时段内的临时退出在 5 秒内被自己撤销：踢回把 MainActivity
        // 拉到前台 → onResume 无条件 setGuardPaused(false) → 重新 enterLockTask，
        // 家长刚退出就被弹回来，装机流程（要求先临时退出）在 22:30 之后直接跑不通。
        // 状态写回留在这行之前，否则 UI 的锁定页判定会用过期值。
        if (usage.guardPaused) return
        // 踢回条件放宽到「前台不是本 APP」：不依赖 fg 探测结果，startActivity 被 ROM
        // 拦截时也会每 tick 重试；真正的兜底是下面清扫把前台应用直接杀掉、跌回锁定桌面
        if (interactive && visiblePkgs.isNotEmpty()) kickToLauncher()
        if (KillPlanner.sweepDue(elapsed, lastKillSweep, snap.killIntervalSec)) {
            curfewSweep(now, elapsed, snap.suspendedByCurfew)
            lastKillSweep = elapsed
        }
    }

    /** 锁定期清扫：先批量挂起全部第三方（防重开/防复活），再无条件逐包强杀。
     *  v8 按 fgsRunning 探测结果杀，探测漏一个（事件缺失、hide 被拒后还被移出集合）
     *  该包整个锁定期都杀不掉——DS audio 锁定期继续播放的根因。 */
    private suspend fun curfewSweep(now: Long, elapsed: Long, alreadySuspended: Set<String>) {
        val victims = cachedVictims(elapsed)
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
    private suspend fun guardUsageAccess(
        now: Long,
        elapsed: Long,
        snapshot: UsageSnapshot,
        quotaSuspended: Set<String>,
    ) {
        val granted = hasUsageStatsAccess(this)
        if (!granted && !snapshot.guardPaused) {
            val targets = cachedVictims(elapsed)
                .filter { it in snapshot.quota || it !in snapshot.whitelist }
                .toSet()
            // 先记账再动 OS 状态（同 curfewSweep 的崩溃安全顺序）
            if (!snapshot.punishSuspended.containsAll(targets)) {
                repo.setPunishSuspended(snapshot.punishSuspended + targets)
            }
            // 挂起幂等每 tick 补；强杀 hide 脉冲较重，按间隔节流（失明期探测不到目标，只能盲杀全量）
            withContext(Dispatchers.IO) {
                lock.setPackagesSuspended(targets, true)
                if (elapsed - lastPunishKill >= PUNISH_KILL_INTERVAL_MS) {
                    lastPunishKill = elapsed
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
        elapsed: Long,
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
            val curfewSuspended = repo.curfewSnapshot().suspendedByCurfew
            // punish 集合必须现读：同 tick 前面的 guardUsageAccess 可能刚清空它，
            // 用开头的过期 snapshot 会把「惩罚刚解除+时段刚开始」的应用双向互斥成永久挂起
            val freshPunish = repo.usageSnapshot().punishSuspended
            val keep = quotaSuspended + freshPunish + curfewSuspended
            val stuck = withContext(Dispatchers.IO) {
                lock.setPackagesSuspended(newlyBlocked, true)
                forceStopTracked(newlyBlocked)
                lock.unsuspendVerified(newlyFree - keep)
            }
            // 解挂失败的包留在记录里，下一轮 newlyFree 会再算上它继续重试；先写 blocked 再解挂
            // 会把「以为解开了、其实没解开」的包永久踢出重试范围，应用从此打不开
            repo.setWindowSuspended(blocked + stuck)
            android.util.Log.i(TAG, "时段执行：封锁 $newlyBlocked，恢复 $newlyFree，未解开 $stuck")
        }
        // 持续收口：封锁不再由系统 API 拦启动（见 LockController.setPackagesSuspended），
        // 桌面只管置灰禁点，从桌面以外的入口拉起全靠这里杀掉并踢回——配额用完的应用同样要收，
        // 否则超额后再打开就没人管了（原来是靠 suspend 拦住的）
        val blockedNow = blocked + quotaSuspended
        val offenders = blockedNow.intersect(fgsRunning + visiblePkgs)
        val due = offenders.filter { elapsed - (lastPoliceKill[it] ?: NEVER) >= POLICE_KILL_COOLDOWN_MS }
        val targets = dropDeadTargets(due)
        if (targets.isNotEmpty()) {
            targets.forEach { lastPoliceKill[it] = elapsed }
            withContext(Dispatchers.IO) { forceStopTracked(targets) }
        }
        val blockedVisible = blockedNow.intersect(visiblePkgs)
        if (interactive && blockedVisible.isNotEmpty()) {
            kickToLauncher()
            val names = blockedVisible.joinToString { appLabel(this, it) }
            val reason = if (blockedVisible.all { it in quotaSuspended }) "今日已用完" else "现在不在可用时段"
            Toast.makeText(this, "「$names」$reason", Toast.LENGTH_LONG).show()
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
    private suspend fun police(
        now: Long,
        elapsed: Long,
        interactive: Boolean,
        snapshot: UsageSnapshot,
    ) {
        if (snapshot.guardPaused || !lock.isDeviceOwner) return
        val victims = cachedVictims(elapsed)
        val visible = visiblePkgs
        val offenders = mutableSetOf<String>()
        // 分屏下可见的每个包都要判定：只看最后 resume 的那个会放过并排跑着的非白名单应用
        val visibleOffenders = visible.filter { it in victims && it !in snapshot.whitelist }
        if (visibleOffenders.isNotEmpty()) {
            offenders += visibleOffenders
            if (interactive) kickToLauncher()
        }
        // 后台前台服务这一类要减白名单：不减的话孩子切到别的应用时微信会被强杀（收不到消息）、
        // DS audio 的下载被打断。这不是绕过漏洞，但是最容易逼家长自己关掉整套管控的失效方式。
        // 白名单应用的后台播放由配额计时管（activePkgs 的息屏归因），不需要 police 兜。
        offenders += victims.intersect(fgsRunning) - visible - snapshot.whitelist
        val due = offenders.filter { elapsed - (lastPoliceKill[it] ?: NEVER) >= POLICE_KILL_COOLDOWN_MS }
        val targets = dropDeadTargets(due)
        if (targets.isEmpty()) return
        targets.forEach { lastPoliceKill[it] = elapsed }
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
    private suspend fun cachedVictims(elapsed: Long): Set<String> {
        if (elapsed - victimsCachedAt >= VICTIMS_CACHE_MS) {
            cachedVictims = withContext(Dispatchers.IO) { killableVictims() }
            victimsCachedAt = elapsed
        }
        return cachedVictims
    }

    /** 可打开应用清单同样按 PM 全量查询，缓存复用同一间隔 */
    private suspend fun cachedLaunchable(elapsed: Long): Set<String> {
        if (elapsed - launchableCachedAt >= VICTIMS_CACHE_MS) {
            cachedLaunchable = withContext(Dispatchers.IO) { appKiller.launchablePackages() }
            launchableCachedAt = elapsed
        }
        return cachedLaunchable
    }

    /** 开机清扫：先轻杀全部第三方，再强杀探测到仍活跃的顽固包（前台服务，
     *  strongKillFg=true 时含前台应用）。包枚举与逐包 Binder 调用较重，切到 IO 线程避免卡桌面。 */
    /**
     * 开机清扫：先轻杀全部第三方，再强杀探测到仍活跃的顽固包。
     *
     * 刻意**不**把轻杀目标交给 `tracker.onKilled`（审查文档 ⑨ 曾建议这么做，实际不能做）：
     * `killBackgroundProcesses` 对可见进程和带前台服务的进程都杀不掉，把整份 victims 报成
     * 「已杀」会犯两个方向的错——① 孩子正在前台用的应用被从可见集合抹掉，而它不会再发
     * RESUMED，计时/踢回/police 一起失明，这是完全逃逸；② 轻杀没杀死的音乐应用被移出
     * `recentPkgs`，息屏后台播放归因当场失效。轻杀本身没有任何「杀掉了」的可靠信号，
     * 所以这里的不对称是有意的：残留状态由 [reconcileVisible] 与 [dropDeadTargets] 用真实
     * 进程状态收尾，那才是唯一可信的真值源。
     */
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

    /** 受限应用切到前台的那个 tick，弹一次醒目限额提示。按集合逐包判定，分屏两侧都能收到 */
    private fun notifyIfNewlyActivated(
        foreground: Set<String>,
        snapshot: UsageSnapshot,
        out: TickOutput,
    ) {
        (foreground - lastNotifiedPkgs).forEach { pkg ->
            val quotaMin = snapshot.quota[pkg] ?: return@forEach
            if (pkg in out.suspended) return@forEach
            val usedSec = out.usedSeconds[pkg] ?: 0
            val bonusSec = out.bonusSeconds[pkg] ?: 0
            val remainingMin = ((quotaMin * 60 + bonusSec - usedSec + 59) / 60).coerceAtLeast(0)
            quotaNotifier.notifyActivated(pkg, quotaMin, remainingMin)
        }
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

        /**
         * 「从未执行过」的哨兵值，用于全部 elapsedRealtime 基准的节流字段与冷却 map 默认值。
         * 取负一天：`elapsed - NEVER` 恒大于任何间隔阈值，且离溢出还差得远。
         * 不能用 0——开机时 elapsedRealtime 本身就很小，0 会被误判成「刚刚执行过」。
         */
        private const val NEVER = -24 * 3600_000L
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

        // 闹钟连续响这么久就不是在叫人起床了（见 watchAlarmAbuse）。留足赖床余量：
        // 真闹钟响两分钟没人管的情况存在，但拿它听故事会远超这个量级
        private const val ALARM_ABUSE_MS = 3 * 60_000L
        // 输入法策略复核：跨进程写策略较重，10 分钟一次足够（策略只会因装了新输入法而失效）
        private const val IME_CHECK_INTERVAL_MS = 10 * 60_000L
        private const val PASTE_SERVICE_ID = "com.lockphone/com.lockphone.paste.PasteGuardService"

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
