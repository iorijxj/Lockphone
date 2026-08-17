package com.lockphone

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.lockphone.admin.LockController
import com.lockphone.apps.AppListProvider
import com.lockphone.data.SettingsRepository
import com.lockphone.apps.AppEntry
import com.lockphone.security.PinGate
import com.lockphone.time.CurfewPolicy
import com.lockphone.time.TimeWindow
import com.lockphone.ui.CurfewScreen
import com.lockphone.ui.LauncherScreen
import com.lockphone.ui.MicPermissionScreen
import com.lockphone.ui.PastePermissionScreen
import com.lockphone.ui.PinDialog
import com.lockphone.ui.SettingsScreen
import com.lockphone.ui.TempUnlockDialog
import com.lockphone.ui.WhitelistScreen
import com.lockphone.ui.WizardScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

private const val PIN_BURST_WINDOW_MS = 10 * 60_000L
private const val PIN_BURST_THRESHOLD = 5

private enum class Screen { LOADING, WIZARD, LAUNCHER, SETTINGS, WHITELIST, MIC, PASTE, RECOVERY }

class MainActivity : ComponentActivity() {
    private val repo by lazy { SettingsRepository(applicationContext) }
    private val audit by lazy { com.lockphone.audit.AuditLog(applicationContext) }
    private val lock by lazy { LockController(applicationContext) }
    private val appList by lazy { AppListProvider(applicationContext) }
    // 计数与退避档位都必须落盘：原来 failures 只在内存里，连错 4 次后切深色模式/改字体/
    // 接蓝牙键盘触发 Activity 重建就清零，可无限「4 连猜」（真机已有 71 次试错记录）。
    // NonCancellable：写盘不能被 Activity 销毁打断，否则重建后退避照样丢
    private val pinGate = PinGate(
        clock = { System.currentTimeMillis() },
        onStateChanged = { until, strikes, failures ->
            lifecycleScope.launch(kotlinx.coroutines.NonCancellable) {
                repo.setPinLockState(until, strikes, failures)
            }
        },
    )

    // 临时退出锁定期间置 true，防止 LaunchedEffect 在退出瞬间把锁又加回去；
    // 重新打开 APP 时 onResume 复位并递增 resumeTick，触发自动恢复锁定（spec 5.3）
    private val lockPaused = mutableStateOf(false)
    private val resumeTick = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var screen by remember { mutableStateOf(Screen.LOADING) }
            val whitelist by repo.whitelist.collectAsState(initial = emptySet())
            val orientationLocked by repo.orientationLocked.collectAsState(initial = true)
            val volumeLocked by repo.volumeLocked.collectAsState(initial = true)
            val pinFailures by repo.pinFailures.collectAsState(initial = emptyList())
            val appQuota by repo.appQuota.collectAsState(initial = emptyMap())
            val usageUsed by repo.usageUsed.collectAsState(initial = emptyMap())
            val quotaSuspended by repo.quotaSuspended.collectAsState(initial = emptySet())
            val curfewSuspendedPkgs by repo.curfewSuspended.collectAsState(initial = emptySet())
            val appWindowsWeekday by repo.appWindowsWeekday.collectAsState(initial = emptyMap())
            val appWindowsWeekend by repo.appWindowsWeekend.collectAsState(initial = emptyMap())
            val windowSuspendedPkgs by repo.windowSuspended.collectAsState(initial = emptySet())
            val punishSuspendedPkgs by repo.punishSuspended.collectAsState(initial = emptySet())
            val curfewEnabled by repo.curfewEnabled.collectAsState(initial = false)
            val curfewWindows by repo.curfewWindows.collectAsState(initial = emptyList())
            val curfewActive by repo.curfewActive.collectAsState(initial = false)
            val curfewKillIntervalSec by repo.curfewKillIntervalSec.collectAsState(
                initial = com.lockphone.data.DEFAULT_KILL_INTERVAL_SEC,
            )
            val mailConfig by repo.mailConfig.collectAsState(
                initial = com.lockphone.mail.MailConfig(false, "", "", com.lockphone.data.DEFAULT_MAIL_RECIPIENT, com.lockphone.data.DEFAULT_DAILY_HOUR),
            )
            var mailTestResult by remember { mutableStateOf<String?>(null) }
            val scope = rememberCoroutineScope()
            val allApps = remember { appList.launchableApps() }
            // 枚举全部已装包 + 读权限声明较重，只在进家长界面时算一次
            val micApps = remember { appList.micDeclaringApps() }
            val imePackages = remember { appList.inputMethodPackages() }
            val micAllowed by repo.micAllowed.collectAsState(initial = com.lockphone.data.DEFAULT_MIC_ALLOWED)
            val pasteAllowed by repo.pasteAllowed.collectAsState(initial = com.lockphone.data.DEFAULT_PASTE_ALLOWED)

            BackHandler { /* 锁定桌面吞掉返回键 */ }

            LaunchedEffect(Unit) {
                pinGate.restore(
                    repo.getCooldownUntil(),
                    repo.getPinLockStrikes(),
                    repo.getPinPendingFailures(),
                )
                // DataStore 损坏时 corruptionHandler 会给出空配置 → isPinSet 为 false。
                // 直接进向导等于把家长身份送给孩子（自设 PIN 即成为家长），所以用 Device Owner
                // 状态兜住：DO 存在就说明早已配置过，绝不进向导，改为提示家长用 adb 恢复。
                screen = when {
                    repo.isPinSet() -> Screen.LAUNCHER
                    lock.isDeviceOwner -> Screen.RECOVERY
                    else -> Screen.WIZARD
                }
            }

            LaunchedEffect(screen, whitelist, resumeTick.value) {
                if (screen == Screen.LAUNCHER && !lockPaused.value) {
                    lock.applyPolicies(whitelist)
                    lock.enterLockTask(this@MainActivity)
                }
            }

            // 输入法麦克风封锁要做 queryIntentServices + 逐输入法一次跨进程策略落盘，
            // 挂在 applyPolicies 里等于每次 onResume 都跑一遍（踢回频繁时一秒可能多次）。
            // 它只会因「装了新输入法」而需要重跑，所以按 DO 就绪一次性执行，并切到 IO。
            LaunchedEffect(Unit) {
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    lock.ensureInputMethodPolicies()
                    // 时钟的铃声素材封锁同属这类「重策略、只需按事件重跑」的落盘操作
                    lock.denyExternalAudioForClocks()
                }
            }

            LaunchedEffect(orientationLocked) {
                this@MainActivity.requestedOrientation =
                    if (orientationLocked) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }

            LaunchedEffect(screen) {
                if (screen == Screen.LAUNCHER) {
                    startForegroundService(Intent(this@MainActivity, com.lockphone.audio.VolumeGuardService::class.java))
                    startForegroundService(Intent(this@MainActivity, com.lockphone.time.TimeGuardService::class.java))
                }
            }

            when (screen) {
                Screen.LOADING -> {}
                // 配置损坏但 Device Owner 还在：绝不退化成向导（那等于把家长身份送给孩子）
                Screen.RECOVERY -> com.lockphone.ui.RecoveryScreen()
                Screen.WIZARD -> WizardScreen(
                    allApps = allApps,
                    onFinish = { pin, selected ->
                        scope.launch {
                            repo.setPin(pin)
                            repo.setWhitelist(selected)
                            screen = Screen.LAUNCHER
                        }
                    },
                )
                Screen.LAUNCHER -> LauncherFlow(
                    allApps = allApps,
                    // 拨号/联系人恒许启动（lock task 基线），桌面也必须给出图标——
                    // 否则孩子看不到入口，等于「能打电话」只存在于策略里
                    whitelist = whitelist + com.lockphone.admin.BASELINE_LOCK_TASK_PACKAGES,
                    // 桌面置灰含时段外/惩罚挂起的应用
                    quotaSuspended = quotaSuspended + windowSuspendedPkgs + punishSuspendedPkgs,
                    // 门控 enabled/windows：家长刚关开关或删空时段时不等服务下一 tick 就放行
                    curfewLocked = curfewActive && curfewEnabled && curfewWindows.isNotEmpty(),
                    curfewWindows = curfewWindows,
                    onOpenSettings = { screen = Screen.SETTINGS },
                )
                Screen.SETTINGS -> SettingsScreen(
                    onChangePin = { scope.launch { repo.setPin(it) } },
                    onTemporaryExit = {
                        scope.launch {
                            audit.record(com.lockphone.audit.AuditType.PARENT_EXIT)
                            // 先落盘暂停标志再退出，防守护把家长接下来打开的应用当抢跑目标杀掉
                            repo.setGuardPaused(true)
                            lockPaused.value = true
                            lock.temporaryExit(this@MainActivity)
                            screen = Screen.LAUNCHER
                        }
                    },
                    onOpenSystemSettings = {
                        scope.launch {
                            audit.record(com.lockphone.audit.AuditType.PARENT_EXIT)
                            // 与 onTemporaryExit 同样先落盘暂停标志：系统设置不在 lock task 白名单，
                            // 也会被 kickIntruders 当入侵者踢回（审计里的 SETTINGS_BLOCKED 就是它），
                            // 不先暂停守护就会刚打开又被弹回来
                            repo.setGuardPaused(true)
                            lockPaused.value = true
                            lock.temporaryExit(this@MainActivity)
                            // temporaryExit 会切到系统桌面，此时本 Activity 已不在前台，需要 NEW_TASK
                            runCatching {
                                startActivity(
                                    Intent(android.provider.Settings.ACTION_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }.onFailure {
                                android.widget.Toast
                                    .makeText(this@MainActivity, "打开系统设置失败，已临时退出锁定", android.widget.Toast.LENGTH_LONG)
                                    .show()
                            }
                            screen = Screen.LAUNCHER
                        }
                    },
                    onRelease = {
                        lockPaused.value = true
                        // 与 onTemporaryExit 同样先落盘暂停标志：stopLockTask 与 clearDeviceOwner
                        // 之间守护若跑到 tick，会把这瞬间当成「锁定掉线」误报并踢回
                        lifecycleScope.launch(kotlinx.coroutines.NonCancellable) { repo.setGuardPaused(true) }
                        // 全部挂起来源（配额/锁定期/时段/惩罚）都要解掉，hide 残留也要清——释放 Device Owner 后就没人能救了
                        (quotaSuspended + curfewSuspendedPkgs + windowSuspendedPkgs + punishSuspendedPkgs)
                            .forEach { lock.setPackageSuspended(it, false) }
                        curfewSuspendedPkgs.forEach { lock.ensureUnhidden(it) }
                        lock.temporaryExit(this@MainActivity)
                        lock.releaseDeviceOwner()
                        finish()
                    },
                    onBack = { screen = Screen.LAUNCHER },
                    orientationLocked = orientationLocked,
                    onOrientationToggle = { scope.launch { repo.setOrientationLocked(it) } },
                    volumeLocked = volumeLocked,
                    onVolumeToggle = { scope.launch { repo.setVolumeLocked(it) } },
                    curfewEnabled = curfewEnabled,
                    curfewWindows = curfewWindows,
                    onCurfewEnabledToggle = { scope.launch { repo.setCurfewEnabled(it) } },
                    onCurfewWindowAdd = { scope.launch { repo.addCurfewWindow(TimeWindow(8 * 60, 20 * 60)) } },
                    onCurfewWindowUpdate = { index, w -> scope.launch { repo.updateCurfewWindow(index, w) } },
                    onCurfewWindowRemove = { index -> scope.launch { repo.removeCurfewWindow(index) } },
                    curfewKillIntervalSec = curfewKillIntervalSec,
                    onCurfewKillIntervalChange = { scope.launch { repo.setCurfewKillIntervalSec(it) } },
                    pinFailures = pinFailures,
                    onOpenWhitelist = { screen = Screen.WHITELIST },
                    onOpenMicPermission = { screen = Screen.MIC },
                    onOpenPastePermission = { screen = Screen.PASTE },
                    mailConfig = mailConfig,
                    onMailConfigChange = { scope.launch { repo.setMailConfig(it) } },
                    onSendTestMail = {
                        mailTestResult = com.lockphone.ui.SENDING_HINT
                        scope.launch {
                            val result = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                com.lockphone.mail.MailSender.send(
                                    mailConfig,
                                    "[手机管控] 测试邮件",
                                    "邮件预警配置成功。异常事件将即时告警，每日 ${mailConfig.dailyHour} 点发送使用汇总。",
                                )
                            }
                            mailTestResult = result.fold(
                                onSuccess = { "✓ 发送成功，请查收" },
                                onFailure = { "✗ 失败：${it.message?.take(60)}" },
                            )
                        }
                    },
                    mailTestResult = mailTestResult,
                    usageAccessGranted = com.lockphone.time.hasUsageStatsAccess(this@MainActivity),
                    onOpenUsageAccess = {
                        scope.launch {
                            // 先暂停守护（防「封锁系统设置」策略踢回）并退出 lock task
                            // （lock task 内 startActivity 非白名单包会被系统直接拦下）；onResume 自动复位
                            repo.setGuardPaused(true)
                            lockPaused.value = true
                            runCatching { this@MainActivity.stopLockTask() }
                            startActivity(
                                Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    },
                )
                Screen.MIC -> MicPermissionScreen(
                    apps = micApps,
                    allowed = micAllowed,
                    inputMethods = imePackages,
                    onToggle = { pkg, checked ->
                        scope.launch {
                            val next = if (checked) micAllowed + pkg else micAllowed - pkg
                            repo.setMicAllowed(next)
                            // 立即落盘策略，不等 10 分钟巡检——家长刚勾上就该能用
                            withContext(kotlinx.coroutines.Dispatchers.IO) {
                                lock.applyMicrophonePolicy(next)
                            }
                        }
                    },
                    onBack = { screen = Screen.SETTINGS },
                )
                Screen.PASTE -> PastePermissionScreen(
                    apps = allApps,
                    allowed = pasteAllowed,
                    onToggle = { pkg, checked ->
                        scope.launch {
                            repo.setPasteAllowed(if (checked) pasteAllowed + pkg else pasteAllowed - pkg)
                        }
                    },
                    onBack = { screen = Screen.SETTINGS },
                )
                Screen.WHITELIST -> WhitelistScreen(
                    allApps = allApps,
                    whitelist = whitelist,
                    onToggle = { pkg, checked ->
                        scope.launch {
                            val next = if (checked) whitelist + pkg else whitelist - pkg
                            repo.setWhitelist(next)
                            lock.applyPolicies(next)
                            // 取消白名单后无法再管理其限时/时段，若正挂起则解挂避免永久挂死
                            if (!checked) {
                                repo.clearQuotaSuspended(pkg)
                                repo.clearWindowSuspended(pkg)
                                lock.setPackageSuspended(pkg, false)
                            }
                        }
                    },
                    whitelistQuota = appQuota,
                    usageUsed = usageUsed,
                    quotaSuspended = quotaSuspended,
                    onSetQuota = { pkg, minutes ->
                        scope.launch {
                            repo.setAppQuota(pkg, minutes)
                            // 配额变更（尤其改为不限时）后作废旧的挂起决策，交回下一 tick 重新判定
                            repo.clearQuotaSuspended(pkg)
                            lock.setPackageSuspended(pkg, false)
                        }
                    },
                    onAddBonus = { pkg, seconds ->
                        scope.launch {
                            repo.addBonus(pkg, seconds)
                            lock.setPackageSuspended(pkg, false)
                        }
                    },
                    appWindowsWeekday = appWindowsWeekday,
                    appWindowsWeekend = appWindowsWeekend,
                    onSetWindows = { pkg, weekend, windows ->
                        scope.launch {
                            repo.setAppWindows(pkg, weekend, windows)
                            // 时段变更后作废旧的挂起决策，交回下一 tick 重新判定
                            repo.clearWindowSuspended(pkg)
                            lock.setPackageSuspended(pkg, false)
                        }
                    },
                    onBack = { screen = Screen.SETTINGS },
                )
            }
        }
    }

    /** 锁定桌面流程：按 curfew 状态渲染锁定页或桌面，家长 PIN 验证后进设置或选临时解锁时长 */
    @Composable
    private fun LauncherFlow(
        allApps: List<AppEntry>,
        whitelist: Set<String>,
        quotaSuspended: Set<String>,
        curfewLocked: Boolean,
        curfewWindows: List<TimeWindow>,
        onOpenSettings: () -> Unit,
    ) {
        var showPinDialog by remember { mutableStateOf(false) }
        var showTempUnlockDialog by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

        if (curfewLocked) {
            CurfewScreen(
                nextAvailableLabel = remember(curfewWindows) { nextAvailableLabel(curfewWindows) },
                onParentClick = { showPinDialog = true },
            )
        } else {
            LauncherScreen(
                apps = allApps.filter { it.packageName in whitelist },
                suspended = quotaSuspended,
                onLaunch = { pkg -> appList.launch(pkg) },
                onParentClick = { showPinDialog = true },
            )
        }
        if (showPinDialog) {
            PinDialog(
                title = "家长模式验证",
                gate = pinGate,
                onVerify = { entered ->
                    val ok = repo.verifyPin(entered)
                    if (!ok) {
                        val now = System.currentTimeMillis()
                        repo.recordPinFailure(now)
                        recordPinFailureAudit(now)
                    }
                    ok
                },
                onSuccess = {
                    showPinDialog = false
                    if (curfewLocked) showTempUnlockDialog = true else onOpenSettings()
                },
                onDismiss = { showPinDialog = false },
            )
        }
        if (showTempUnlockDialog) {
            TempUnlockDialog(
                onSelectMinutes = { minutes ->
                    scope.launch {
                        grantTempUnlock(minutes, curfewWindows)
                        showTempUnlockDialog = false
                    }
                },
                onOpenFullSettings = {
                    showTempUnlockDialog = false
                    onOpenSettings()
                },
                onDismiss = { showTempUnlockDialog = false },
            )
        }
    }

    /**
     * PIN 输错记账：单次只进每日汇总，短时间内连续多次升级为紧急告警
     * （孩子在试密码，家长应当场知道）。
     */
    private suspend fun recordPinFailureAudit(now: Long) {
        val recent = repo.pinFailures.first().count { now - it <= PIN_BURST_WINDOW_MS }
        if (recent >= PIN_BURST_THRESHOLD) {
            audit.record(
                com.lockphone.audit.AuditType.PIN_FAILURE_BURST,
                "${PIN_BURST_WINDOW_MS / 60_000} 分钟内 $recent 次",
                now,
            )
        } else {
            audit.record(com.lockphone.audit.AuditType.PIN_FAILURE, "", now)
        }
    }

    /** 家长临时解锁：minutes 为 null = 直到下个可用时段开始 */
    private suspend fun grantTempUnlock(minutes: Int?, windows: List<TimeWindow>) {
        val until = if (minutes == null) {
            CurfewPolicy.nextAvailableInstant(System.currentTimeMillis(), ZoneId.systemDefault(), windows)
        } else {
            System.currentTimeMillis() + minutes * 60_000L
        }
        repo.setTempUnlockUntil(until)
        // 立即解除锁定页，不等守护服务下一 tick 再写回
        repo.setCurfewActive(false)
    }

    private fun nextAvailableLabel(windows: List<TimeWindow>): String {
        val next = CurfewPolicy.nextAvailableInstant(System.currentTimeMillis(), ZoneId.systemDefault(), windows)
        return java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(next))
    }

    override fun onResume() {
        super.onResume()
        // 临时退出后重新打开本 APP：复位暂停标记并触发 LaunchedEffect 重跑 → 自动恢复锁定（spec 5.3）
        lockPaused.value = false
        resumeTick.value++
        lifecycleScope.launch { repo.setGuardPaused(false) }
    }

}
