package com.lockphone.time

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaGateTest {

    @Test
    fun `没有仅播放计时的应用时不剔除任何包`() {
        val idle = MediaGate.idlePackages(emptySet(), playing = emptySet(), anyAudio = false)

        assertEquals(emptySet<String>(), idle)
    }

    @Test
    fun `在播的包保留计时，没在播的被剔除`() {
        val idle = MediaGate.idlePackages(
            candidates = setOf("com.luna.music", "com.synology.DSaudio"),
            playing = setOf("com.luna.music"),
            anyAudio = true,
        )

        assertEquals(setOf("com.synology.DSaudio"), idle)
    }

    @Test
    fun `探测可用且无人在播时全部剔除`() {
        val idle = MediaGate.idlePackages(
            candidates = setOf("com.luna.music"),
            playing = emptySet(),
            anyAudio = false,
        )

        assertEquals(setOf("com.luna.music"), idle)
    }

    @Test
    fun `逐包探测不可用时有声就都算在播`() {
        val idle = MediaGate.idlePackages(
            candidates = setOf("com.luna.music", "com.synology.DSaudio"),
            playing = null,
            anyAudio = true,
        )

        assertEquals(emptySet<String>(), idle)
    }

    @Test
    fun `逐包探测不可用且全局静音时全部剔除`() {
        val idle = MediaGate.idlePackages(
            candidates = setOf("com.luna.music"),
            playing = null,
            anyAudio = false,
        )

        assertEquals(setOf("com.luna.music"), idle)
    }
}
