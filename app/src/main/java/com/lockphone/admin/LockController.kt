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
        setPersistentHome(true)
        grantNotificationPermission()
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
        if (isDeviceOwner) setPersistentHome(false)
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

    /** hide→unhide 脉冲：hide 会对包执行等效 force-stop，能杀掉带前台服务的进程 */
    fun forceStopViaHide(pkg: String) {
        if (!isDeviceOwner || pkg == context.packageName) return
        runCatching {
            // hide 返回 false = ROM 拒绝，此时该包实际没被杀，记日志供远程诊断
            if (!dpm.setApplicationHidden(admin, pkg, true)) {
                android.util.Log.w(TAG, "hide 被拒，无法强杀 $pkg")
            }
            dpm.setApplicationHidden(admin, pkg, false)
        }.onFailure { android.util.Log.w(TAG, "强杀失败 $pkg", it) }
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
