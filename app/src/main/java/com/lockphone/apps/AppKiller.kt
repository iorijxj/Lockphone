package com.lockphone.apps

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.provider.Settings
import com.lockphone.admin.LockController

/** 杀进程副作用层：轻杀（killBackgroundProcesses）+ 强杀（Device Owner hide 脉冲） */
class AppKiller(private val context: Context, private val lock: LockController) {
    private val am =
        context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    /** 轻杀：只回收后台进程，杀不掉前台服务，无副作用 */
    fun killBackground(pkgs: Collection<String>) {
        pkgs.forEach { runCatching { am.killBackgroundProcesses(it) } }
    }

    /** 强杀：hide→unhide 脉冲，等效 force-stop，能杀前台服务（音乐播放等） */
    fun forceStop(pkgs: Collection<String>) {
        pkgs.forEach { lock.forceStopViaHide(it) }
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

    /** 当前默认输入法所在包，杀掉会导致无法输入 */
    fun defaultImePackage(): String? =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.let { ComponentName.unflattenFromString(it)?.packageName }
}
