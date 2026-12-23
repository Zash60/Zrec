package com.zrec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EncoderTargetsTest {

    @Test
    fun evenRoundsUpAndHasMinimumOfTwo() {
        assertEquals(2, EncoderTargets.even(0))
        assertEquals(2, EncoderTargets.even(1))
        assertEquals(2, EncoderTargets.even(2))
        assertEquals(4, EncoderTargets.even(3))
        assertEquals(108, EncoderTargets.even(107))
        assertEquals(108, EncoderTargets.even(108))
    }

    @Test
    fun autoOrientationReturnsScreenAsIs() {
        val settings = ZrecSettings()
        assertEquals(1080 to 1920, EncoderTargets.outputAxes(settings, 1080, 1920))
        assertEquals(1920 to 1080, EncoderTargets.outputAxes(settings, 1920, 1080))
    }

    @Test
    fun forcedOrientationUsesPresetForAxis() {
        val portrait = ZrecSettings(orientation = VideoOrientation.PORTRAIT, videoResolution = VideoResolution.P1080)
        assertEquals(1080 to 1920, EncoderTargets.outputAxes(portrait, 2400, 1080))

        val landscape = ZrecSettings(orientation = VideoOrientation.LANDSCAPE, videoResolution = VideoResolution.P720)
        assertEquals(1280 to 720, EncoderTargets.outputAxes(landscape, 1080, 2400))
    }

    @Test
    fun forcedAxisWithNativeResolutionUsesAxisNativeSize() {
        val portrait = ZrecSettings(orientation = VideoOrientation.PORTRAIT, videoResolution = VideoResolution.NATIVE)
        assertEquals(1080 to 2400, EncoderTargets.outputAxes(portrait, 2400, 1080))

        val landscape = ZrecSettings(orientation = VideoOrientation.LANDSCAPE, videoResolution = VideoResolution.NATIVE)
        assertEquals(2400 to 1080, EncoderTargets.outputAxes(landscape, 2400, 1080))
    }

    @Test
    fun resolutionCapKeepsAspectRatio() {
        assertEquals(720 to 1280, EncoderTargets.applyResolutionCap(1080, 1920, VideoResolution.P720))
        assertEquals(1080 to 1920, EncoderTargets.applyResolutionCap(1080, 1920, VideoResolution.P1080))
        assertEquals(1080 to 1920, EncoderTargets.applyResolutionCap(1080, 1920, VideoResolution.NATIVE))
        assertEquals(480 to 854, EncoderTargets.applyResolutionCap(1080, 1920, VideoResolution.P480))
    }

    @Test
    fun fitToEncoderReturnsInputWhenSupported() {
        val result = EncoderTargets.fitToEncoder(1080, 1920, 4096, 4096) { _, _ -> true }
        assertEquals(1080 to 1920, result)
    }

    @Test
    fun fitToEncoderShrinksKeepingAspectRatioAndAlignment() {
        val result = EncoderTargets.fitToEncoder(
            1920, 1080, maxWidth = 1088, maxHeight = 1088,
            widthAlignment = 16, heightAlignment = 16,
        ) { w, h -> w <= 1088 && h <= 1088 && w % 16 == 0 && h % 16 == 0 }
        val (w, h) = result
        assertTrue("width $w fits", w <= 1088 && w % 16 == 0)
        assertTrue("height $h fits", h <= 1088 && h % 16 == 0)
        assertTrue("size is usable", w >= 320 && h >= 180)
        val ratio = w.toDouble() / h
        assertTrue("aspect ratio preserved (${ratio})", abs(ratio - 16.0 / 9.0) < 0.05)
    }

    @Test
    fun fitToEncoderHandlesPortraitTorch() {
        val (w, h) = EncoderTargets.fitToEncoder(
            1080, 2400, maxWidth = 1080, maxHeight = 1088,
            widthAlignment = 16, heightAlignment = 16,
        ) { cw, ch -> cw <= 1080 && ch <= 1088 && cw % 16 == 0 && ch % 16 == 0 }
        assertTrue(w <= 1080 && h <= 1088)
        assertTrue(w % 16 == 0 && h % 16 == 0)
        val ratio = h.toDouble() / w
        assertTrue("portrait ratio preserved ($ratio)", abs(ratio - 2400.0 / 1080.0) < 0.06)
    }

    @Test
    fun clampBitrateRespectsEncoderRange() {
        assertEquals(20_000_000, EncoderTargets.clampBitrate(20_000_000, 1_000_000, 40_000_000))
        assertEquals(40_000_000, EncoderTargets.clampBitrate(99_000_000, 1_000_000, 40_000_000))
        assertEquals(1_000_000, EncoderTargets.clampBitrate(100, 1_000_000, 40_000_000))
    }
}
