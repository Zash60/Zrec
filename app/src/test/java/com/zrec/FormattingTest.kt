package com.zrec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormattingTest {

    @Test
    fun clockFormatsMinutesAndHours() {
        assertEquals("00:00", Formatting.clock(0))
        assertEquals("00:05", Formatting.clock(5_000))
        assertEquals("01:01", Formatting.clock(61_000))
        assertEquals("1:00:00", Formatting.clock(3_600_000))
        assertEquals("2:03:04", Formatting.clock(2 * 3_600_000L + 3 * 60_000L + 4_000L))
        assertEquals("00:00", Formatting.clock(-1_000))
    }

    @Test
    fun bytesFormatsUnits() {
        assertEquals("0 KB", Formatting.bytes(0))
        assertEquals("100 KB", Formatting.bytes(100L * 1024))
        assertEquals("1.5 MB", Formatting.bytes((1.5 * 1024 * 1024).toLong()))
        assertEquals("2.00 GB", Formatting.bytes(2L * 1024 * 1024 * 1024))
    }

    @Test
    fun dateIsNonEmpty() {
        val text = Formatting.date(1_700_000_000L)
        assertTrue(text.isNotBlank())
    }
}
