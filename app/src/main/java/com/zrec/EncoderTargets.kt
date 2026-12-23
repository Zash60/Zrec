package com.zrec

import kotlin.math.max
import kotlin.math.min

/**
 * Pure math for choosing the video encoder target: output axes (Orientation
 * + Resolution settings), encoder capability fitting and bitrate clamping.
 * Kept free of Android types so it can be unit-tested on the JVM.
 */
object EncoderTargets {

    /** Rounds to the nearest even value >= 2 (H.264 encoders require 2x2). */
    fun even(value: Int): Int = (value + value % 2).coerceAtLeast(2)

    /**
     * Base output axes from Settings:
     * Automatic => the screen's, untouched.
     * Forced Portrait/Landscape => the exact Resolution preset for the chosen
     * axis (e.g. Landscape + 1080p => 1920x1080). Content NEVER rotates: the
     * system mirror fits the screen into the axis with black bars.
     * Resolution=Automatic on a forced axis uses the axis's native size.
     */
    fun outputAxes(settings: ZrecSettings, screenWidth: Int, screenHeight: Int): Pair<Int, Int> {
        val nativePortrait = screenHeight >= screenWidth
        fun nativeFor(portrait: Boolean) =
            if (portrait == nativePortrait) screenWidth to screenHeight else screenHeight to screenWidth
        return when (settings.orientation) {
            VideoOrientation.AUTO -> screenWidth to screenHeight
            VideoOrientation.PORTRAIT -> when (settings.videoResolution) {
                VideoResolution.NATIVE -> nativeFor(true)
                VideoResolution.P1080 -> 1080 to 1920
                VideoResolution.P720 -> 720 to 1280
                VideoResolution.P480 -> 480 to 854
            }
            VideoOrientation.LANDSCAPE -> when (settings.videoResolution) {
                VideoResolution.NATIVE -> nativeFor(false)
                VideoResolution.P1080 -> 1920 to 1080
                VideoResolution.P720 -> 1280 to 720
                VideoResolution.P480 -> 854 to 480
            }
        }
    }

    /** Caps the longest side to the chosen preset, keeping the aspect ratio. */
    fun applyResolutionCap(width: Int, height: Int, resolution: VideoResolution): Pair<Int, Int> {
        val cap = resolution.maxLongSide ?: return width to height
        val longSide = maxOf(width, height)
        if (longSide <= cap) return width to height
        val scale = cap.toFloat() / longSide
        return even((width * scale).toInt()) to even((height * scale).toInt())
    }

    /**
     * Fits [width] x [height] into the encoder limits while KEEPING the aspect
     * ratio: the scale is reduced (never one axis at a time) and both axes are
     * aligned to the encoder's width/height alignment (e.g. 16). Candidates are
     * tried from the largest feasible width downwards until [isSupported]
     * accepts one.
     */
    fun fitToEncoder(
        width: Int,
        height: Int,
        maxWidth: Int,
        maxHeight: Int,
        widthAlignment: Int = 2,
        heightAlignment: Int = 2,
        isSupported: (Int, Int) -> Boolean,
    ): Pair<Int, Int> {
        if (isSupported(width, height)) return width to height
        val alignW = max(2, widthAlignment)
        val alignH = max(2, heightAlignment)
        val scale = min(1.0, min(maxWidth.toDouble() / width, maxHeight.toDouble() / height))
        var w = alignNear((width * scale).toInt(), alignW)
        while (w >= alignW) {
            val h = alignNear((w.toDouble() * height / width).toInt(), alignH)
            if (h <= maxHeight && w <= maxWidth && isSupported(w, h)) return w to h
            w -= alignW
        }
        // Nothing matched the encoder grid: return the clamped, even fallback.
        return even(min(width, maxWidth)) to even(min(height, maxHeight))
    }

    /** Rounds to the nearest multiple of [alignment] (at least [alignment]). */
    fun alignNear(value: Int, alignment: Int): Int {
        val a = max(2, alignment)
        return max(a, ((value + a / 2) / a) * a)
    }

    /** Clamps a requested bitrate into the encoder's supported range. */
    fun clampBitrate(requested: Int, min: Int, max: Int): Int = requested.coerceIn(min, max)
}
