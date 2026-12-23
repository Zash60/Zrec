package com.zrec

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.FileDescriptor
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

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

    /** id -> (dateAddedSeconds, durationMs); avoids rescanning the whole MP4 on every refresh. */
    private val durationCache = ConcurrentHashMap<Long, Pair<Long, Long>>()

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
        val result = mutableListOf<RecordingInfo>()
        try {
            resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "recording.mp4"
                    val dateAdded = cursor.getLong(dateCol)
                    val uri = Uri.withAppendedPath(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        id.toString(),
                    )
                    // A file published via MediaStore can end up with DURATION=0
                    // (the scanner does not always extract metadata from whoever
                    // just copied into MediaStore, and the owner cannot update
                    // the column). In that case, read the duration from the MP4.
                    var durationMs = cursor.getLong(durationCol)
                    if (durationMs <= 0) {
                        val cached = durationCache[id]
                        if (cached != null && cached.first == dateAdded && cached.second > 0) {
                            durationMs = cached.second
                        } else {
                            durationMs = readMvhdDurationMs(context, uri)
                            if (durationMs <= 0) durationMs = retrieveDurationMs(context, uri)
                            if (durationMs > 0) durationCache[id] = dateAdded to durationMs
                        }
                    }
                    result += RecordingInfo(
                        id = id,
                        uri = uri,
                        name = name,
                        sizeBytes = cursor.getLong(sizeCol),
                        durationMs = durationMs,
                        dateAddedSeconds = dateAdded,
                    )
                }
                DebugLog.log("Recordings.query: ${result.size} row(s)")
            }
        } catch (e: Exception) {
            Log.e("Zrec", "Failed to query recordings", e)
            DebugLog.log("Recordings.query FAILED: $e")
        }
        return result
    }

    /**
     * Duration (ms) from the MP4 movie header (mvhd); 0 if not found.
     *
     * MediaMuxer can leave track durations (tkhd) at 0 — which is what
     * MediaScanner and MediaMetadataRetriever derive the duration from, leaving
     * the MediaStore DURATION column at 0 even though the file is valid. The
     * moov box (which holds mvhd) sits at the END of the file, so the tail is
     * read first with a seek; a full streaming scan is only a fallback when the
     * header is not in the tail.
     */
    private fun readMvhdDurationMs(context: Context, uri: Uri): Long {
        val tail = try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val size = pfd.statSize
                if (size <= 0) {
                    null
                } else {
                    val len = min(size, TAIL_BYTES).toInt()
                    val buf = ByteArray(len)
                    if (readFullyAt(pfd.fileDescriptor, size - len, buf)) buf else null
                }
            }
        } catch (t: Throwable) {
            DebugLog.log("Recordings: tail read failed for $uri: $t")
            null
        }
        if (tail != null) {
            val ms = MvhdDuration.parseMs(tail, tail.size)
            if (ms > 0) return ms
        }
        return readMvhdDurationMsStreaming(context, uri)
    }

    /** Reads [dest.size] bytes starting at [offset] (lseek + read on the fd). */
    private fun readFullyAt(fd: FileDescriptor, offset: Long, dest: ByteArray): Boolean {
        return try {
            Os.lseek(fd, offset, OsConstants.SEEK_SET)
            var read = 0
            while (read < dest.size) {
                val n = Os.read(fd, dest, read, dest.size - read)
                if (n <= 0) return false
                read += n
            }
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** Fallback: incremental scan of the whole file (keeps 64 bytes of carry between chunks). */
    private fun readMvhdDurationMsStreaming(context: Context, uri: Uri): Long {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(64 * 1024)
                var carry = ByteArray(0)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val data = carry + buf.copyOf(read)
                    val ms = MvhdDuration.parseMs(data, data.size)
                    if (ms > 0) return ms
                    carry = if (data.size > 64) data.copyOfRange(data.size - 64, data.size) else data
                }
                0L
            } ?: 0L
        } catch (t: Throwable) {
            DebugLog.log("Recordings: streaming mvhd scan failed for $uri: $t")
            0L
        }
    }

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
            .also { DebugLog.log("Recordings: retriever uri=$uri dur=$it") }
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
        val deleted = context.contentResolver.delete(uri, null, null) > 0
        if (deleted) durationCache.clear()
        deleted
    } catch (e: Exception) {
        Log.e("Zrec", "Failed to delete recording", e)
        false
    }

    /** Tail window read for mvhd (the moov box sits at the end of the MP4). */
    private const val TAIL_BYTES = 2L * 1024 * 1024
}
