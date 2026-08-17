package com.lockphone.paste

import android.accessibilityservice.AccessibilityService
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.lockphone.data.DEFAULT_PASTE_ALLOWED
import com.lockphone.data.SettingsRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 粘贴管控的唯一事件入口。三层拦截见
 * docs/superpowers/specs/2026-08-17-粘贴管控-design.md。
 */
class PasteGuardService : AccessibilityService() {

    /** 当前前台包。面板窗口的 packageName 是 "android"，不能拿它冲掉真正的前台包 */
    private var foregroundPkg: String = ""

    private lateinit var repo: SettingsRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var allowed: Set<String> = DEFAULT_PASTE_ALLOWED
    @Volatile private var guardPaused: Boolean = false

    // 无障碍服务在系统重连场景下会重复回调 onServiceConnected；没有这个哨兵，
    // 每次重连都会在同一个 scope 上再叠加两个 collector 协程，随重连次数线性泄漏。
    private var started = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (started) return
        started = true
        repo = SettingsRepository(applicationContext)
        scope.launch { repo.pasteAllowed.collect { allowed = it } }
        scope.launch { repo.guardPaused.collect { guardPaused = it } }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        // TODO(Task 8 删除)：临时诊断录制，用于测 className 与上屏字数
        probe(event)

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> updateForegroundPkg(event)
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> handleTextChanged(event)
        }
    }

    /**
     * 只认应用窗口（TYPE_APPLICATION）来更新前台包，不能只排除 "android"——
     * 实机采样证实以下窗口都会以自己的包名触发本事件，若不过滤会把真正的前台包冲掉：
     * com.qianwen.ime（输入法）、com.vivo.secime.service（输入法）、
     * com.vivo.upslide（vivo 侧边栏手势，FrameLayout）。
     */
    private fun updateForegroundPkg(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        val windowId = event.windowId
        // 先在全部窗口上判断匹配，再统一 recycle：不依赖 any 的短路语义，
        // 否则命中项之后、还没被访问到的窗口会被短路跳过、永远不会被回收。
        val windowList = windows
        val isAppWindow = windowList.any { it.id == windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        windowList.forEach { it.recycle() }
        if (isAppWindow) foregroundPkg = pkg
    }

    private fun handleTextChanged(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        val decision = PasteDetector.judge(
            packageName = pkg,
            selfPackage = packageName,
            addedCount = event.addedCount,
            beforeText = event.beforeText?.toString() ?: "",
            isPassword = event.isPassword,
            allowed = allowed,
            guardPaused = guardPaused,
        )
        if (decision !is PasteDetector.Decision.Rollback) return
        rollback(event.source, decision.restoreTo)
    }

    /**
     * 还原输入框。SET_TEXT 对自绘输入框可能无效，失败则退而求其次清空——
     * 留半段粘贴进去的文字比彻底清空更糟（孩子只需再补几个字）。
     */
    private fun rollback(node: AccessibilityNodeInfo?, restoreTo: String) {
        if (node == null) {
            probeRollback(sourceNull = true)
            return
        }
        val restoreOk = setText(node, restoreTo)
        val clearOk = if (!restoreOk) setText(node, "") else null
        probeRollback(sourceNull = false, node = node, restoreOk = restoreOk, clearOk = clearOk)
        node.recycle()
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }
            .getOrDefault(false)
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

    /**
     * 判定为 Rollback 之后的诊断：只记布尔值/长度/包名/类名，绝不记 restoreTo 或节点文本内容。
     */
    private fun probeRollback(
        sourceNull: Boolean,
        node: AccessibilityNodeInfo? = null,
        restoreOk: Boolean? = null,
        clearOk: Boolean? = null,
    ) {
        val line = buildString {
            append("ROLLBACK decision=Rollback sourceNull=").append(sourceNull)
            if (node != null) {
                append(" editable=").append(node.isEditable)
                append(" focused=").append(node.isFocused)
                append(" pkg=").append(node.packageName)
                append(" cls=").append(node.className)
            }
            append(" restoreOk=").append(restoreOk)
            append(" clearOk=").append(clearOk)
        }
        runCatching {
            File(filesDir, PROBE_FILE).appendText(line + "\n")
        }
    }

    private companion object {
        const val PROBE_FILE = "paste_probe.log"
    }
}
