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

class LockController(private val context: Context) {
    private val dpm =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private val am =
        context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val admin = ComponentName(context, LockAdminReceiver::class.java)

    val isDeviceOwner: Boolean
        get() = dpm.isDeviceOwnerApp(context.packageName)

    fun applyPolicies(whitelist: Set<String>) {
        if (!isDeviceOwner) return
        dpm.setLockTaskPackages(admin, (whitelist + context.packageName).toTypedArray())
        dpm.setLockTaskFeatures(
            admin,
            DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD or
                DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS or
                DevicePolicyManager.LOCK_TASK_FEATURE_HOME,
        )
        dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
        dpm.addUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
        dpm.setAutoTimeRequired(admin, true)
        // 第三方输入法（搜狗/百度等）的键盘工具栏内置浏览器与小游戏，全程不启动 Activity，
        // 守护完全看不见；且输入法包被排除出查杀范围，等于永久豁免区。空列表 = 只允许系统输入法
        setInputMethodsRestricted(true)
        denyMicrophoneForInputMethods()
        setPersistentHome(true)
        grantNotificationPermission()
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
     */
    fun setInputMethodsRestricted(restricted: Boolean) {
        if (!isDeviceOwner) return
        runCatching {
            // 返回 false = 系统拒绝：当前已启用的输入法不在允许列表且非系统 IME 时，
            // AOSP 直接不做任何改动。丢弃返回值会让「以为封堵了、其实没生效」，必须记日志
            val ok = dpm.setPermittedInputMethods(
                admin,
                if (restricted) PERMITTED_INPUT_METHODS.toList() else null,
            )
            if (!ok) {
                android.util.Log.w(TAG, "输入法限制被系统拒绝（有已启用的输入法不在允许清单内）")
            }
        }.onFailure { android.util.Log.w(TAG, "输入法限制设置失败", it) }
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

    /** 兜底解除 hide 残留：hide→unhide 脉冲中途进程被杀会把应用留在隐藏态 */
    fun ensureUnhidden(pkg: String) {
        if (!isDeviceOwner || pkg == context.packageName) return
        runCatching { dpm.setApplicationHidden(admin, pkg, false) }
    }

    fun releaseDeviceOwner() {
        if (!isDeviceOwner) return
        setInputMethodsRestricted(false)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADJUST_VOLUME)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_CONFIG_DATE_TIME)
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_ADD_USER)
        dpm.setAutoTimeRequired(admin, false)
        setPersistentHome(false)
        @Suppress("DEPRECATION")
        dpm.clearDeviceOwnerApp(context.packageName)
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
