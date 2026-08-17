package com.lockphone.data

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.lockphone.mail.MailConfig
import com.lockphone.security.PinHasher
import com.lockphone.time.TimeWindow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

// 损坏时用空配置重建而不是每 tick 抛异常：原行为是守护循环反复抛 CorruptionException、
// 通知栏仍显示「运行中」，是最坏的失败模式（外表正常、实际全线瘫痪）。
// 空配置带来的 fail-open（没有 PIN → 进向导 → 孩子自设 PIN 当家长）由 MainActivity 用
// Device Owner 状态挡住：DO 存在就说明早已配置过，绝不进向导。
private val Context.dataStore by preferencesDataStore(
    name = "lockphone_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

private const val MAX_PIN_FAILURES = 100

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
fun String.hexToBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun encodeIntMap(m: Map<String, Int>): String =
    m.entries.joinToString("\n") { "${it.key}=${it.value}" }

private fun decodeIntMap(s: String?): Map<String, Int> =
    s?.split("\n")
        ?.filter { it.isNotBlank() }
        ?.mapNotNull { line ->
            val i = line.lastIndexOf('=')
            if (i <= 0) return@mapNotNull null
            val v = line.substring(i + 1).toIntOrNull() ?: return@mapNotNull null
            line.substring(0, i) to v
        }
        ?.toMap()
        ?: emptyMap()

private fun encodeWindows(list: List<TimeWindow>): String =
    list.joinToString(",") { "${it.startMinute}-${it.endMinute}" }

// pkg → 时段串（如 "com.a=510-1350,600-700"），按首个 '=' 切分（包名不含 '='）
private fun encodeWindowsMap(m: Map<String, List<TimeWindow>>): String =
    m.entries.joinToString("\n") { "${it.key}=${encodeWindows(it.value)}" }

private fun decodeWindowsMap(s: String?): Map<String, List<TimeWindow>> =
    s?.split("\n")
        ?.filter { it.isNotBlank() }
        ?.mapNotNull { line ->
            val i = line.indexOf('=')
            if (i <= 0) return@mapNotNull null
            val windows = decodeWindows(line.substring(i + 1))
            if (windows.isEmpty()) return@mapNotNull null
            line.substring(0, i) to windows
        }
        ?.toMap()
        ?: emptyMap()

private fun decodeWindows(s: String?): List<TimeWindow> =
    s?.split(",")
        ?.filter { it.isNotBlank() }
        ?.mapNotNull { entry ->
            val p = entry.split("-")
            if (p.size != 2) return@mapNotNull null
            val start = p[0].toIntOrNull() ?: return@mapNotNull null
            val end = p[1].toIntOrNull() ?: return@mapNotNull null
            TimeWindow(start.coerceIn(0, 1439), end.coerceIn(0, 1439))
        }
        ?: emptyList()

/** 计时状态快照，供前台服务一次读齐 */
data class UsageSnapshot(
    val date: String,
    val used: Map<String, Int>,
    val bonus: Map<String, Int>,
    val suspended: Set<String>,
    val quota: Map<String, Int>,
    val whitelist: Set<String>,
    /** 家长临时退出锁定期间置 true，持续策略（police）暂停，避免误杀家长在用的应用 */
    val guardPaused: Boolean,
    /** guardPaused 置 true 的时刻，守护据此超时自动回收；0 = 未暂停 */
    val guardPausedAt: Long,
    /** 每应用工作日可用时段；无条目 = 全天可用 */
    val weekdayWindows: Map<String, List<TimeWindow>>,
    /** 每应用周末（周六日）可用时段；无条目 = 全天可用 */
    val weekendWindows: Map<String, List<TimeWindow>>,
    /** 因时段外被挂起的应用（时段恢复按此解挂） */
    val windowSuspended: Set<String>,
    /** 因使用情况访问权限被关而惩罚性挂起的应用（权限恢复按此解挂） */
    val punishSuspended: Set<String>,
    /** 只在真的出声时才计时的应用（音乐类：挑歌、暂停不该扣配额） */
    val mediaOnly: Set<String>,
)

/**
 * 允许使用麦克风的应用（家长 2026-08-17 拍板）：英语听力要跟读、微信要发语音、
 * 相机录像少了麦克风就是无声视频、紧急求助涉及安全场景。
 *
 * 与应用白名单**独立**：一个应用可以被允许使用，但不允许录音（抖音、豆包、千问都属这类）。
 * 首次运行时 key 还不存在，直接落到这份默认值，不需要迁移代码。
 */
val DEFAULT_MIC_ALLOWED = setOf(
    "cn.com.langeasy.EasyListen",
    "com.tencent.mm",
    "com.android.camera",
    "com.vivo.sos",
)

/**
 * 允许粘贴的应用。默认空集 = 所有应用都禁止粘贴，家长按需勾选放行。
 * 只有一份名单且管的是「目的地」——两份名单（来源/目的地）家长要维护两次且语义容易搞混。
 */
val DEFAULT_PASTE_ALLOWED = emptySet<String>()

const val DEFAULT_MAIL_RECIPIENT = "iorijxj@163.com"
const val DEFAULT_DAILY_HOUR = 21

const val DEFAULT_KILL_INTERVAL_SEC = 30
const val MIN_KILL_INTERVAL_SEC = 10
const val MAX_KILL_INTERVAL_SEC = 300

/** 可用时段配置快照，供前台服务一次读齐 */
data class CurfewSnapshot(
    val enabled: Boolean,
    val windows: List<TimeWindow>,
    val tempUnlockUntil: Long,
    val killIntervalSec: Int,
    /** 锁定期被挂起的第三方包（跨重启保留，时段结束按此解挂） */
    val suspendedByCurfew: Set<String>,
)

class SettingsRepository(private val context: Context) {
    private object Keys {
        val PIN_SALT = stringPreferencesKey("pin_salt")
        val PIN_HASH = stringPreferencesKey("pin_hash")
        val WHITELIST = stringSetPreferencesKey("whitelist")
        val COOLDOWN_UNTIL = longPreferencesKey("cooldown_until")
        val PIN_LOCK_STRIKES = intPreferencesKey("pin_lock_strikes")
        val PIN_PENDING_FAILURES = intPreferencesKey("pin_pending_failures")
        val ORIENTATION_LOCKED = booleanPreferencesKey("orientation_locked")
        val VOLUME_LOCKED = booleanPreferencesKey("volume_locked")
        val PIN_FAILURES = stringPreferencesKey("pin_failures")
        val APP_QUOTA = stringPreferencesKey("app_quota")
        val USAGE_DATE = stringPreferencesKey("usage_date")
        val USAGE_USED = stringPreferencesKey("usage_used")
        val BONUS_TODAY = stringPreferencesKey("bonus_today")
        val QUOTA_SUSPENDED = stringSetPreferencesKey("quota_suspended")
        val CURFEW_ENABLED = booleanPreferencesKey("curfew_enabled")
        val CURFEW_WINDOWS = stringPreferencesKey("curfew_windows")
        val CURFEW_TEMP_UNLOCK_UNTIL = longPreferencesKey("curfew_temp_unlock_until")
        val CURFEW_ACTIVE = booleanPreferencesKey("curfew_active")
        val CURFEW_KILL_INTERVAL_SEC = intPreferencesKey("curfew_kill_interval_sec")
        val CURFEW_SUSPENDED = stringSetPreferencesKey("curfew_suspended")
        val GUARD_PAUSED = booleanPreferencesKey("guard_paused")
        val GUARD_PAUSED_AT = longPreferencesKey("guard_paused_at")
        val APP_WINDOWS_WEEKDAY = stringPreferencesKey("app_windows_weekday")
        val APP_WINDOWS_WEEKEND = stringPreferencesKey("app_windows_weekend")
        val WINDOW_SUSPENDED = stringSetPreferencesKey("window_suspended")
        val PUNISH_SUSPENDED = stringSetPreferencesKey("punish_suspended")
        val MEDIA_ONLY_PKGS = stringSetPreferencesKey("media_only_pkgs")
        val MIC_ALLOWED = stringSetPreferencesKey("mic_allowed")
        val PASTE_ALLOWED = stringSetPreferencesKey("paste_allowed")
        val MAIL_ENABLED = booleanPreferencesKey("mail_enabled")
        val MAIL_SENDER = stringPreferencesKey("mail_sender")
        val MAIL_AUTH_CODE = stringPreferencesKey("mail_auth_code")
        val MAIL_RECIPIENT = stringPreferencesKey("mail_recipient")
        val MAIL_DAILY_HOUR = intPreferencesKey("mail_daily_hour")
    }

    val whitelist: Flow<Set<String>> =
        context.dataStore.data.map { it[Keys.WHITELIST] ?: emptySet() }

    suspend fun setWhitelist(packages: Set<String>) {
        context.dataStore.edit { it[Keys.WHITELIST] = packages }
    }

    val orientationLocked: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.ORIENTATION_LOCKED] ?: true }

    suspend fun setOrientationLocked(locked: Boolean) {
        context.dataStore.edit { it[Keys.ORIENTATION_LOCKED] = locked }
    }

    val volumeLocked: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.VOLUME_LOCKED] ?: true }.distinctUntilChanged()

    suspend fun setVolumeLocked(locked: Boolean) {
        context.dataStore.edit { it[Keys.VOLUME_LOCKED] = locked }
    }

    suspend fun isPinSet(): Boolean =
        context.dataStore.data.first().contains(Keys.PIN_HASH)

    suspend fun setPin(pin: String) {
        val salt = PinHasher.newSalt()
        context.dataStore.edit {
            it[Keys.PIN_SALT] = salt.toHex()
            it[Keys.PIN_HASH] = PinHasher.hash(pin, salt)
        }
    }

    suspend fun verifyPin(pin: String): Boolean {
        val prefs = context.dataStore.data.first()
        val salt = prefs[Keys.PIN_SALT]?.hexToBytes() ?: return false
        val hash = prefs[Keys.PIN_HASH] ?: return false
        return PinHasher.verify(pin, salt, hash)
    }

    suspend fun getCooldownUntil(): Long =
        context.dataStore.data.first()[Keys.COOLDOWN_UNTIL] ?: 0L

    /** PIN 退避档位（已触发过几轮锁定），跨 Activity 重建与重启存活 */
    suspend fun getPinLockStrikes(): Int =
        context.dataStore.data.first()[Keys.PIN_LOCK_STRIKES] ?: 0

    /** 本轮已错次数（未到锁定阈值的中间态），丢了就能靠 Activity 重建无限「4 连猜」 */
    suspend fun getPinPendingFailures(): Int =
        context.dataStore.data.first()[Keys.PIN_PENDING_FAILURES] ?: 0

    suspend fun setPinLockState(cooldownUntil: Long, strikes: Int, pendingFailures: Int) {
        context.dataStore.edit {
            it[Keys.COOLDOWN_UNTIL] = cooldownUntil
            it[Keys.PIN_LOCK_STRIKES] = strikes
            it[Keys.PIN_PENDING_FAILURES] = pendingFailures
        }
    }

    val pinFailures: Flow<List<Long>> =
        context.dataStore.data.map { prefs ->
            prefs[Keys.PIN_FAILURES]
                ?.split("\n")
                ?.filter { it.isNotBlank() }
                ?.mapNotNull { it.toLongOrNull() }
                ?: emptyList()
        }

    suspend fun recordPinFailure(timestamp: Long) {
        context.dataStore.edit { prefs ->
            val existing = prefs[Keys.PIN_FAILURES]
                ?.split("\n")
                ?.filter { it.isNotBlank() }
                ?: emptyList()
            val updated = (existing + timestamp.toString()).takeLast(MAX_PIN_FAILURES)
            prefs[Keys.PIN_FAILURES] = updated.joinToString("\n")
        }
    }

    // 每应用日配额（分钟）：有条目=限时，无条目=不限时
    val appQuota: Flow<Map<String, Int>> =
        context.dataStore.data.map { decodeIntMap(it[Keys.APP_QUOTA]) }

    suspend fun setAppQuota(pkg: String, minutes: Int?) {
        context.dataStore.edit { prefs ->
            val map = decodeIntMap(prefs[Keys.APP_QUOTA]).toMutableMap()
            if (minutes == null) map.remove(pkg) else map[pkg] = minutes
            prefs[Keys.APP_QUOTA] = encodeIntMap(map)
        }
    }

    // 今日各应用已用秒数
    val usageUsed: Flow<Map<String, Int>> =
        context.dataStore.data.map { decodeIntMap(it[Keys.USAGE_USED]) }

    // 因配额被挂起的应用（供桌面置灰、跨天/加时解挂）
    val quotaSuspended: Flow<Set<String>> =
        context.dataStore.data.map { it[Keys.QUOTA_SUSPENDED] ?: emptySet() }

    /** 允许录音的应用，供家长界面观察编辑 */
    val micAllowed: Flow<Set<String>> =
        context.dataStore.data.map { it[Keys.MIC_ALLOWED] ?: DEFAULT_MIC_ALLOWED }

    suspend fun micAllowedNow(): Set<String> =
        context.dataStore.data.first()[Keys.MIC_ALLOWED] ?: DEFAULT_MIC_ALLOWED

    suspend fun setMicAllowed(packages: Set<String>) {
        context.dataStore.edit { it[Keys.MIC_ALLOWED] = packages }
    }

    /** 允许粘贴的应用，供家长界面观察编辑 */
    val pasteAllowed: Flow<Set<String>> =
        context.dataStore.data.map { it[Keys.PASTE_ALLOWED] ?: DEFAULT_PASTE_ALLOWED }

    suspend fun pasteAllowedNow(): Set<String> =
        context.dataStore.data.first()[Keys.PASTE_ALLOWED] ?: DEFAULT_PASTE_ALLOWED

    suspend fun setPasteAllowed(packages: Set<String>) {
        context.dataStore.edit { it[Keys.PASTE_ALLOWED] = packages }
    }

    /**
     * 家长是否已临时退出锁定。仓库里原本只有 [UsageSnapshot.guardPaused] 这一个 suspend 读法，
     * 无障碍服务的事件回调在主线程、不能每次事件去 suspend 读，故这里补一个 Flow 供其缓存。
     */
    val guardPaused: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.GUARD_PAUSED] ?: false }

    suspend fun usageSnapshot(): UsageSnapshot {
        val prefs = context.dataStore.data.first()
        return UsageSnapshot(
            date = prefs[Keys.USAGE_DATE] ?: "",
            used = decodeIntMap(prefs[Keys.USAGE_USED]),
            bonus = decodeIntMap(prefs[Keys.BONUS_TODAY]),
            suspended = prefs[Keys.QUOTA_SUSPENDED] ?: emptySet(),
            quota = decodeIntMap(prefs[Keys.APP_QUOTA]),
            whitelist = prefs[Keys.WHITELIST] ?: emptySet(),
            guardPaused = prefs[Keys.GUARD_PAUSED] ?: false,
            guardPausedAt = prefs[Keys.GUARD_PAUSED_AT] ?: 0L,
            weekdayWindows = decodeWindowsMap(prefs[Keys.APP_WINDOWS_WEEKDAY]),
            weekendWindows = decodeWindowsMap(prefs[Keys.APP_WINDOWS_WEEKEND]),
            windowSuspended = prefs[Keys.WINDOW_SUSPENDED] ?: emptySet(),
            punishSuspended = prefs[Keys.PUNISH_SUSPENDED] ?: emptySet(),
            mediaOnly = prefs[Keys.MEDIA_ONLY_PKGS] ?: emptySet(),
        )
    }

    // 每应用可用时段（工作日/周末两组），供 UI 观察编辑
    val appWindowsWeekday: Flow<Map<String, List<TimeWindow>>> =
        context.dataStore.data.map { decodeWindowsMap(it[Keys.APP_WINDOWS_WEEKDAY]) }

    val appWindowsWeekend: Flow<Map<String, List<TimeWindow>>> =
        context.dataStore.data.map { decodeWindowsMap(it[Keys.APP_WINDOWS_WEEKEND]) }

    /** 设置某应用某组（工作日/周末）的可用时段；空列表 = 删除条目（全天可用） */
    suspend fun setAppWindows(pkg: String, weekend: Boolean, windows: List<TimeWindow>) {
        val key = if (weekend) Keys.APP_WINDOWS_WEEKEND else Keys.APP_WINDOWS_WEEKDAY
        context.dataStore.edit { prefs ->
            val map = decodeWindowsMap(prefs[key]).toMutableMap()
            if (windows.isEmpty()) map.remove(pkg) else map[pkg] = windows
            prefs[key] = encodeWindowsMap(map)
        }
    }

    suspend fun setWindowSuspended(pkgs: Set<String>) {
        context.dataStore.edit { it[Keys.WINDOW_SUSPENDED] = pkgs }
    }

    /** 清除某应用的时段挂起标记（改时段/取消白名单时用，避免永久挂死） */
    suspend fun clearWindowSuspended(pkg: String) {
        context.dataStore.edit {
            it[Keys.WINDOW_SUSPENDED] = (it[Keys.WINDOW_SUSPENDED] ?: emptySet()) - pkg
        }
    }

    val windowSuspended: Flow<Set<String>> =
        context.dataStore.data.map { it[Keys.WINDOW_SUSPENDED] ?: emptySet() }

    suspend fun setPunishSuspended(pkgs: Set<String>) {
        context.dataStore.edit { it[Keys.PUNISH_SUSPENDED] = pkgs }
    }

    val punishSuspended: Flow<Set<String>> =
        context.dataStore.data.map { it[Keys.PUNISH_SUSPENDED] ?: emptySet() }

    // 邮件预警配置（授权码由家长在设置页填写，绝不硬编码）
    val mailConfig: Flow<MailConfig> = context.dataStore.data.map { it.toMailConfig() }

    suspend fun mailConfigNow(): MailConfig = context.dataStore.data.first().toMailConfig()

    private fun Preferences.toMailConfig() = MailConfig(
        enabled = this[Keys.MAIL_ENABLED] ?: false,
        senderEmail = this[Keys.MAIL_SENDER] ?: "",
        authCode = this[Keys.MAIL_AUTH_CODE] ?: "",
        recipient = this[Keys.MAIL_RECIPIENT] ?: DEFAULT_MAIL_RECIPIENT,
        dailyHour = (this[Keys.MAIL_DAILY_HOUR] ?: DEFAULT_DAILY_HOUR).coerceIn(0, 23),
    )

    suspend fun setMailConfig(config: MailConfig) {
        context.dataStore.edit {
            it[Keys.MAIL_ENABLED] = config.enabled
            it[Keys.MAIL_SENDER] = config.senderEmail.trim()
            it[Keys.MAIL_AUTH_CODE] = config.authCode.trim()
            it[Keys.MAIL_RECIPIENT] = config.recipient.trim()
            it[Keys.MAIL_DAILY_HOUR] = config.dailyHour.coerceIn(0, 23)
        }
    }

    /**
     * `guardPausedAt` 记的是 `SystemClock.elapsedRealtime()` 而不是墙钟：超时回收是个
     * 「过了多久」的判断，用墙钟的话时钟一回拨就永久不到期，临时退出变成无限期失效。
     * 只在同一次开机内有意义即可——fresh boot 会无条件把 `guardPaused` 复位。
     */
    suspend fun setGuardPaused(paused: Boolean) {
        context.dataStore.edit {
            it[Keys.GUARD_PAUSED] = paused
            it[Keys.GUARD_PAUSED_AT] = if (paused) android.os.SystemClock.elapsedRealtime() else 0L
        }
    }

    /** 前台服务 tick 后一次性落盘计时状态 */
    suspend fun applyUsage(
        date: String,
        used: Map<String, Int>,
        bonus: Map<String, Int>,
        suspended: Set<String>,
    ) {
        context.dataStore.edit { prefs ->
            prefs[Keys.USAGE_DATE] = date
            prefs[Keys.USAGE_USED] = encodeIntMap(used)
            prefs[Keys.BONUS_TODAY] = encodeIntMap(bonus)
            prefs[Keys.QUOTA_SUSPENDED] = suspended
        }
    }

    /** 清除某应用的配额挂起标记（改配额/取消白名单时用，避免永久挂死） */
    suspend fun clearQuotaSuspended(pkg: String) {
        context.dataStore.edit {
            it[Keys.QUOTA_SUSPENDED] = (it[Keys.QUOTA_SUSPENDED] ?: emptySet()) - pkg
        }
    }

    /** 家长加时：追加今日 bonus 秒数，并解除因配额产生的挂起标记 */
    suspend fun addBonus(pkg: String, seconds: Int) {
        context.dataStore.edit { prefs ->
            val bonus = decodeIntMap(prefs[Keys.BONUS_TODAY]).toMutableMap()
            bonus[pkg] = (bonus[pkg] ?: 0) + seconds
            prefs[Keys.BONUS_TODAY] = encodeIntMap(bonus)
            prefs[Keys.QUOTA_SUSPENDED] = (prefs[Keys.QUOTA_SUSPENDED] ?: emptySet()) - pkg
        }
    }

    val curfewEnabled: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.CURFEW_ENABLED] ?: false }

    suspend fun setCurfewEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.CURFEW_ENABLED] = enabled }
    }

    val curfewWindows: Flow<List<TimeWindow>> =
        context.dataStore.data.map { decodeWindows(it[Keys.CURFEW_WINDOWS]) }

    // 时段增/改/删都在单个 edit 事务内读改写，避免 UI 用过期列表快照互相覆盖
    suspend fun addCurfewWindow(window: TimeWindow) {
        context.dataStore.edit { prefs ->
            prefs[Keys.CURFEW_WINDOWS] = encodeWindows(decodeWindows(prefs[Keys.CURFEW_WINDOWS]) + window)
        }
    }

    suspend fun updateCurfewWindow(index: Int, window: TimeWindow) {
        context.dataStore.edit { prefs ->
            val list = decodeWindows(prefs[Keys.CURFEW_WINDOWS])
            if (index !in list.indices) return@edit
            prefs[Keys.CURFEW_WINDOWS] =
                encodeWindows(list.mapIndexed { i, w -> if (i == index) window else w })
        }
    }

    suspend fun removeCurfewWindow(index: Int) {
        context.dataStore.edit { prefs ->
            val list = decodeWindows(prefs[Keys.CURFEW_WINDOWS])
            prefs[Keys.CURFEW_WINDOWS] = encodeWindows(list.filterIndexed { i, _ -> i != index })
        }
    }

    // 当前是否处于非授权时段（由 TimeGuardService 每 tick 计算写回，UI 只读观察）
    val curfewActive: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.CURFEW_ACTIVE] ?: false }.distinctUntilChanged()

    suspend fun setCurfewActive(active: Boolean) {
        context.dataStore.edit { it[Keys.CURFEW_ACTIVE] = active }
    }

    /** 家长临时解锁截止时间戳（绝对时间，跨重启生效） */
    suspend fun setTempUnlockUntil(untilMillis: Long) {
        context.dataStore.edit { it[Keys.CURFEW_TEMP_UNLOCK_UNTIL] = untilMillis }
    }

    // 非授权时段内的后台清扫间隔（秒），家长可配
    val curfewKillIntervalSec: Flow<Int> =
        context.dataStore.data.map { it[Keys.CURFEW_KILL_INTERVAL_SEC] ?: DEFAULT_KILL_INTERVAL_SEC }

    suspend fun setCurfewKillIntervalSec(seconds: Int) {
        context.dataStore.edit {
            it[Keys.CURFEW_KILL_INTERVAL_SEC] =
                seconds.coerceIn(MIN_KILL_INTERVAL_SEC, MAX_KILL_INTERVAL_SEC)
        }
    }

    suspend fun curfewSnapshot(): CurfewSnapshot {
        val prefs = context.dataStore.data.first()
        return CurfewSnapshot(
            enabled = prefs[Keys.CURFEW_ENABLED] ?: false,
            windows = decodeWindows(prefs[Keys.CURFEW_WINDOWS]),
            tempUnlockUntil = prefs[Keys.CURFEW_TEMP_UNLOCK_UNTIL] ?: 0L,
            killIntervalSec = prefs[Keys.CURFEW_KILL_INTERVAL_SEC] ?: DEFAULT_KILL_INTERVAL_SEC,
            suspendedByCurfew = prefs[Keys.CURFEW_SUSPENDED] ?: emptySet(),
        )
    }

    // 锁定期被挂起的包（供解除 Device Owner 前兜底解挂）
    val curfewSuspended: Flow<Set<String>> =
        context.dataStore.data.map { it[Keys.CURFEW_SUSPENDED] ?: emptySet() }

    suspend fun setCurfewSuspended(pkgs: Set<String>) {
        context.dataStore.edit { it[Keys.CURFEW_SUSPENDED] = pkgs }
    }
}
