package com.lockphone.paste

import org.junit.Assert.assertEquals
import org.junit.Test

private const val SELF = "com.lockphone"
private const val TARGET = "com.tencent.mm"

class PasteDetectorTest {

    private fun judge(
        pkg: String = TARGET,
        addedCount: Int = PasteDetector.PASTE_MIN_CHARS,
        beforeText: String = "已有内容",
        isPassword: Boolean = false,
        allowed: Set<String> = emptySet(),
        guardPaused: Boolean = false,
    ) = PasteDetector.judge(pkg, SELF, addedCount, beforeText, isPassword, allowed, guardPaused)

    @Test
    fun `一次新增达到阈值判定为粘贴并还原`() {
        assertEquals(PasteDetector.Decision.Rollback("已有内容"), judge())
    }

    @Test
    fun `一次新增差一个字符不算粘贴`() {
        assertEquals(
            PasteDetector.Decision.Allow,
            judge(addedCount = PasteDetector.PASTE_MIN_CHARS - 1),
        )
    }

    @Test
    fun `手打单字符放行`() {
        assertEquals(PasteDetector.Decision.Allow, judge(addedCount = 1))
    }

    @Test
    fun `空输入框粘贴还原成空串`() {
        assertEquals(PasteDetector.Decision.Rollback(""), judge(beforeText = ""))
    }

    @Test
    fun `密码框一律放行`() {
        assertEquals(PasteDetector.Decision.Allow, judge(isPassword = true))
    }

    @Test
    fun `放行名单内的应用不拦`() {
        assertEquals(PasteDetector.Decision.Allow, judge(allowed = setOf(TARGET)))
    }

    @Test
    fun `家长临时退出期间整体停用`() {
        assertEquals(PasteDetector.Decision.Allow, judge(guardPaused = true))
    }

    @Test
    fun `本应用自己的输入框不拦`() {
        assertEquals(PasteDetector.Decision.Allow, judge(pkg = SELF))
    }
}
