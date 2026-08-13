package com.lockphone.apps

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.provider.Settings
import com.lockphone.admin.LockController
import java.lang.reflect.Method

/** 杀进程副作用层：轻杀（killBackgroundProcesses）+ 强杀（Device Owner hide 脉冲） */
class AppKiller(private val context: Context, private val lock: LockController) {
    private val am =
        context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    /** 轻杀：只回收后台进程，杀不掉前台服务，无副作用 */
    fun killBackground(pkgs: Collection<String>) {
        pkgs.forEach { runCatching { am.killBackgroundProcesses(it) } }
    }

    /** 强杀：hide→unhide 脉冲，等效 force-stop，能杀前台服务（音乐播放等）。
     *  返回 hide 策略写入成功的包——是否真的死了要用 [importance] 复核。 */
    fun forceStop(pkgs: Collection<String>): Set<String> =
        pkgs.filterTo(mutableSetOf()) { lock.forceStopViaHide(it) }

    private val importanceMethod: Method? by lazy {
        runCatching {
            ActivityManager::class.java.getMethod("getPackageImportance", String::class.java)
        }.onFailure {
            android.util.Log.w(TAG, "取不到 getPackageImportance，进程状态校正已停用", it)
        }.getOrNull()
    }
    private var importanceFailureLogged = false

    /**
     * 该包进程的当前重要度（`IMPORTANCE_*`，越大越不活跃，`IMPORTANCE_GONE` = 没有任何进程）。
     * 这是判断「事件推出来的状态还成不成立」的唯一真值：hide 返回值只说明策略写没写进去，
     * 而挂起、轻杀也会致死，光看 hide 两个方向都会误判。
     *
     * `getPackageImportance` 是 @SystemApi，公开 SDK 里没有只能反射；权限用 appops 的
     * GET_USAGE_STATS 即可（守护本来就依赖它）。读不到时按最活跃值返回——宁可多留一个幻影
     * 可见包（后果是误扣配额、空踢），也不能把活着的应用抹成隐身（后果是完全逃逸）。
     */
    fun importance(pkg: String): Int {
        val method = importanceMethod ?: return ASSUME_ALIVE
        return runCatching { method.invoke(am, pkg) as Int }.getOrElse {
            // 每 tick 都读，失败只报一次，否则刷屏
            if (!importanceFailureLogged) {
                importanceFailureLogged = true
                android.util.Log.w(TAG, "读 $pkg 进程状态失败，进程状态校正已停用", it)
            }
            ASSUME_ALIVE
        }
    }

    /** 全部已安装包（含系统包，由 KillPlanner 过滤） */
    fun installedPackages(): Set<String> =
        context.packageManager.getInstalledApplications(0)
            .map { it.packageName }
            .toSet()

    /** 系统包集合（FLAG_SYSTEM 或系统更新包），杀这些会影响系统正常运行 */
    fun systemPackages(): Set<String> =
        context.packageManager.getInstalledApplications(0)
            .filter {
                it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            }
            .map { it.packageName }
            .toSet()

    /** 有桌面图标、可被孩子主动打开的包（含 vivo 浏览器/应用商店/快应用等系统应用），
     *  外加系统桌面。用它做踢回判据，天然排除来电界面、权限弹窗这类无图标的系统组件，不会误踢。
     *
     *  系统桌面必须单独查 CATEGORY_HOME：vivo 桌面不带 LAUNCHER 图标又是系统包，
     *  既进不了踢回判据也进不了查杀名单，一旦跑到前台（应用崩溃/被回收后系统回落）
     *  守护就完全不管，「只显示白名单」当场失效。 */
    fun launchablePackages(): Set<String> =
        mainActivityPackages(Intent.CATEGORY_LAUNCHER) + mainActivityPackages(Intent.CATEGORY_HOME)

    private fun mainActivityPackages(category: String): Set<String> =
        context.packageManager
            .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
            .map { it.activityInfo.packageName }
            .toSet()

    /** 当前默认输入法所在包，杀掉会导致无法输入 */
    fun defaultImePackage(): String? =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.let { ComponentName.unflattenFromString(it)?.packageName }

    private companion object {
        const val TAG = "AppKiller"
        const val ASSUME_ALIVE = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }
}
