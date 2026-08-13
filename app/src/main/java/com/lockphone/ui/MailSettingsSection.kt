package com.lockphone.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lockphone.mail.MailConfig

/**
 * 邮件预警配置：紧急事件即时发、每日固定时刻发汇总。
 * 授权码是 163 邮箱的「客户端授权码」（邮箱设置里开启 SMTP 服务后获取），不是登录密码。
 */
@Composable
fun MailSettingsSection(
    config: MailConfig,
    onConfigChange: (MailConfig) -> Unit,
    onSendTest: () -> Unit,
    testResult: String?,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
        Text("邮件预警（异常即时告警 + 每日汇总）", modifier = Modifier.weight(1f))
        Switch(
            checked = config.enabled,
            onCheckedChange = { onConfigChange(config.copy(enabled = it)) },
        )
    }
    if (!config.enabled) return

    Column(modifier = Modifier.padding(start = 8.dp)) {
        BufferedField(
            initial = config.senderEmail,
            label = "发件邮箱（163）",
            onCommit = { onConfigChange(config.copy(senderEmail = it)) },
        )
        BufferedField(
            initial = config.authCode,
            label = "客户端授权码",
            masked = true,
            onCommit = { onConfigChange(config.copy(authCode = it)) },
        )
        Text(
            "在 163 邮箱「设置 → POP3/SMTP/IMAP」开启 SMTP 服务后获取授权码，不是邮箱登录密码",
            fontSize = 11.sp,
            color = Color.Gray,
        )
        BufferedField(
            initial = config.recipient,
            label = "收件邮箱",
            onCommit = { onConfigChange(config.copy(recipient = it)) },
        )
        DailyHourRow(config.dailyHour) { onConfigChange(config.copy(dailyHour = it)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = onSendTest,
                enabled = testResult != SENDING_HINT,
            ) { Text("发送测试邮件") }
            testResult?.let { Text(it, fontSize = 12.sp, color = Color.Gray) }
        }
    }
}

const val SENDING_HINT = "发送中…"

/** 本地缓冲输入：直接绑 DataStore 会逐字符触发写盘+重组往返，快速输入时掉字 */
@Composable
private fun BufferedField(
    initial: String,
    label: String,
    masked: Boolean = false,
    onCommit: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            onCommit(it.trim())
        },
        label = { Text(label) },
        visualTransformation = if (masked) PasswordVisualTransformation() else VisualTransformation.None,
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun DailyHourRow(hour: Int, onChange: (Int) -> Unit) {
    var text by remember(hour) { mutableStateOf(hour.toString()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("每日汇总发送时间（0~23 点）", fontSize = 13.sp, modifier = Modifier.weight(1f))
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it.filter(Char::isDigit).take(2)
                text.toIntOrNull()?.takeIf { n -> n in 0..23 }?.let(onChange)
            },
            label = { Text("点") },
            singleLine = true,
            modifier = Modifier.width(88.dp),
        )
    }
}
