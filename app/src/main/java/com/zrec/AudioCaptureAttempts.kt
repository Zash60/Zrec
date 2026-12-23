package com.zrec

import android.media.AudioFormat

/** One playback-capture configuration to try. Usages are indexed 1..3. */
data class AudioCaptureAttempt(
    val sampleRate: Int,
    val channelMask: Int,
    val usages: List<Int>,
    val label: String,
)

/**
 * Builds the playback-capture attempts in order: the Settings preference
 * first, then alternative combinations, always starting from the broad usage
 * set (media+game+unknown) and, finally, reduced subsets. No combination uses
 * the microphone.
 */
object AudioCaptureAttempts {

    const val USAGE_MEDIA = 1
    const val USAGE_GAME = 2
    const val USAGE_UNKNOWN = 3

    /** Channel masks from [AudioFormat] (values are compile-time constants). */
    const val CHANNEL_MASK_STEREO = AudioFormat.CHANNEL_IN_STEREO
    const val CHANNEL_MASK_MONO = AudioFormat.CHANNEL_IN_MONO

    fun build(settings: ZrecSettings): List<AudioCaptureAttempt> {
        fun rateLabel(rate: Int) = if (rate == 44_100) "44.1k" else "${rate / 1000}k"
        fun channelLabel(mask: Int) =
            if (mask == CHANNEL_MASK_STEREO) "stereo" else "mono"

        val preferredRate = settings.audioSampleRate.hz
        val rates = listOf(preferredRate) + listOf(48_000, 44_100).filter { it != preferredRate }
        val preferredMask = if (settings.audioChannels == AudioChannels.MONO) {
            CHANNEL_MASK_MONO
        } else {
            CHANNEL_MASK_STEREO
        }
        val otherMask = if (preferredMask == CHANNEL_MASK_STEREO) CHANNEL_MASK_MONO else CHANNEL_MASK_STEREO
        val masks = listOf(preferredMask, otherMask)
        val attempts = mutableListOf<AudioCaptureAttempt>()
        for (rate in rates) {
            for (mask in masks) {
                attempts += AudioCaptureAttempt(
                    rate,
                    mask,
                    listOf(USAGE_MEDIA, USAGE_GAME, USAGE_UNKNOWN),
                    "media+game+unknown ${channelLabel(mask)} ${rateLabel(rate)}",
                )
            }
        }
        // Reduced usage only for the preferred combination (extra compatibility).
        attempts += AudioCaptureAttempt(
            preferredRate, preferredMask, listOf(USAGE_MEDIA),
            "media ${channelLabel(preferredMask)} ${rateLabel(preferredRate)}",
        )
        attempts += AudioCaptureAttempt(
            preferredRate, preferredMask, listOf(USAGE_MEDIA, USAGE_GAME),
            "media+game ${channelLabel(preferredMask)} ${rateLabel(preferredRate)}",
        )
        attempts += AudioCaptureAttempt(
            preferredRate, otherMask, listOf(USAGE_MEDIA),
            "media ${channelLabel(otherMask)} ${rateLabel(preferredRate)}",
        )
        return attempts
    }
}
