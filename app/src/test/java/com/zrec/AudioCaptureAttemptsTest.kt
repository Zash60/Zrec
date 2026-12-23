package com.zrec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioCaptureAttemptsTest {

    @Test
    fun preferredSettingsComeFirst() {
        val settings = ZrecSettings(
            audioChannels = AudioChannels.MONO,
            audioSampleRate = AudioSampleRate.RATE_44,
        )
        val attempts = AudioCaptureAttempts.build(settings)
        val first = attempts.first()
        assertEquals(44_100, first.sampleRate)
        assertEquals(AudioCaptureAttempts.CHANNEL_MASK_MONO, first.channelMask)
        assertEquals(
            listOf(
                AudioCaptureAttempts.USAGE_MEDIA,
                AudioCaptureAttempts.USAGE_GAME,
                AudioCaptureAttempts.USAGE_UNKNOWN,
            ),
            first.usages,
        )
    }

    @Test
    fun includesAllRateAndMaskCombinations() {
        val attempts = AudioCaptureAttempts.build(
            ZrecSettings(audioChannels = AudioChannels.STEREO, audioSampleRate = AudioSampleRate.RATE_48),
        )
        val combos = attempts.map { it.sampleRate to it.channelMask }.toSet()
        assertTrue(combos.contains(48_000 to AudioCaptureAttempts.CHANNEL_MASK_STEREO))
        assertTrue(combos.contains(48_000 to AudioCaptureAttempts.CHANNEL_MASK_MONO))
        assertTrue(combos.contains(44_100 to AudioCaptureAttempts.CHANNEL_MASK_STEREO))
        assertTrue(combos.contains(44_100 to AudioCaptureAttempts.CHANNEL_MASK_MONO))
        assertEquals(4, combos.size)
    }

    @Test
    fun reducedUsageFallbacksAreLast() {
        val attempts = AudioCaptureAttempts.build(ZrecSettings())
        val lastThree = attempts.takeLast(3)
        assertEquals(listOf(AudioCaptureAttempts.USAGE_MEDIA), lastThree[0].usages)
        assertEquals(
            listOf(AudioCaptureAttempts.USAGE_MEDIA, AudioCaptureAttempts.USAGE_GAME),
            lastThree[1].usages,
        )
        assertEquals(listOf(AudioCaptureAttempts.USAGE_MEDIA), lastThree[2].usages)
        // Every attempt only uses playback usages (1..3), never the microphone.
        assertTrue(attempts.all { a -> a.usages.isNotEmpty() && a.usages.all { it in 1..3 } })
        assertFalse(attempts.any { it.label.isBlank() })
    }
}
