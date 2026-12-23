package com.zrec

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.util.Log

/** Video saved in Movies/Zrec by Zrec. */
data class RecordingInfo(
    val id: Long,
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateAddedSeconds: Long,
)

object Recordings {

    /** Lists all Zrec videos, newest first. */
    fun query(context: Context): List<RecordingInfo> {
        val resolver = context.contentResolver
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATE_ADDED,
        )
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
        val selectionArgs = arrayOf("Movies/Zrec%")
        val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"
        DebugLog.log(context, "Recordings.query enter selection=$selection args=${selectionArgs.joinToString()}")
        val result = mutableListOf<RecordingInfo>()
        try {
            resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                DebugLog.log(context, "Recordings.query: ${cursor.count} linhas")
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "recording.mp4"
                    DebugLog.log(context, "Recordings.query: linha id=$id name=$name size=${cursor.getLong(sizeCol)} dur=${cursor.getLong(durationCol)} date=${cursor.getLong(dateCol)}")
                    val uri = Uri.withAppendedPath(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id.toString(),
                    )
                    // A file published via MediaStore can end up with DURATION=0
                    // (the scanner does not always extract metadata from whoever
                    // just copied into MediaStore, and the owner cannot update
                    // the column). In that case, read the duration from the MP4.
                    var durationMs = cursor.getLong(durationCol)
                    if (durationMs <= 0) durationMs = readMvhdDurationMs(context, uri)
                    if (durationMs <= 0) durationMs = retrieveDurationMs(context, uri)
                    result += RecordingInfo(
                        id = id,
                        uri = uri,
                        name = name,
                        sizeBytes = cursor.getLong(sizeCol),
                        durationMs = durationMs,
                        dateAddedSeconds = cursor.getLong(dateCol),
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("Zrec", "Failed to query recordings", e)
            DebugLog.log(context, "Recordings.query FALHOU: $e")
        }
        return result
    }

    /**
     * Duration (ms) from the MP4 movie header (mvhd); 0 if not found.
     *
     * Needed because MediaMuxer can leave track durations (tkhd) at 0 -
     * and that is what MediaScanner and MediaMetadataRetriever derive the
     * duration from, leaving the DURATION column at 0 even though the file
     * is valid (the mvhd header, with the total duration, is correct).
     * Incremental stream search (MediaMuxer's moov sits at the end of the
     * file) with bounded memory: keeps a tail of the previous chunk so the
     * pattern is not lost across chunk boundaries.
     */
    private fun readMvhdDurationMs(context: Context, uri: Uri): Long {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val needle = byteArrayOf(
                    'm'.code.toByte(), 'v'.code.toByte(), 'h'.code.toByte(), 'd'.code.toByte(),
                )
                val buf = ByteArray(64 * 1024)
                var carry = ByteArray(0)
                var found = 0L
                chunkLoop@ while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val data = carry + buf.copyOf(read)
                    var idx = indexOfMvhd(data, needle)
                    while (idx >= 0) {
                        // Need the whole box ahead to read the fields.
                        if (idx + 40 > data.size) {
                            carry = data.copyOfRange(idx - 4, data.size)
                            continue@chunkLoop
                        }
                        val boxSize = readIntBE(data, idx - 4)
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
                        if (boxSize == 108 || boxSize == 100 || boxSize == 112 || boxSize == 120) {
                            if (timescale > 0 && duration > 0) {
                                found = duration * 1000 / timescale
                                break@chunkLoop
                            }
                        }
                        idx = indexOfMvhd(data, needle, idx + 4)
                    }
                    // No "mvhd" in this chunk: keep only the tail (pattern may span chunks).
                    carry = if (data.size > 64) data.copyOfRange(data.size - 64, data.size) else data
                }
                found
            } ?: 0L
        } catch (t: Throwable) {
            DebugLog.log(context, "Recordings: mvhd failed for $uri: $t")
            0L
        }
    }

    private fun indexOfMvhd(data: ByteArray, needle: ByteArray, from: Int = 0): Int {
        var i = maxOf(from, 4) // needs the 4 size bytes before the type
        while (i + 4 <= data.size) {
            if (data[i] == needle[0] && data[i + 1] == needle[1] &&
                data[i + 2] == needle[2] && data[i + 3] == needle[3]
            ) return i
            i++
        }
        return -1
    }

    private fun readIntBE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    private fun readLongBE(b: ByteArray, off: Int): Long =
        (readIntBE(b, off).toLong() and 0xFFFFFFFFL shl 32) or
            (readIntBE(b, off + 4).toLong() and 0xFFFFFFFFL)

    /** Duration (ms) read from the container via [MediaMetadataRetriever]; 0 on failure. */
    private fun retrieveDurationMs(context: Context, uri: Uri): Long {
        // Try the FileDescriptor first: setDataSource(Context, Uri) threw
        // IllegalStateException for these files on this device.
        val fromFd = extractDuration { retriever ->
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                retriever.setDataSource(pfd.fileDescriptor, 0L, pfd.statSize)
            } ?: throw IllegalStateException("openFileDescriptor null")
        }
        if (fromFd > 0) return fromFd
        return extractDuration { retriever -> retriever.setDataSource(context, uri) }
            .also { DebugLog.log(context, "Recordings: retriever uri=$uri dur=$it") }
    }

    private inline fun extractDuration(configure: (MediaMetadataRetriever) -> Unit): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            configure(retriever)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } catch (t: Throwable) {
            0L
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    /**
     * Deletes a recording created by Zrec itself.
     * On recent Android versions, owned files need no extra consent.
     */
    fun delete(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.delete(uri, null, null) > 0
    } catch (e: Exception) {
        Log.e("Zrec", "Failed to delete recording", e)
        false
    }
}
