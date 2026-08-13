package com.lockphone.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * 配置损坏但 Device Owner 仍在时显示。
 *
 * 关键是**不能退回配置向导**：向导会让当前使用者设置新 PIN 并成为家长，孩子只要能让
 * DataStore 损坏就能夺权。DO 状态由系统持有、不受 DataStore 影响，所以「DO 在但读不到 PIN」
 * 必然是数据损坏而不是首次安装，此时唯一正确的行为是停在这里等家长用 adb 恢复。
 */
@Composable
fun RecoveryScreen() {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("配置文件损坏", style = MaterialTheme.typography.headlineSmall)
        Text(
            "管控策略仍在生效，但家长设置读不出来了。\n" +
                "请家长用电脑连接手机后恢复配置备份，或重新安装本应用。\n\n" +
                "为防止误设新密码夺权，这里不提供重新配置入口。",
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 16.dp),
        )
    }
}
