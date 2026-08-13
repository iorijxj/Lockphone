package com.lockphone.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lockphone.apps.AppEntry
import com.lockphone.time.TimeWindow

/** 白名单与限时管理二级页：整页全屏滚动，最大化可操作区域 */
@Composable
fun WhitelistScreen(
    allApps: List<AppEntry>,
    whitelist: Set<String>,
    onToggle: (String, Boolean) -> Unit,
    whitelistQuota: Map<String, Int>,
    usageUsed: Map<String, Int>,
    quotaSuspended: Set<String>,
    onSetQuota: (String, Int?) -> Unit,
    onAddBonus: (String, Int) -> Unit,
    appWindowsWeekday: Map<String, List<TimeWindow>>,
    appWindowsWeekend: Map<String, List<TimeWindow>>,
    onSetWindows: (String, Boolean, List<TimeWindow>) -> Unit,
    onBack: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 返回") }
            Text("白名单与限时", fontSize = 20.sp, modifier = Modifier.padding(start = 8.dp))
        }
        Text(
            "勾选后出现在孩子桌面",
            fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        LazyColumn {
            items(allApps, key = { it.packageName }) { app ->
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = app.packageName in whitelist,
                            onCheckedChange = { onToggle(app.packageName, it) },
                        )
                        Text(app.label, modifier = Modifier.weight(1f))
                    }
                    if (app.packageName in whitelist) {
                        AppQuotaControls(
                            pkg = app.packageName,
                            quotaMinutes = whitelistQuota[app.packageName],
                            usedSeconds = usageUsed[app.packageName] ?: 0,
                            suspended = app.packageName in quotaSuspended,
                            onSetQuota = onSetQuota,
                            onAddBonus = onAddBonus,
                        )
                        AppWindowsControls(
                            pkg = app.packageName,
                            weekdayWindows = appWindowsWeekday[app.packageName] ?: emptyList(),
                            weekendWindows = appWindowsWeekend[app.packageName] ?: emptyList(),
                            onSetWindows = onSetWindows,
                        )
                    }
                }
            }
        }
    }
}

/** 每应用可用时段编辑：工作日/周末各一组，未添加 = 全天可用 */
@Composable
private fun AppWindowsControls(
    pkg: String,
    weekdayWindows: List<TimeWindow>,
    weekendWindows: List<TimeWindow>,
    onSetWindows: (String, Boolean, List<TimeWindow>) -> Unit,
) {
    Column(modifier = Modifier.padding(start = 48.dp)) {
        Text("可用时段（未添加 = 全天可用）", fontSize = 12.sp)
        TimeWindowListEditor(
            label = "工作日",
            windows = weekdayWindows,
            onWindowsChange = { onSetWindows(pkg, false, it) },
        )
        TimeWindowListEditor(
            label = "周末",
            windows = weekendWindows,
            onWindowsChange = { onSetWindows(pkg, true, it) },
        )
    }
}

@Composable
private fun AppQuotaControls(
    pkg: String,
    quotaMinutes: Int?,
    usedSeconds: Int,
    suspended: Boolean,
    onSetQuota: (String, Int?) -> Unit,
    onAddBonus: (String, Int) -> Unit,
) {
    val limited = quotaMinutes != null
    var minutesText by remember(pkg) { mutableStateOf(quotaMinutes?.toString() ?: "30") }
    var bonusText by remember(pkg) { mutableStateOf("") }

    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 48.dp)) {
        Text("限时", fontSize = 13.sp, modifier = Modifier.padding(end = 4.dp))
        Switch(
            checked = limited,
            onCheckedChange = { on ->
                onSetQuota(pkg, if (on) minutesText.toIntOrNull()?.takeIf { it > 0 } ?: 30 else null)
            },
        )
        if (limited) {
            OutlinedTextField(
                value = minutesText,
                onValueChange = {
                    minutesText = it.filter(Char::isDigit).take(4)
                    minutesText.toIntOrNull()?.takeIf { n -> n > 0 }?.let { n -> onSetQuota(pkg, n) }
                },
                label = { Text("分钟") },
                singleLine = true,
                modifier = Modifier.width(100.dp).padding(start = 8.dp),
            )
        }
    }
    if (limited) {
        Text(
            "今日已用 ${usedSeconds / 60} / $quotaMinutes 分" + if (suspended) "（已用完）" else "",
            fontSize = 12.sp,
            modifier = Modifier.padding(start = 48.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 48.dp)) {
            OutlinedTextField(
                value = bonusText,
                onValueChange = { bonusText = it.filter(Char::isDigit).take(4) },
                label = { Text("加时") },
                singleLine = true,
                modifier = Modifier.width(96.dp),
            )
            TextButton(onClick = {
                bonusText.toIntOrNull()?.takeIf { it > 0 }?.let {
                    onAddBonus(pkg, it * 60)
                    bonusText = ""
                }
            }) { Text("加时") }
            TextButton(onClick = { onAddBonus(pkg, 5 * 60) }) { Text("+5分") }
        }
    }
}
