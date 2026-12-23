package com.zrec

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsTest {

    @Test
    fun storedEnumNameIsParsed() {
        assertEquals(VideoResolution.P720, Settings.enumOrDefault("P720", VideoResolution.NATIVE))
        assertEquals(AudioChannels.MONO, Settings.enumOrDefault("MONO", AudioChannels.STEREO))
        assertEquals(AppLanguage.PT_BR, Settings.enumOrDefault("PT_BR", AppLanguage.EN))
    }

    @Test
    fun missingOrUnknownValueFallsBackToDefault() {
        assertEquals(VideoResolution.NATIVE, Settings.enumOrDefault(null, VideoResolution.NATIVE))
        assertEquals(VideoResolution.NATIVE, Settings.enumOrDefault("DOES_NOT_EXIST", VideoResolution.NATIVE))
        assertEquals(VideoBitrate.MEDIUM, Settings.enumOrDefault("", VideoBitrate.MEDIUM))
    }
}
