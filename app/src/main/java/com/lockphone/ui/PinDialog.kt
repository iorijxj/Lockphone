package com.lockphone.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.lockphone.security.PinGate
import kotlinx.coroutines.launch

/** 退避最长 2 小时，纯秒数读起来是「请 7200 秒后再试」，按量级换单位 */
private fun lockHint(remainingMs: Long): String {
    val seconds = (remainingMs + 999) / 1000
    val label = when {
        seconds < 60 -> "$seconds 秒"
        seconds < 3600 -> "${(seconds + 59) / 60} 分钟"
        else -> "${(seconds + 3599) / 3600} 小时"
    }
    return "错误次数过多，请 $label 后再试"
}

@Composable
fun PinDialog(
    title: String,
    gate: PinGate,
    onVerify: suspend (String) -> Boolean,
    onSuccess: () -> Unit,
    onDismiss: () -> Unit,
) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            androidx.compose.foundation.layout.Column {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.filter(Char::isDigit).take(256) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                )
                error?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (busy) return@TextButton
                if (!gate.canAttempt()) {
                    error = lockHint(gate.remainingLockMs())
                    return@TextButton
                }
                busy = true
                scope.launch {
                    try {
                        if (onVerify(pin)) {
                            gate.recordSuccess()
                            onSuccess()
                        } else {
                            gate.recordFailure()
                            pin = ""
                            error = if (gate.canAttempt()) "密码错误"
                            else lockHint(gate.remainingLockMs())
                        }
                    } finally {
                        busy = false
                    }
                }
            }) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
