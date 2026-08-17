package com.lockphone.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lockphone.apps.AppEntry

/**
 * 逐应用勾选麦克风权限。只列出**声明了录音权限**的应用——没声明的应用勾不勾都没有意义。
 *
 * 输入法行强制显示为禁用：输入法能看到全部输入内容，再加录音能力风险过高，不允许家长误开。
 */
@Composable
fun MicPermissionScreen(
    apps: List<AppEntry>,
    allowed: Set<String>,
    inputMethods: Set<String>,
    onToggle: (String, Boolean) -> Unit,
    onBack: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 返回") }
            Text("录音权限", fontSize = 20.sp, modifier = Modifier.padding(start = 8.dp))
        }
        Text(
            "只有勾选的应用能用麦克风；未勾选的应用申请录音会被直接拒绝，孩子点「允许」也无效。",
            fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        LazyColumn {
            items(apps, key = { it.packageName }) { app ->
                val locked = app.packageName in inputMethods
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                ) {
                    Checkbox(
                        checked = !locked && app.packageName in allowed,
                        enabled = !locked,
                        onCheckedChange = { onToggle(app.packageName, it) },
                    )
                    Text(app.label, modifier = Modifier.weight(1f))
                    if (locked) Text("输入法禁止", fontSize = 12.sp)
                }
            }
        }
    }
}
