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
 * 逐应用勾选是否允许粘贴。默认全部不勾 = 全都不能粘贴，只能手打。
 */
@Composable
fun PastePermissionScreen(
    apps: List<AppEntry>,
    allowed: Set<String>,
    onToggle: (String, Boolean) -> Unit,
    onBack: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 返回") }
            Text("粘贴权限", fontSize = 20.sp, modifier = Modifier.padding(start = 8.dp))
        }
        Text(
            "只有勾选的应用能粘贴文字；未勾选的应用里，一次贴进大段文字会被立即清掉，只能自己打字。",
            fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        LazyColumn {
            items(apps, key = { it.packageName }) { app ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                ) {
                    Checkbox(
                        checked = app.packageName in allowed,
                        onCheckedChange = { onToggle(app.packageName, it) },
                    )
                    Text(app.label, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
