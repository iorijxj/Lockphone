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

    /** Device Owner 挂起应用：阻止再次拉起、跨重启保留。绝不挂起本 APP。 */
    fun setPackageSuspended(pkg: String, suspended: Boolean) {
        if (!isDeviceOwner || pkg == context.packageName) return
        dpm.setPackagesSuspended(admin, arrayOf(pkg), suspended)
    }

    /**
     * hide→unhide 脉冲：hide 会对包执行等效 force-stop，能杀掉带前台服务的进程。
     * 返回是否真的杀掉了——失败时调用方必须继续把该包当成活着的，否则活着的应用会被
     * 从可见集合抹掉且不再发新的 RESUMED，计时/踢回/police 全部失明，等于完全逃逸。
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

    /** 批量挂起/解挂；dpm 返回被拒包列表，记日志供远程诊断 */
    fun setPackagesSuspended(pkgs: Collection<String>, suspended: Boolean) {
        if (!isDeviceOwner) return
        val targets = pkgs.filter { it != context.packageName }.toTypedArray()
        if (targets.isEmpty()) return
        runCatching { dpm.setPackagesSuspended(admin, targets, suspended) }
            .onSuccess { failed ->
                if (failed.isNotEmpty()) {
                    android.util.Log.w(TAG, "挂起($suspended)被拒: ${failed.joinToString()}")
                }
            }
            .onFailure { android.util.Log.w(TAG, "批量挂起($suspended)失败", it) }
    }

    /**
     * 解挂并核验，返回**仍然没解开**的包。
     *
     * 这台 vivo 上实测：`setPackagesSuspended(false)` 返回的被拒列表是空的（dpm 认为解挂成功），
     * 但 `PackageManager` 状态纹丝不动，重启也不恢复——应用过了可用时段依旧打不开，只能重装。
     * 所以解挂不能只发一次就当成功：先按 [isPackageSuspended] 核验，没解开的用 hide 脉冲把状态
     * 冲开再解一次；到这一步还卡着的交回调用方，由它保留挂起记录、下一轮继续重试。
     */
    fun unsuspendVerified(pkgs: Collection<String>): Set<String> {
        val targets = pkgs.filter { it != context.packageName }
        if (!isDeviceOwner || targets.isEmpty()) return emptySet()
        setPackagesSuspended(targets, false)
        val stuck = targets.filter { stillSuspended(it) }
        if (stuck.isEmpty()) return emptySet()
        android.util.Log.w(TAG, "解挂未落地，改走 hide 脉冲: ${stuck.joinToString()}")
        stuck.forEach { pkg ->
            runCatching {
                dpm.setApplicationHidden(admin, pkg, true)
                dpm.setApplicationHidden(admin, pkg, false)
                dpm.setPackagesSuspended(admin, arrayOf(pkg), false)
            }.onFailure { android.util.Log.w(TAG, "hide 脉冲解挂失败 $pkg", it) }
        }
        return stuck.filterTo(mutableSetOf()) { stillSuspended(it) }
    }

    /** 读不到状态时按「已解开」算：宁可少重试一轮，也不让包永远留在挂起记录里 */
    private fun stillSuspended(pkg: String): Boolean =
        runCatching { dpm.isPackageSuspended(admin, pkg) }.getOrDefault(false)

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
