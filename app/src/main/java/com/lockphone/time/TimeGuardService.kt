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
        lastQueryTime = serviceStartMs - INITIAL_LOOKBACK_MS
        startForeground(NOTIF_ID, buildNotification())
        scope.launch {
            // 开机空窗兜底第一步：守护刚起来先轻杀一轮纯后台进程
            // （抢开的应用此刻可能还在前台杀不掉，10 秒后的强力清杀负责收尾，见 loop）
            withContext(Dispatchers.IO) { appKiller.killBackground(killableVictims()) }
            loop()
        }
    }

    private suspend fun loop() {
        var firstRun = true
        while (scope.isActive) {
            refreshForeground()
            val snapshot = repo.usageSnapshot()
            val interactive = power.isInteractive
            val fg = if (!interactive) null else currentFg?.takeIf { it != packageName }
            val now = System.currentTimeMillis()

            handleCurfew(now, fg)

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

            // 重启兜底：首轮重新套用仍处挂起态的应用，并强杀防止重启后进程复活
            if (firstRun) {
                out.suspended.forEach { lock.setPackageSuspended(it, true) }
                appKiller.forceStop(out.suspended)
                firstRun = false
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

            delay(TICK_SECONDS * 1000L)
        }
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
     * 进入时段的瞬间立即全量清后台，之后按家长配置的间隔定时扫描补杀。
     */
    private suspend fun handleCurfew(now: Long, fg: String?) {
        val snap = repo.curfewSnapshot()
        val out = CurfewPolicy.evaluate(
            CurfewInput(now, ZoneId.systemDefault(), snap.enabled, snap.windows, snap.tempUnlockUntil),
        )
        if (out.curfewActive != lastCurfewActive) {
            repo.setCurfewActive(out.curfewActive)
            lastCurfewActive = out.curfewActive
        }
        if (!out.curfewActive) return
        if (fg != null) kickToLauncher()
        if (KillPlanner.sweepDue(now, lastKillSweep, snap.killIntervalSec)) {
            killAllBackground()
            lastKillSweep = now
        }
    }

    /** 全量清后台：先轻杀全部第三方，再强杀探测到仍活跃的顽固包（前台服务，
     *  strongKillFg=true 时含前台应用）。包枚举与逐包 Binder 调用较重，切到 IO 线程避免卡桌面。 */
    private suspend fun killAllBackground(strongKillFg: Boolean = true) {
        val fgExtra = if (strongKillFg) setOfNotNull(currentFg) else emptySet()
        val stubborn = withContext(Dispatchers.IO) {
            val victims = killableVictims()
            appKiller.killBackground(victims)
            val targets = victims.intersect(fgsRunning + fgExtra)
            appKiller.forceStop(targets)
            targets
        }
        fgsRunning.removeAll(stubborn)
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
        private const val CHANNEL_ID = "time_guard"
        private const val NOTIF_ID = 1002
        private const val TICK_SECONDS = 5
        private const val BOOT_SWEEP_DELAY_MS = 10_000L

        // 开机后 10 分钟内启动的服务视为「刚开机」（旧手机启动慢，窗口放宽）
        private const val FRESH_BOOT_WINDOW_MS = 10 * 60_000L

        // 回溯 24 小时：按时间序重放事件后 currentFg/fgsRunning 收敛到当前真实状态。
        // 若只回溯几十秒，服务重建时跑了很久的音乐前台服务不会再发 START 事件，
        // fgsRunning 缺失导致息屏播放漏计时（重启绕过口子）
        private const val INITIAL_LOOKBACK_MS = 24 * 3600_000L
    }
}
