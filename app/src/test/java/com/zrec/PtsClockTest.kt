package com.zrec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class PtsClockTest {

    @Test
    fun firstSampleBecomesZeroAndAdvances() {
        val clock = PtsClock()
        assertEquals(0L, clock.video(1_000_000L))
        assertEquals(33_333L, clock.video(1_033_333L))
        assertEquals(66_666L, clock.video(1_066_666L))
    }

    @Test
    fun nonIncreasingTimestampsAreBumped() {
        val clock = PtsClock()
        clock.video(1_000_000L)
        assertEquals(1L, clock.video(1_000_000L))
        assertEquals(2L, clock.video(900_000L))
    }

    @Test
    fun audioKeepsRelativeOffsetToFirstVideoFrame() {
        val clock = PtsClock()
        // Video starts at t=1.0s (shared base), audio first chunk at t=1.25s.
        assertEquals(0L, clock.video(1_000_000L))
        assertEquals(250_000L, clock.audio(1_250_000L))
        assertEquals(283_333L, clock.audio(1_283_333L))
    }

    @Test
    fun audioEarlierThanVideoIsClampedToZero() {
        val clock = PtsClock()
        assertEquals(0L, clock.video(2_000_000L))
        assertEquals(0L, clock.audio(1_000_000L))
        assertEquals(1L, clock.audio(1_500_000L))
    }

    @Test
    fun tracksAreMonotonicIndependently() {
        val clock = PtsClock()
        clock.video(1_000_000L)
        val v1 = clock.video(1_100_000L)
        val a1 = clock.audio(1_050_000L)
        val v2 = clock.video(1_200_000L)
        assertEquals(100_000L, v1)
        assertEquals(50_000L, a1)
        assertEquals(200_000L, v2)
    }

    @Test
    fun concurrentCallsStayMonotonicPerTrack() {
        val clock = PtsClock()
        val latch = CountDownLatch(2)
        val lastVideo = AtomicLong(-1)
        val lastAudio = AtomicLong(-1)
        val videoThread = Thread {
            var last = -1L
            for (i in 0 until 5_000) {
                val pts = clock.video(1_000_000L + i * 33_333L)
                assertTrue(pts > last)
                last = pts
            }
            lastVideo.set(last)
            latch.countDown()
        }
        val audioThread = Thread {
            var last = -1L
            for (i in 0 until 5_000) {
                val pts = clock.audio(1_000_000L + i * 21_333L)
                assertTrue(pts > last)
                last = pts
            }
            lastAudio.set(last)
            latch.countDown()
        }
        videoThread.start()
        audioThread.start()
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        assertTrue(lastVideo.get() > 0)
        assertTrue(lastAudio.get() > 0)
    }
}
