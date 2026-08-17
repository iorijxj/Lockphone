package com.lockphone.audit

/**
 * 可审计事件类型。urgent = 需要立即邮件告警（管控被削弱或有人在主动突破），
 * 其余只进每日汇总。label 直接用于邮件正文。
 */
enum class AuditType(val label: String, val urgent: Boolean) {
    PIN_FAILURE("家长 PIN 输错", false),
    PIN_FAILURE_BURST("PIN 连续多次输错（疑似试密码）", true),
    USAGE_ACCESS_LOST("使用情况访问权限被关闭", true),
    USAGE_ACCESS_RESTORED("使用情况访问权限已恢复", false),
    LOCKTASK_LOST("锁定桌面掉线，已自动恢复", true),
    GUARD_EXCEPTION("守护循环连续异常", true),
    PARENT_EXIT_TIMEOUT("临时退出超时，已自动恢复锁定", true),
    SETTINGS_BLOCKED("拦截打开系统设置", false),
    // 默认输入法整包被豁免出查杀范围（杀了没法打字），police/清扫/惩罚都碰不到它。
    // 它跑到前台等于一个不受限制的联网应用在前台（千问输入法本体带 UC 内核），家长要当场知道
    EXEMPT_APP_FOREGROUND("查杀豁免应用（默认输入法）跑到前台", true),
    // 输入法准入清单被系统整体拒绝 = 全部第三方输入法恢复自由，键盘内小游戏/浏览器一起放开
    INPUT_METHOD_POLICY_FAILED("输入法限制未生效（清单被系统拒绝）", true),
    SCHEDULE_BLOCKED("时段外启动被拦截", false),
    // 只记包名，绝不记被粘贴的内容——服务能看到孩子输入的一切，内容一旦进审计就会进邮件
    PASTE_BLOCKED("拦截粘贴", false),
    // 无障碍掉线 = 粘贴管控三层全线失效，且孩子必须进过系统设置才能关掉它
    ACCESSIBILITY_LOST("粘贴管控无障碍服务被关闭", true),
    // 闹钟响铃走 STREAM_ALARM，既不计时也不受时段管控、音量还压不住，是绕开配额听内容的通道。
    // 真闹钟一两分钟内必被人关掉，持续这么久只可能是拿音频当铃声在听，家长要当场知道
    ALARM_ABUSE("闹钟持续响铃异常（疑似当播放器用）", true),
    QUOTA_EXCEEDED("应用限额用完已锁定", false),
    CURFEW_SWEEP("锁定期清扫", false),
    POLICE_KILL("强杀越界应用", false),
    BOOT("设备开机", false),
    PARENT_EXIT("家长临时退出锁定", false),
    ;

    companion object {
        fun fromName(name: String): AuditType? = entries.firstOrNull { it.name == name }
    }
}

data class AuditEvent(
    val timestampMillis: Long,
    val type: AuditType,
    /** 附加信息（应用名、剩余分钟等），可为空 */
    val detail: String = "",
) {
    /** 持久化行格式：ts|TYPE|detail（detail 内的 | 与换行已在写入前清理） */
    fun encode(): String = "$timestampMillis|${type.name}|$detail"

    companion object {
        fun decode(line: String): AuditEvent? {
            val parts = line.split("|", limit = 3)
            if (parts.size < 3) return null
            val ts = parts[0].toLongOrNull() ?: return null
            val type = AuditType.fromName(parts[1]) ?: return null
            return AuditEvent(ts, type, parts[2])
        }
    }
}
