package com.lockphone.apps

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable

data class AppEntry(val packageName: String, val label: String, val icon: Drawable)

class AppListProvider(private val context: Context) {
    fun launchableApps(): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != context.packageName }
            .distinctBy { it.activityInfo.packageName }
            .map {
                AppEntry(
                    packageName = it.activityInfo.packageName,
                    label = it.loadLabel(pm).toString(),
                    icon = it.loadIcon(pm),
                )
            }
            .sortedBy { it.label }
    }

    /**
     * 声明了录音权限的应用，供家长逐个勾选。
     *
     * 不能复用 [launchableApps]：真机上 `com.vivo.aiservice`、`com.vivo.upnpserver`、
     * `com.vivo.sdkplugin` 这些都申请麦克风却没有桌面图标，按 LAUNCHER 入口筛会整类漏掉。
     */
    fun micDeclaringApps(): List<AppEntry> {
        val pm = context.packageManager
        return pm.getInstalledPackages(android.content.pm.PackageManager.GET_PERMISSIONS)
            .filter {
                it.packageName != context.packageName &&
                    it.requestedPermissions?.contains(android.Manifest.permission.RECORD_AUDIO) == true
            }
            .map {
                AppEntry(
                    packageName = it.packageName,
                    label = pm.getApplicationLabel(it.applicationInfo).toString(),
                    icon = pm.getApplicationIcon(it.applicationInfo),
                )
            }
            .sortedBy { it.label }
    }

    /** 输入法包集合：家长界面要把这些行锁住（输入法一律禁止录音，见 LockController） */
    fun inputMethodPackages(): Set<String> =
        context.packageManager
            .queryIntentServices(Intent("android.view.InputMethod"), 0)
            .mapTo(mutableSetOf()) { it.serviceInfo.packageName }

    fun launch(packageName: String) {
        context.packageManager.getLaunchIntentForPackage(packageName)?.let {
            context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
