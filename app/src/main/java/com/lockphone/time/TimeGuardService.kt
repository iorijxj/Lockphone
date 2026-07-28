package com.lockphone.time

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    // 前台包名跨 tick 记忆：仅在收到新的 RESUMED 事件时更新，空窗期保持不变，
    // 从而正确统计「停在应用里不动」的时长，堵住旧方案的绕过口子
    private var currentFg: String? = null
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
    // 持续策略逐包杀冷却：杀不死（ROM 拒绝/事件残留）时避免每 tick 打 hide 脉冲
    private val lastPoliceKill = mutableMapOf<String, Long>()

    // 服务是「刚开机」启动的（而非白天被系统杀掉后重建），决定 10 秒清扫是否连前台一起强杀
    private val isFreshBoot: Boolean
        get() = android.os.SystemClock.elapsedRealtime() < FRESH_BOOT_WINDOW_MS

    override fun onCreate() {
        super.onCreate()
        usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        power = getSystemService(Context.POWER_SERVICE) as PowerManager
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        lock = LockController(applicationContext)
        repo = SettingsRepository(applicationContext)
        appKiller = AppKiller(applicationContext, lock)
        quotaNotifier = QuotaNotifier(applicationContext)
        serviceStartMs = System.currentTimeMillis()
        // 回放起点不早于本次开机时刻：重启后进程全死，重启前的 RESUMED/FGS 事件是脏状态，
        // 混入会把早已不在跑的包留在 fgsRunning，给持续策略制造永久误杀目标
        val bootTimeMs = serviceStartMs - android.os.SystemClock.elapsedRealtime()
        lastQueryTime = maxOf(serviceStartMs - INITIAL_LOOKBACK_MS, bootTimeMs)
        startForeground(NOTIF_ID, buildNotification())
        scope.launch {
            // 临时退出不跨重启：重启后家长会话已不存在，残留的暂停标志会把持续策略
            // 恰好在最需要的开机空窗期关掉（慢机型上服务可能先于 MainActivity 恢复跑起来）
            if (isFreshBoot) repo.setGuardPaused(false)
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
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "tick 异常，守护继续", t)
            }
            delay(TICK_SECONDS * 1000L)
        }
    }

    /** 返回下一轮的 firstRun 值 */
    private suspend fun tickOnce(firstRun: Boolean): Boolean {
        refreshForeground()
        val snapshot = repo.usageSnapshot()
        val interactive = power.isInteractive
        val fg = if (!interactive) null else currentFg?.takeIf { it != packageName }
        val now = System.currentTimeMillis()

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
        handleCurfew(now, interactive, out.suspended)
        police(now, interactive, snapshot)

        // 重启兜底：首轮重新套用仍处挂起态的应用，并强杀防止重启后进程复活
        if (firstRun) {
            out.suspended.forEach { lock.setPackageSuspended(it, true) }
            appKiller.forceStop(out.suspended)
        }

        out.toUnsuspend.forEach { lock.setPackageSuspended(it, false) }
        out.toSuspend.forEach { enforce(it) }
        out.warns.forEach { (pkg, remainingMin) -> warn(pkg, remainingMin) }
        if (out.changed) {
            repo.applyUsage(out.date, out.usedSeconds, out.bonusSeconds, out.suspended)
        }

        notifyIfNewlyActivated(fg, snapshot, out)
        lastNotifiedPkg = fg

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

    private fun refreshForeground() {
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(lastQueryTime, now)
        val e = UsageEvents.Event()
        while (events.getNextEvent(e)) {
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> currentFg = e.packageName
                UsageEvents.Event.FOREGROUND_SERVICE_START -> fgsRunning += e.packageName
                UsageEvents.Event.FOREGROUND_SERVICE_STOP -> fgsRunning -= e.packageName
            }
        }
        lastQueryTime = now
    }

    /**
     * 本 tick 活跃应用集合。亮屏取前台应用；息屏时，若息屏前的前台应用仍在放音频
     * 且有前台服务在跑（API 28 无 FGS 事件，退化为只查音频），视为后台播放继续计时——
     * 堵住「锁屏听歌不耗额度」的绕过口子。
     * 已知局限：切到 A 应用时 B 在后台放歌，B 无法归因不计时，由到点强杀与 curfew 清扫兜底。
     */
    private fun activePkgs(interactive: Boolean): Set<String> {
        val fg = currentFg?.takeIf { it != packageName } ?: return emptySet()
        if (interactive) return setOf(fg)
        val fgsOk = if (Build.VERSION.SDK_INT >= 29) fg in fgsRunning else true
        return if (fgsOk && audio.isMusicActive) setOf(fg) else emptySet()
    }

    private fun enforce(pkg: String) {
        lock.setPackageSuspended(pkg, true)
        // 挂起只禁再次打开，杀不掉已在跑的前台服务（音乐继续播的根因），补强杀
        appKiller.forceStop(listOf(pkg))
        kickToLauncher()
        Toast.makeText(this, "「${appLabel(this, pkg)}」今天的时间用完啦", Toast.LENGTH_LONG).show()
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
    private suspend fun handleCurfew(now: Long, interactive: Boolean, quotaSuspended: Set<String>) {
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
            if (snap.suspendedByCurfew.isNotEmpty()) liftCurfewSuspension(snap.suspendedByCurfew, quotaSuspended)
            return
        }
        // 踢回条件放宽到「前台不是本 APP」：不依赖 fg 探测结果，startActivity 被 ROM
        // 拦截时也会每 tick 重试；真正的兜底是下面清扫把前台应用直接杀掉、跌回锁定桌面
        if (interactive && currentFg != packageName) kickToLauncher()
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
            appKiller.forceStop(victims)
        }
        android.util.Log.i(TAG, "curfew 清扫完成，共 ${victims.size} 个包")
    }

    /** 时段结束/临时解锁：解除锁定期挂起（配额超额挂起的保持），并兜底清 hide 残留 */
    private suspend fun liftCurfewSuspension(suspendedByCurfew: Set<String>, quotaSuspended: Set<String>) {
        withContext(Dispatchers.IO) {
            lock.setPackagesSuspended(suspendedByCurfew - quotaSuspended, false)
            suspendedByCurfew.forEach { lock.ensureUnhidden(it) }
        }
        repo.setCurfewSuspended(emptySet())
        android.util.Log.i(TAG, "curfew 结束，解除 ${suspendedByCurfew.size} 个包的挂起")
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
        val fg = currentFg
        val offenders = mutableSetOf<String>()
        if (fg != null && fg in victims && fg !in snapshot.whitelist) {
            offenders += fg
            if (interactive) kickToLauncher()
        }
        offenders += victims.intersect(fgsRunning) - setOfNotNull(fg)
        val due = offenders.filter { now - (lastPoliceKill[it] ?: 0L) >= POLICE_KILL_COOLDOWN_MS }
        if (due.isEmpty()) return
        due.forEach { lastPoliceKill[it] = now }
        withContext(Dispatchers.IO) { appKiller.forceStop(due) }
        android.util.Log.i(TAG, "police 强杀: ${due.joinToString()}")
    }

    // 缓存 60s 意味着新安装的应用最长 60s 后才进入查杀范围（锁定期装应用本身不可行，可接受），
    // 也隐性封顶了 curfewKillIntervalSec 调到 10s 时对「新出现的包」的响应粒度
    private suspend fun cachedVictims(now: Long): Set<String> {
        if (now - victimsCachedAt >= VICTIMS_CACHE_MS) {
            cachedVictims = withContext(Dispatchers.IO) { killableVictims() }
            victimsCachedAt = now
        }
        return cachedVictims
    }

    /** 开机清扫：先轻杀全部第三方，再强杀探测到仍活跃的顽固包（前台服务，
     *  strongKillFg=true 时含前台应用）。包枚举与逐包 Binder 调用较重，切到 IO 线程避免卡桌面。 */
    private suspend fun killAllBackground(strongKillFg: Boolean) {
        val fgExtra = if (strongKillFg) setOfNotNull(currentFg) else emptySet()
        withContext(Dispatchers.IO) {
            val victims = killableVictims()
            appKiller.killBackground(victims)
            appKiller.forceStop(victims.intersect(fgsRunning + fgExtra))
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
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "时间守护", NotificationManager.IMPORTANCE_MIN),
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("时间守护运行中")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "TimeGuard"
        private const val CHANNEL_ID = "time_guard"
        private const val NOTIF_ID = 1002
        private const val TICK_SECONDS = 5
        private const val BOOT_SWEEP_DELAY_MS = 10_000L
        private const val VICTIMS_CACHE_MS = 60_000L
        private const val POLICE_KILL_COOLDOWN_MS = 30_000L

        // 开机后 10 分钟内启动的服务视为「刚开机」（旧手机启动慢，窗口放宽）
        private const val FRESH_BOOT_WINDOW_MS = 10 * 60_000L

        // 回溯 24 小时：按时间序重放事件后 currentFg/fgsRunning 收敛到当前真实状态。
        // 若只回溯几十秒，服务重建时跑了很久的音乐前台服务不会再发 START 事件，
        // fgsRunning 缺失导致息屏播放漏计时（重启绕过口子）
        private const val INITIAL_LOOKBACK_MS = 24 * 3600_000L
    }
}
