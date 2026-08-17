package com.lockphone.time

import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import java.lang.reflect.Method

/**
 * 逐包判定「此刻真的在出声」。
 *
 * [AudioManager.isMusicActive] 只有全局一个布尔值，答不了「是哪个应用在放」——暂停音乐后再看
 * 视频，音乐应用照样被算成在播。播放配置里带着发声进程的 uid，但 `getClientUid` 是 @SystemApi，
 * 公开 SDK 取不到，只能反射；这台 ROM 上 `getPackageImportance` 同样走反射且工作正常。
 *
 * 反射一旦在别的机型上失效，[playingPackages] 返回 null 而不是空集：空集会被上层当成「谁都没在
 * 放」从而整类应用免费听，null 才能让 [MediaGate] 切到全局回退口径。
 */
class MediaPlaybackProbe(
    private val audio: AudioManager,
    private val pm: PackageManager,
) {
    private val clientUid: Method? by lazy(LazyThreadSafetyMode.NONE) {
        runCatching { AudioPlaybackConfiguration::class.java.getMethod("getClientUid") }.getOrNull()
    }

    /** 正在输出媒体音频的包；null = 本机拿不到逐包信息 */
    fun playingPackages(): Set<String>? {
        val getter = clientUid ?: return null
        val configs = runCatching { audio.activePlaybackConfigurations }.getOrNull() ?: return null
        val media = configs.filter { it.audioAttributes.usage in MEDIA_USAGES }
        // 真的没人在放媒体音频——这是唯一能确定「全都空闲」的情形
        if (media.isEmpty()) return emptySet()
        val playing = mutableSetOf<String>()
        for (config in media) {
            val uid = runCatching { getter.invoke(config) as Int }.getOrNull() ?: return null
            // 没有 MODIFY_AUDIO_ROUTING（signature 权限，DO 也拿不到）时，拿到的是匿名副本、
            // uid 被抹成 -1，这里解析不出归属。实测这台 vivo 就是如此：必须回退成 null，
            // 否则「有人在放但认不出是谁」会被当成「谁都没在放」，音乐类应用放整天一秒不计
            playing += pm.getPackagesForUid(uid) ?: return null
        }
        return playing
    }

    /**
     * 是否有闹钟音频**真的在出声**；null = 拿不到播放状态，判不了。
     *
     * 这条不受 uid 匿名化影响（不需要知道是谁在放，只问有没有 `USAGE_ALARM` 在响），所以比
     * [playingPackages] 可靠。但必须看播放状态：`activePlaybackConfigurations` 会把 idle 的
     * 播放器一起交出来（真机 `dumpsys audio` 里 DS audio 就有三个 `state:idle` 的 MediaPlayer），
     * 只按 usage 过滤会把「装过闹钟播放器」当成「正在响铃」。
     */
    fun alarmPlaying(): Boolean? {
        val getter = playerState ?: return null
        val configs = runCatching { audio.activePlaybackConfigurations }.getOrNull() ?: return null
        val alarms = configs.filter { it.audioAttributes.usage == AudioAttributes.USAGE_ALARM }
        if (alarms.isEmpty()) return false
        var known = false
        for (config in alarms) {
            val state = runCatching { getter.invoke(config) as Int }.getOrNull() ?: continue
            known = true
            if (state == PLAYER_STATE_STARTED) return true
        }
        return if (known) false else null
    }

    private val playerState: Method? by lazy(LazyThreadSafetyMode.NONE) {
        runCatching { AudioPlaybackConfiguration::class.java.getMethod("getPlayerState") }.getOrNull()
    }

    private companion object {
        /** `AudioPlaybackConfiguration.PLAYER_STATE_STARTED`，@hide 常量只能写死 */
        const val PLAYER_STATE_STARTED = 2

        /** 只认内容类音频：通知音、按键音、导航播报不算「在听」 */
        val MEDIA_USAGES = setOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_UNKNOWN,
            AudioAttributes.USAGE_GAME,
        )
    }
}
