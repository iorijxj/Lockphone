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
    fun importance(pkg: String): Int = importanceOrNull(pkg) ?: ASSUME_ALIVE

    /**
     * 同 [importance]，但读不到时返回 null 而不是替一个值。
     *
     * 两个方向的兜底不能共用一个默认值：**剔除**幻影可见包时读不到要当「还活着」（宁可误扣
     * 配额，不可把活着的应用抹成隐身 → 那是完全逃逸）；**补入**屏幕上的包时读不到必须当
     * 「不在屏幕上」，否则最近用过的 3 个包会被无条件当成一直可见，每 tick 全部扣时间。
     * 同一个值在两条路上语义相反，所以调用方必须能区分「读到了」和「读不到」。
     */
    fun importanceOrNull(pkg: String): Int? {
        val method = importanceMethod ?: return null
        return runCatching { method.invoke(am, pkg) as Int }.getOrElse {
            // 每 tick 都读，失败只报一次，否则刷屏
            if (!importanceFailureLogged) {
                importanceFailureLogged = true
                android.util.Log.w(TAG, "读 $pkg 进程状态失败，进程状态校正已停用", it)
            }
            null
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
        mainActivityPackages(Intent.CATEGORY_LAUNCHER) +
            mainActivityPackages(Intent.CATEGORY_HOME) +
            installedHighRiskEntries()

    /**
     * 「有桌面图标」这个判据漏掉了一整类东西：**没有图标、但能被 deeplink 从别的应用拉起的
     * 系统入口**。真机核实 `com.vivo.hybrid`（快应用引擎）既没有 LAUNCHER 也没有 HOME 活动，
     * 又是系统包（进不了 killableVictims），于是踢回、police、时段执行三条线全部不触发——
     * 和 v18 修 `com.bbk.launcher2` 之前完全同构，而它是「免安装小游戏」的宿主进程，
     * 界面上看不出是快应用。
     *
     * 这里只列在本机实际存在的包，避免把不存在的包名塞进判据集合造成误解。
     */
    private fun installedHighRiskEntries(): Set<String> {
        val installed = installedPackages()
        return HIGH_RISK_SYSTEM_ENTRIES.filterTo(mutableSetOf()) { it in installed }
    }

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

        /** 无桌面图标但能被 deeplink 拉起的高危系统入口，详见 [installedHighRiskEntries] */
        val HIGH_RISK_SYSTEM_ENTRIES = setOf(
            "com.vivo.hybrid",   // 快应用引擎：免安装小游戏的宿主进程，实测无 LAUNCHER/HOME
            "com.vivo.browser",
            "com.android.browser",
            // 铃声选择器与文件选择器：闹钟「自定义铃声」的两条入口。前者由 MediaProvider 提供，
            // 拒掉时钟的存储权限只能让它的列表变空；后者直接浏览文件系统，连 .nomedia 都绕得过，
            // 是把有声书设成闹钟铃声的最后一条路。真机核实：
            //   RINGTONE_PICKER  → com.android.providers.media/.RingtonePickerActivity
            //   GET_CONTENT audio/* → com.android.documentsui/.picker.PickActivity
            // 这个集合只喂给 launchablePackages → cachedLaunchable → kickIntruders，**只踢回不强杀**
            // （见 killableVictims 是另一套）。MediaProvider 是媒体系统的核心进程，杀它会连带
            // 相册/音频/下载全线异常，绝不能进强杀名单。
            "com.android.providers.media",
            "com.android.documentsui",
        )
    }
}
