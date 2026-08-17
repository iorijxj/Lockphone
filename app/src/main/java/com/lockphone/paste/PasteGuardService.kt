package com.lockphone.paste

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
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
        // 面板窗口（package=android）不是应用窗口，不会走到下面的 TYPE_APPLICATION
        // 分支去更新 foregroundPkg，所以面板判定必须放在更新前台包之前单独处理。
        if (isClipboardPanel(event)) {
            dismissClipboardPanel()
            return
        }
        val pkg = event.packageName?.toString() ?: return
        val windowId = event.windowId
        // 先在全部窗口上判断匹配，再统一 recycle：不依赖 any 的短路语义，
        // 否则命中项之后、还没被访问到的窗口会被短路跳过、永远不会被回收。
        val windowList = windows
        val isAppWindow = windowList.any { it.id == windowId && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        windowList.forEach { it.recycle() }
        if (isAppWindow && pkg != foregroundPkg) {
            foregroundPkg = pkg
            clearClipboardIfBlocked(pkg)
        }
    }

    /**
     * 前台切到非放行应用就清剪贴板。Android 10 只限制**读**剪贴板、不限制写，
     * 后台调 clearPrimaryClip 实测有效（见 spec 的可行性实测结论），
     * 不需要悬浮窗提权，也不需要拉起透明 Activity。
     */
    private fun clearClipboardIfBlocked(pkg: String) {
        if (guardPaused) return
        if (pkg == packageName || pkg in allowed) return
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.clearPrimaryClip()
        }
    }

    /**
     * vivo 把剪贴板历史做在 system_server 里（窗口 VivoClipboardGridDialog，package=android），
     * 第三方应用清不掉那份历史，只能在面板弹出来的瞬间把它关掉。
     */
    private fun isClipboardPanel(event: AccessibilityEvent): Boolean {
        if (guardPaused) return false
        if (foregroundPkg in allowed) return false
        val cls = event.className?.toString() ?: return false
        return cls.contains(CLIPBOARD_PANEL_HINT)
    }

    private fun dismissClipboardPanel() {
        performGlobalAction(GLOBAL_ACTION_BACK)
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
        rollback(decision.restoreTo)
        scope.launch {
            runCatching {
                com.lockphone.audit.AuditLog(applicationContext)
                    .record(com.lockphone.audit.AuditType.PASTE_BLOCKED, pkg)
            }
        }
    }

    /**
     * 还原输入框。SET_TEXT 对自绘输入框可能无效，失败则退而求其次清空——
     * 留半段粘贴进去的文字比彻底清空更糟（孩子只需再补几个字）。
     *
     * 不用 event.source：实机验证过它可能返回一个过期/占位节点
     * （isEditable=false、isFocused=false、className=null），对它 SET_TEXT 会返回 true
     * 但什么也不改。改用 findFocus(FOCUS_INPUT) 拿真正持有输入焦点的节点，
     * 拿不到或不可编辑再退一步从 rootInActiveWindow 递归找。
     */
    private fun rollback(restoreTo: String) {
        val (node, path) = findEditableFocusedNode()
        if (node == null) {
            probeRollback(path = path, node = null, restoreOk = null, clearOk = null)
            return
        }
        val restoreOk = setText(node, restoreTo)
        val clearOk = if (!restoreOk) setText(node, "") else null
        probeRollback(path = path, node = node, restoreOk = restoreOk, clearOk = clearOk)
        node.recycle()
    }

    /** 优先 findFocus(FOCUS_INPUT)，不可编辑或拿不到时退一步递归找 */
    private fun findEditableFocusedNode(): Pair<AccessibilityNodeInfo?, String> {
        val focusedInput = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focusedInput != null) {
            if (focusedInput.isEditable) return focusedInput to "findFocus"
            focusedInput.recycle()
        }
        val root = rootInActiveWindow ?: return null to "none"
        val found = findEditableFocusedRecursive(root, depth = 0)
        if (found !== root) root.recycle()
        return found to if (found != null) "root_recursive" else "none"
    }

    /**
     * 深度限内递归找第一个可编辑且持有焦点的节点。深度上限防病态布局卡主线程；
     * 沿途每个 getChild() 拿到的节点用完都要 recycle()，命中的那个例外——它要被
     * 一路原样传回调用方使用，不能在这里回收。
     */
    private fun findEditableFocusedRecursive(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocused) return node
        if (depth >= MAX_SEARCH_DEPTH) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableFocusedRecursive(child, depth + 1)
            if (found != null) {
                if (found !== child) child.recycle()
                return found
            }
            child.recycle()
        }
        return null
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
     * path：节点来自哪条路径——findFocus / root_recursive / none（两条都没拿到）。
     */
    private fun probeRollback(
        path: String,
        node: AccessibilityNodeInfo?,
        restoreOk: Boolean?,
        clearOk: Boolean?,
    ) {
        val line = buildString {
            append("ROLLBACK decision=Rollback path=").append(path)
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
        const val MAX_SEARCH_DEPTH = 12
        const val CLIPBOARD_PANEL_HINT = "VivoClipboard"
    }
}
