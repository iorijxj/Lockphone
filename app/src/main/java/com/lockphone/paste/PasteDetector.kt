package com.lockphone.paste

/**
 * 「这次文本变化是粘贴还是手打」的判定，纯逻辑无 Android 依赖（对标 [com.lockphone.time.ForegroundTracker]）。
 *
 * 判定只看**一次事件新增了多少字符**：手打一次最多蹦一两个字符，输入法联想整句一般 ≤10 字，
 * 而粘贴是一次性灌进来一整段。不看文本内容——服务能看到孩子输入的一切，
 * 内容一旦进入判定逻辑就迟早会被写进日志或审计，这里从源头上不接触它。
 */
object PasteDetector {

    /**
     * 判定为粘贴的最小新增字符数。
     * 实测依据见 docs/superpowers/specs/2026-08-17-粘贴管控-design.md：
     * 千问输入法一次上屏不超过该值，故不会误伤手打。
     */
    const val PASTE_MIN_CHARS = 15

    sealed interface Decision {
        /** 放行，不做任何事 */
        data object Allow : Decision

        /** 判定为粘贴，把输入框还原成 [restoreTo] */
        data class Rollback(val restoreTo: String) : Decision
    }

    fun judge(
        packageName: String,
        selfPackage: String,
        addedCount: Int,
        beforeText: String,
        isPassword: Boolean,
        allowed: Set<String>,
        guardPaused: Boolean,
    ): Decision {
        if (guardPaused) return Decision.Allow
        if (packageName == selfPackage) return Decision.Allow
        // 密码框内容拿不到也不该拿，还原会把家长刚输入的密码抹掉
        if (isPassword) return Decision.Allow
        if (packageName in allowed) return Decision.Allow
        if (addedCount < PASTE_MIN_CHARS) return Decision.Allow
        return Decision.Rollback(beforeText)
    }
}
