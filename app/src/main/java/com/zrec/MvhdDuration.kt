package com.zrec

/**
 * MP4 movie-header (mvhd) duration parser.
 *
 * MediaMuxer can leave track durations (tkhd) at 0 — and that is what
 * MediaScanner and MediaMetadataRetriever derive the duration from, leaving
 * the MediaStore DURATION column at 0 even though the file is valid. The mvhd
 * box (at the end of the file, inside moov) has the correct total duration.
 */
object MvhdDuration {

    private val NEEDLE = byteArrayOf(
        'm'.code.toByte(), 'v'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte(),
    )

    /** Bytes needed after the "mvhd" type to read every header field. */
    private const val HEADER_BYTES = 40

    /**
     * Duration in ms of the first valid mvhd box found in [data] (any offset),
     * or 0 when absent/invalid. Boxes that do not fit in the buffer are skipped
     * (caller can retry with a larger window).
     */
    fun parseMs(data: ByteArray, length: Int = data.size): Long {
        var from = 0
        while (true) {
            val idx = indexOfNeedle(data, length, from)
            if (idx < 0) return 0L
            from = idx + 4
            if (idx < 4 || idx + HEADER_BYTES > length) continue
            val boxSize = readIntBE(data, idx - 4)
            if (boxSize != 108 && boxSize != 100 && boxSize != 112 && boxSize != 120) continue
            val version = data[idx + 4].toInt() and 0xFF
            val timescale: Long
            val duration: Long
            if (version == 1) {
                timescale = readIntBE(data, idx + 24).toLong() and 0xFFFFFFFFL
                duration = readLongBE(data, idx + 28)
            } else {
                timescale = readIntBE(data, idx + 16).toLong() and 0xFFFFFFFFL
                duration = readIntBE(data, idx + 20).toLong() and 0xFFFFFFFFL
            }
            if (timescale > 0 && duration > 0) return duration * 1000 / timescale
        }
    }

    private fun indexOfNeedle(data: ByteArray, length: Int, from: Int): Int {
        var i = maxOf(from, 4) // needs the 4 box-size bytes before the type
        while (i + 4 <= length) {
            if (data[i] == NEEDLE[0] && data[i + 1] == NEEDLE[1] &&
                data[i + 2] == NEEDLE[2] && data[i + 3] == NEEDLE[3]
            ) return i
            i++
        }
        return -1
    }

    private fun readIntBE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun readLongBE(b: ByteArray, off: Int): Long =
        ((readIntBE(b, off).toLong() and 0xFFFFFFFFL) shl 32) or
            (readIntBE(b, off + 4).toLong() and 0xFFFFFFFFL)

    /** Writes a big-endian 32-bit int into [b] at [off]; used by tests and helpers. */
    internal fun writeIntBE(b: ByteArray, off: Int, value: Int) {
        b[off] = (value ushr 24).toByte()
        b[off + 1] = (value ushr 16).toByte()
        b[off + 2] = (value ushr 8).toByte()
        b[off + 3] = value.toByte()
    }

    internal fun writeLongBE(b: ByteArray, off: Int, value: Long) {
        writeIntBE(b, off, (value ushr 32).toInt())
        writeIntBE(b, off + 4, value.toInt())
    }
}
