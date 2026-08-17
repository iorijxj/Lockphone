package com.lockphone.paste

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import java.io.File

/**
 * 粘贴管控的唯一事件入口。三层拦截见
 * docs/superpowers/specs/2026-08-17-粘贴管控-design.md。
 */
class PasteGuardService : AccessibilityService() {

    /** 当前前台包。面板窗口的 packageName 是 "android"，不能拿它冲掉真正的前台包 */
    private var foregroundPkg: String = ""

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // TODO(Task 8 删除)：临时诊断录制，用于测 className 与上屏字数
        probe(event)

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString() ?: return
                if (pkg != "android") foregroundPkg = pkg
            }
        }
    }

    override fun onInterrupt() = Unit

    // ---------- 以下为临时诊断代码，Task 8 整块删除 ----------

    private fun probe(event: AccessibilityEvent) {
        val line = buildString {
            append(if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) "TEXT " else "WIN  ")
            append("pkg=").append(event.packageName)
            append(" cls=").append(event.className)
            append(" added=").append(event.addedCount)
            append(" removed=").append(event.removedCount)
            append(" beforeLen=").append(event.beforeText?.length ?: -1)
            append(" pwd=").append(event.isPassword)
        }
        runCatching {
            File(filesDir, PROBE_FILE).appendText(line + "\n")
        }
    }

    private companion object {
        const val PROBE_FILE = "paste_probe.log"
    }
}
