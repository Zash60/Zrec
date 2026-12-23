package com.zrec

/**
 * Shared monotonic PTS clock for the video and audio tracks.
 *
 * Video timestamps come from the encoder (surface timestamps, CLOCK_MONOTONIC
 * microseconds); audio timestamps are anchored to the same clock when the
 * first chunk is captured. Both tracks are normalized against ONE shared base
 * (the first video frame) so the real offset between them is preserved —
 * normalizing each track to its own zero silently discards that offset and
 * breaks lip-sync.
 *
 * Thread-safe: the video and audio drain threads call it concurrently.
 */
class PtsClock {
    private val lock = Any()
    private var baseUs = -1L
    private var lastVideoUs = -1L
    private var lastAudioUs = -1L

    /** Normalizes a raw video PTS. The first call fixes the shared base. */
    fun video(rawUs: Long): Long = normalize(rawUs, video = true)

    /** Normalizes a raw audio PTS (same clock domain as video). */
    fun audio(rawUs: Long): Long = normalize(rawUs, video = false)

    private fun normalize(rawUs: Long, video: Boolean): Long = synchronized(lock) {
        if (baseUs < 0) baseUs = rawUs
        var pts = rawUs - baseUs
        if (pts < 0) pts = 0
        val last = if (video) lastVideoUs else lastAudioUs
        if (last >= 0 && pts <= last) pts = last + 1
        if (video) lastVideoUs = pts else lastAudioUs = pts
        pts
    }
}
