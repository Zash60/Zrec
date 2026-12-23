package com.zrec

import org.junit.Assert.assertEquals
import org.junit.Test

class MvhdDurationTest {

    /** Builds a buffer containing a single mvhd box at [boxOffset]. */
    private fun buildMvhd(
        boxOffset: Int,
        version: Int,
        timescale: Long,
        duration: Long,
        boxSize: Int,
        totalSize: Int,
    ): ByteArray {
        val buf = ByteArray(totalSize)
        val typeIdx = boxOffset + 4
        'm'.code.toByte().let { buf[typeIdx] = it }
        'v'.code.toByte().let { buf[typeIdx + 1] = it }
        'h'.code.toByte().let { buf[typeIdx + 2] = it }
        'd'.code.toByte().let { buf[typeIdx + 3] = it }
        MvhdDuration.writeIntBE(buf, boxOffset, boxSize)
        buf[typeIdx + 4] = version.toByte()
        if (version == 1) {
            MvhdDuration.writeIntBE(buf, typeIdx + 24, timescale.toInt())
            MvhdDuration.writeLongBE(buf, typeIdx + 28, duration)
        } else {
            MvhdDuration.writeIntBE(buf, typeIdx + 16, timescale.toInt())
            MvhdDuration.writeIntBE(buf, typeIdx + 20, duration.toInt())
        }
        return buf
    }

    @Test
    fun parsesVersion0Box() {
        val buf = buildMvhd(boxOffset = 0, version = 0, timescale = 1000, duration = 12_345, boxSize = 108, totalSize = 108)
        assertEquals(12_345L, MvhdDuration.parseMs(buf))
    }

    @Test
    fun parsesVersion1Box() {
        val buf = buildMvhd(boxOffset = 0, version = 1, timescale = 90_000, duration = 90_000L * 42, boxSize = 120, totalSize = 120)
        assertEquals(42_000L, MvhdDuration.parseMs(buf))
    }

    @Test
    fun findsBoxAfterOtherData() {
        val buf = buildMvhd(boxOffset = 500, version = 0, timescale = 1000, duration = 5_000, boxSize = 108, totalSize = 800)
        assertEquals(5_000L, MvhdDuration.parseMs(buf))
    }

    @Test
    fun returnsZeroWhenAbsentOrInvalid() {
        assertEquals(0L, MvhdDuration.parseMs(ByteArray(64)))
        assertEquals(0L, MvhdDuration.parseMs(buildMvhd(0, 0, 0, 1000, 108, 108)))
        assertEquals(0L, MvhdDuration.parseMs(buildMvhd(0, 0, 1000, 0, 108, 108)))
        assertEquals(0L, MvhdDuration.parseMs(buildMvhd(0, 1, 1000, 1000, 999, 200)))
    }

    @Test
    fun skipsTruncatedHeader() {
        val full = buildMvhd(boxOffset = 0, version = 1, timescale = 1000, duration = 3_000, boxSize = 120, totalSize = 120)
        // Only 20 bytes available: header does not fit, must not read out of bounds.
        assertEquals(0L, MvhdDuration.parseMs(full, length = 20))
        // Full buffer then works.
        assertEquals(3_000L, MvhdDuration.parseMs(full, length = full.size))
    }

    @Test
    fun ignoresFakeMvhdWithoutValidBoxSize() {
        val buf = ByteArray(200)
        'm'.code.toByte().let { buf[10] = it }
        'v'.code.toByte().let { buf[11] = it }
        'h'.code.toByte().let { buf[12] = it }
        'd'.code.toByte().let { buf[13] = it }
        assertEquals(0L, MvhdDuration.parseMs(buf))
    }
}
