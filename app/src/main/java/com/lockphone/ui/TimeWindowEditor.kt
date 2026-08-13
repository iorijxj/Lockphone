package com.lockphone.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedTextField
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
import com.lockphone.time.TimeWindow

private val HHMM_PATTERN = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$")

internal fun hhmmToMinute(s: String): Int? =
    HHMM_PATTERN.matchEntire(s)?.let { it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt() }

internal fun minuteToHHmm(m: Int): String = "%02d:%02d".format(m / 60, m % 60)

/** 单条时段编辑行：HH:mm 起止输入 + 删除，起止相同视为无效不提交 */
@Composable
fun TimeWindowRow(
    window: TimeWindow,
    onChange: (TimeWindow) -> Unit,
    onDelete: () -> Unit,
) {
    var startText by remember(window) { mutableStateOf(minuteToHHmm(window.startMinute)) }
    var endText by remember(window) { mutableStateOf(minuteToHHmm(window.endMinute)) }
    // 提交时同时取两个输入框的最新值，避免用过期的 window 字段互相覆盖；起止相同视为无效不提交
    fun commit() {
        val start = hhmmToMinute(startText) ?: return
        val end = hhmmToMinute(endText) ?: return
        if (start != end) onChange(TimeWindow(start, end))
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 8.dp)) {
        OutlinedTextField(
            value = startText,
            onValueChange = {
                startText = it.filter { c -> c.isDigit() || c == ':' }.take(5)
                commit()
            },
            label = { Text("开始") },
            singleLine = true,
            modifier = Modifier.width(96.dp),
        )
        Text("至", modifier = Modifier.padding(horizontal = 8.dp))
        OutlinedTextField(
            value = endText,
            onValueChange = {
                endText = it.filter { c -> c.isDigit() || c == ':' }.take(5)
                commit()
            },
            label = { Text("结束") },
            singleLine = true,
            modifier = Modifier.width(96.dp),
        )
        TextButton(onClick = onDelete) { Text("删除") }
    }
}

/** 一组时段的列表编辑：标签 + 各时段行 + 添加按钮，回调整表 */
@Composable
fun TimeWindowListEditor(
    label: String,
    windows: List<TimeWindow>,
    onWindowsChange: (List<TimeWindow>) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 13.sp, modifier = Modifier.padding(end = 4.dp))
        TextButton(onClick = {
            onWindowsChange(windows + TimeWindow(18 * 60, 20 * 60))
        }) { Text("＋ 添加") }
    }
    windows.forEachIndexed { index, window ->
        TimeWindowRow(
            window = window,
            onChange = { new -> onWindowsChange(windows.mapIndexed { i, w -> if (i == index) new else w }) },
            onDelete = { onWindowsChange(windows.filterIndexed { i, _ -> i != index }) },
        )
    }
}
