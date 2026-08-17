package com.lockphone.admin

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.UserManager
import com.lockphone.MainActivity

private const val TAG = "LockController"

// 家长认可的第三方输入法（系统预装输入法无法禁用，恒被系统允许，不必列出）。
// 千问输入法的麦克风由 denyMicrophoneForInputMethods 永久锁死，只能打字不能语音。
private val PERMITTED_INPUT_METHODS = setOf("com.qianwen.ime")

// 时钟读本地音频的两条路：API 29 只有 READ_EXTERNAL_STORAGE，READ_MEDIA_AUDIO 是 API 33 的
// 细分权限——本机时钟在 manifest 里也声明了它，一并拒掉，将来系统升级不必回来补。
private val RINGTONE_SOURCE_PERMISSIONS = listOf(
    android.Manifest.permission.READ_EXTERNAL_STORAGE,
    "android.permission.READ_MEDIA_AUDIO",
)

/**
 * 不经家长白名单、恒许启动的通讯包。lock task 白名单（[LockController.applyPolicies]）与
 * 踢回豁免（`TimeGuardService.ALWAYS_ALLOWED`）是两套独立机制：只加后者的话，
 * 拨号盘不会被踢回、但主动启动仍被 lock task 在启动阶段拦掉，孩子打不出电话。
 * 这两个包本身没有内容风险（不能上网、不能装应用），所以直接进基线而不占家长白名单名额。
 */
val BASELINE_LOCK_TASK_PACKAGES = setOf("com.android.dialer", "com.android.contacts")

class LockController(private val context: Context) {
    private val dpm =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val am =
        context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val admin = ComponentName(context, LockAdminReceiver::class.java)

    val isDeviceOwner: Boolean
        get() = dpm.isDeviceOwnerApp(context.packageName)

    /**
     * 套用全套锁定策略。**不含** [denyMicrophoneForInputMethods]：那个方法要做
     * `queryIntentServices` + 逐输入法一次跨进程策略落盘，而本方法在 `MainActivity` 里
     * 每次 `onResume` 都会跑（踢回频繁时一秒内可能多次），不能挂在这条热路径上。
     * 它改由 [ensureInputMethodPolicies] 在 DO 就绪 / 装了新包时单独调用。
     */
    fun applyPolicies(whitelist: Set<String>) {
        if (!isDeviceOwner) return
        dpm.setLockTaskPackages(
            admin,
            (whitelist + BASELINE_LOCK_TASK_PACKAGES + context.packageName).toTypedArray(),
        )
        // 不开 GLOBAL_ACTIONS：长按电源的关机/重启菜单会给孩子一个软重启入口，
        // 用来自造「开机空窗期抢开应用」的窗口。关掉后只剩硬件长按强制断电。
        // 代价：家长要软关机得先「临时退出锁定」（家长已确认接受，2026-08-13）。
        // 也不开 NOTIFICATIONS：通知栏一旦可拉开，长按通知就能进应用信息页强停应用。
        // 限额提示改走 Toast/悬浮提示（见 QuotaNotifier）。
        dpm.setLockTaskFeatures(
            admin,
            DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD or
                DevicePolicyManager.LOCK_TASK_FEATURE_HOME,
        )
        dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
        // 访客/多用户是绕过整套管控的干净通道（新用户里没有 lock task、没有守护），
        // 且对家长零影响——这台机器只有一个用户
        dpm.addUserRestriction(admin, UserManager.DISALLOW_USER_SWITCH)
        // 禁止装应用：孩子装个新录音应用就能绕开逐包录音策略（新装包最迟要等 10 分钟巡检才被覆盖），
        // 装浏览器、装播放器同理。[temporaryExit] 会临时解掉它，家长退出锁定期间照常能装。
        dpm.addUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS)
        dpm.setAutoTimeRequired(admin, true)
        // 第三方输入法（搜狗/百度等）的键盘工具栏内置浏览器与小游戏，全程不启动 Activity，
        // 守护完全看不见；且输入法包被排除出查杀范围，等于永久豁免区。空列表 = 只允许系统输入法
        setInputMethodsRestricted(true)
        setPersistentHome(true)
        grantNotificationPermission()
    }

    /**
     * 输入法相关的重策略（麦克风封锁）。跨进程写策略落盘较重，只在 DO 就绪、
     * 或系统装了新包（可能是新输入法）时调用，且调用方负责切到 IO 线程。
     */
    fun ensureInputMethodPolicies() {
        denyMicrophoneForInputMethods()
    }

    /**
     * 全部输入法一律拒绝麦克风：输入法能看到全部输入内容，再加录音能力风险过高。
     * 覆盖系统预装输入法——它不受 [setInputMethodsRestricted] 约束（系统 IME 恒被允许），
     * 权限是唯一能管住它的抓手。
     * 用 Device Owner 权限策略而非 appops 才算彻底：被策略拒绝的权限申请时静默失败、
     * 不弹窗，用户在设置里也改不回来，跨重启与应用更新都持久。
     */
    fun denyMicrophoneForInputMethods() {
        if (!isDeviceOwner) return
        inputMethodPackages().forEach { pkg ->
            runCatching {
                dpm.setPermissionGrantState(
                    admin,
                    pkg,
                    android.Manifest.permission.RECORD_AUDIO,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED,
                )
            }.onFailure { android.util.Log.w(TAG, "拒绝 $pkg 麦克风失败", it) }
        }
    }

    private fun inputMethodPackages(): Set<String> =
        context.packageManager
            .queryIntentServices(Intent("android.view.InputMethod"), 0)
            .map { it.serviceInfo.packageName }
            .toSet()

    /**
     * 录音权限策略：只有 [allowed] 里的应用能拿麦克风，其余一律 `DENIED`。
     *
     * 落地后权限带 `POLICY_FIXED`，孩子在应用内点「允许」会静默失败、在系统设置里也改不回来
     * ——这正是原来的洞：除输入法外（v17 已固化），其余 25 个声明了录音权限的应用都只是
     * `granted=false` 而没有策略锁定，点一次「允许」就拿到麦克风。
     *
     * 只遍历**声明了该权限**的包（真机 26 个），而不是全部几百个已装包：没声明的包设 `DENIED`
     * 毫无意义，白白多几百次跨进程落盘。
     *
     * 白名单内用 `DEFAULT` 而不是 `GRANTED`：交回系统默认即可保持现状，不去强行代替用户授予。
     *
     * **输入法一律拒绝，不受白名单影响**：输入法能看到全部输入内容，再加录音能力风险过高
     * （见 [denyMicrophoneForInputMethods]）。家长界面上也要禁止勾选。
     *
     * 不必拒绝通讯包：真机核实拨号/电话/通话界面/telecom 都不声明 `RECORD_AUDIO`，
     * 通话音频走系统底层，所以拒麦克风不会影响打电话。
     *
     * @return 实际处理过的包，供调用方判断策略是否落到了东西上
     */
    fun applyMicrophonePolicy(allowed: Set<String>): Set<String> {
        if (!isDeviceOwner) return emptySet()
        val imes = inputMethodPackages()
        val targets = micDeclaringPackages()
        targets.forEach { pkg ->
            val state = if (pkg in allowed && pkg !in imes) {
                DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
            } else {
                DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
            }
            runCatching {
                dpm.setPermissionGrantState(admin, pkg, android.Manifest.permission.RECORD_AUDIO, state)
            }.onFailure { android.util.Log.w(TAG, "设置 $pkg 录音权限失败", it) }
        }
        return targets
    }

    /** 声明了录音权限的已装包（不含本 APP）。`targetSdk<23` 的包对运行时权限策略免疫，但真机核实全机仅锁屏一个老包且它不申请录音 */
    fun micDeclaringPackages(): Set<String> =
        context.packageManager
            .getInstalledPackages(PackageManager.GET_PERMISSIONS)
            .filterTo(mutableSetOf()) {
                it.packageName != context.packageName &&
                    it.requestedPermissions?.contains(android.Manifest.permission.RECORD_AUDIO) == true
            }
            .mapTo(mutableSetOf()) { it.packageName }

    /**
     * 时钟类应用一律拒绝读外部音频，铃声选择器里的本地音乐因此变成空列表。
     *
     * 堵的是「把有声书设成闹钟铃声来听故事」：闹钟播放走 `STREAM_ALARM`，既不经过前台计时、
     * 也不受时段管控，音量还压不住（`VolumeGuardService` 只管 `STREAM_MUSIC`），是一条完全
     * 绕开配额的通道。真机核实素材现成——DS audio 离线下载了 5.6GB 有声书到公共目录，
     * 连同「下载」目录共 650 个音频全被媒体库收录，铃声选择器能直接挑。
     *
     * **不影响真闹钟**：系统默认铃声是 `content://media/internal/...`（内置音频），不走外部存储。
     * 实测本机拒掉后时钟不崩，且尽管权限带着 `GRANTED_BY_DEFAULT` 与三个 `RESTRICTION_*_EXEMPT`
     * 标记，`granted` 仍能落到 false。
     *
     * 包名靠 `ACTION_SET_ALARM` 动态解析而不是硬编码：写死包名一旦对不上就是静默整体失效
     * （同 [PERMITTED_INPUT_METHODS] 那个教训）。返回被处理的包，空集合意味着一个时钟都没解析到，
     * 调用方必须告警。
     */
    fun denyExternalAudioForClocks(): Set<String> {
        if (!isDeviceOwner) return emptySet()
        val clocks = clockPackages()
        clocks.forEach { pkg ->
            RINGTONE_SOURCE_PERMISSIONS.forEach { perm ->
                runCatching {
                    dpm.setPermissionGrantState(
                        admin,
                        pkg,
                        perm,
                        DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED,
                    )
                }.onFailure { android.util.Log.w(TAG, "拒绝 $pkg 的 $perm 失败", it) }
            }
        }
        return clocks
    }

    private fun clockPackages(): Set<String> =
        context.packageManager
            .queryIntentActivities(Intent(android.provider.AlarmClock.ACTION_SET_ALARM), 0)
            .mapTo(mutableSetOf()) { it.activityInfo.packageName }

    /**
     * restricted=true 时只允许 [PERMITTED_INPUT_METHODS] 与系统输入法（系统 IME 无法禁用）；
     * false 恢复不限制（家长临时退出期间用自己的输入法）。
     *
     * 返回策略是否成立。false = 系统拒绝（AOSP 语义：已启用的 IME 不在允许清单且非系统 IME 时
     * 直接不做任何改动）——**这是静默的整体失效**，清单里的包名写错一个字母，
     * 全部第三方输入法就恢复自由，键盘内小游戏/浏览器一起放开。所以返回值必须上抛给调用方
     * 走审计 + 邮件告警，本机日志读不到（ROM 丢弃第三方 Log）。
     */
    fun setInputMethodsRestricted(restricted: Boolean): Boolean {
        if (!isDeviceOwner) return false
        return runCatching {
            val ok = dpm.setPermittedInputMethods(
                admin,
                if (restricted) PERMITTED_INPUT_METHODS.toList() else null,
            )
            if (!ok) {
                android.util.Log.w(TAG, "输入法限制被系统拒绝（有已启用的输入法不在允许清单内）")
            }
            ok
        }.getOrElse {
            android.util.Log.w(TAG, "输入法限制设置失败", it)
            false
        }
    }

    /** 当前准入清单里的输入法在真机上是否真的都装着——包名写错时用于定位 */
    fun missingPermittedInputMethods(): Set<String> {
        val installed = inputMethodPackages()
        return PERMITTED_INPUT_METHODS - installed
    }

    /** Device Owner 自动授予本 APP 通知权限（Android 13+ 运行时权限），免用户弹窗 */
    fun grantNotificationPermission() {
        if (!isDeviceOwner || android.os.Build.VERSION.SDK_INT < 33) return
        runCatching {
            dpm.setPermissionGrantState(
                admin,
                context.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
            )
        }.onFailure { android.util.Log.w(TAG, "自动授予通知权限失败，限额通知将降级为 Toast", it) }
    }

    /** lock task 是否已掉线（用于守护每 tick 校验「看起来锁着实际没锁」的静默失效） */
    val isLockTaskInactive: Boolean
        get() = am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE

    fun enterLockTask(activity: Activity) {
        if (!isDeviceOwner) return
        if (am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
            activity.startLockTask()
        }
    }

    fun temporaryExit(activity: Activity) {
        if (am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE) {
            activity.stopLockTask()
        }
        if (isDeviceOwner) {
            setPersistentHome(false)
            setInputMethodsRestricted(false)
            // 家长退出锁定就是为了做平时做不了的事，装应用是其中一件；
            // 恢复锁定时 applyPolicies 会把这条限制重新加回去
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_APPS)
        }
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val other = context.packageManager
            .queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            .firstOrNull { it.activityInfo.packageName != context.packageName }
        if (other != null) {
            activity.startActivity(
                Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    setClassName(other.activityInfo.packageName, other.activityInfo.name)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
    }

    fun setVolumeAdjustRestricted(restricted: Boolean) {
        if (!isDeviceOwner) return
        if (restricted) {
            dpm.addUserRestriction(admin, UserManager.DISALLOW_ADJUST_VOLUME)
        } else {
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADJUST_VOLUME)
        }
    }

    /** 封锁/解封单个应用；语义与 [setPackagesSuspended] 相同。绝不封锁本 APP。 */
    fun setPackageSuspended(pkg: String, suspended: Boolean) = setPackagesSuspended(listOf(pkg), suspended)

    /**
     * hide→unhide 脉冲：hide 会对包执行等效 force-stop，能杀掉带前台服务的进程。
     * 返回是否真的杀掉了——失败时调用方必须继续把该包当成活着的，否则活着的应用会被
     * 从可见集合抹掉且不再发新的 RESUMED，计时/踢回/police 全部失明，等于完全逃逸。
     *
     * 脉冲结束恒置 false：封锁不再用 hide 实现（见 [setPackagesSuspended]），所以这里
     * 顺带把任何 hide 残留清掉，不需要还原原值。
     */
    fun forceStopViaHide(pkg: String): Boolean {
        if (!isDeviceOwner || pkg == context.packageName) return false
        return runCatching {
            // hide 返回 false = ROM 拒绝，此时该包实际没被杀，记日志供远程诊断
            val hidden = dpm.setApplicationHidden(admin, pkg, true)
            if (!hidden) android.util.Log.w(TAG, "hide 被拒，无法强杀 $pkg")
            dpm.setApplicationHidden(admin, pkg, false)
            hidden
        }.getOrElse {
            android.util.Log.w(TAG, "强杀失败 $pkg", it)
            false
        }
    }

    /** 该包是否残留在 hide 态（读不到时按没有残留算） */
    private fun isHidden(pkg: String): Boolean =
        runCatching { dpm.isApplicationHidden(admin, pkg) }.getOrDefault(false)

    /**
     * 落地封锁状态。绝不封锁本 APP。
     *
     * **两条系统封锁 API 都不能用**（2026-08-17 实测）：
     * - `setPackagesSuspended(false)` 返回空的被拒列表（dpm 认定解挂成功），但 `PackageManager`
     *   状态纹丝不动、重启也不恢复，应用一旦被挂起就只能靠卸载重装救回来。有四个应用这样锁死过，
     *   其中一个是配额超限触发的——等于配了额度就等着把应用弄坏。
     * - `setApplicationHidden(true)` 虽然可逆，但会让图标从桌面整个消失、`pm path` 都查不到，
     *   家长直接以为应用被卸载了。
     *
     * 所以封锁改成纯本地实现，不碰系统状态：桌面按挂起集合置灰并禁用点击（`LauncherScreen`），
     * 已封锁却仍在跑的应用由 [com.lockphone.time.TimeGuardService] 的持续收口强杀 + 踢回桌面。
     * 好处是可逆、图标可见、不依赖任何 ROM 行为；代价是从桌面以外的入口仍能拉起应用，
     * 会在下一轮 tick（数秒内）被杀掉踢回。
     *
     * 这里只保留解封方向：把历史遗留的 hide 状态清掉，否则早先被 hide 的应用永远不见。
     */
    fun setPackagesSuspended(pkgs: Collection<String>, suspended: Boolean) {
        if (!isDeviceOwner || suspended) return
        pkgs.filter { it != context.packageName }.forEach { ensureUnhidden(it) }
    }

    /**
     * 解封并核验，返回**仍卡在 hide 态**的包，由调用方保留封锁记录、下一轮继续重试。
     *
     * 解封必须核验而不是发一次就当成功：ROM 可以一边报成功一边不落地（suspend 那套就是这么
     * 坏的，见 [setPackagesSuspended]），而状态一旦被写成「已解封」，就再没有代码路径会回来
     * 重试，应用从此打不开。现在封锁本身不动系统状态，这里核验的是历史 hide 残留有没有清掉。
     */
    fun unsuspendVerified(pkgs: Collection<String>): Set<String> {
        val targets = pkgs.filter { it != context.packageName }
        if (!isDeviceOwner || targets.isEmpty()) return emptySet()
        setPackagesSuspended(targets, false)
        val stuck = targets.filterTo(mutableSetOf()) { isHidden(it) }
        if (stuck.isNotEmpty()) android.util.Log.w(TAG, "解封未落地，下轮重试: ${stuck.joinToString()}")
        return stuck
    }

    /** 兜底解除 hide 残留：hide→unhide 脉冲中途进程被杀会把应用留在隐藏态 */
    fun ensureUnhidden(pkg: String) {
        if (!isDeviceOwner || pkg == context.packageName) return
        runCatching { dpm.setApplicationHidden(admin, pkg, false) }
    }

    fun releaseDeviceOwner() {
        if (!isDeviceOwner) return
        setInputMethodsRestricted(false)
        // 必须在 clearDeviceOwnerApp 之前复位麦克风：POLICY_FIXED 的权限策略在 DO 清除后
        // 是否自动复位没有文档保证，一旦残留就再也没人能改回来了——此时既没有 DO 权限，
        // 系统设置里也改不动 POLICY_FIXED 的项。后果不可逆（输入法语音永久废掉）。
        restoreMicrophoneForInputMethods()
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADJUST_VOLUME)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_USER_SWITCH)
        dpm.setAutoTimeRequired(admin, false)
        setPersistentHome(false)
        @Suppress("DEPRECATION")
        dpm.clearDeviceOwnerApp(context.packageName)
    }

    /** 把输入法的录音权限交回系统默认（用户可自行授予），与 [denyMicrophoneForInputMethods] 对称 */
    private fun restoreMicrophoneForInputMethods() {
        inputMethodPackages().forEach { pkg ->
            runCatching {
                dpm.setPermissionGrantState(
                    admin,
                    pkg,
                    android.Manifest.permission.RECORD_AUDIO,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT,
                )
            }.onFailure { android.util.Log.w(TAG, "复位 $pkg 麦克风失败", it) }
        }
    }

    private fun setPersistentHome(enabled: Boolean) {
        if (enabled) {
            val filter = IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            dpm.addPersistentPreferredActivity(
                admin, filter, ComponentName(context, MainActivity::class.java),
            )
        } else {
            dpm.clearPackagePersistentPreferredActivities(admin, context.packageName)
        }
    }
}
