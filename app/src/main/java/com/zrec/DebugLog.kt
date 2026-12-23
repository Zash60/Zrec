package com.zrec

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent debug log in Download/zrec-log.txt (MediaStore).
 * Read it with: adb shell cat /sdcard/Download/zrec-log.txt
 *
 * The .txt extension is deliberate: with ".log" the provider renamed the
 * entry to "zrec-debug.log.txt" (and following numbers), breaking the
 * documented path. With .txt the DISPLAY_NAME is honored as-is.
 *
 * [init] stores the application context and keeps a single output stream open;
 * every line is written and flushed immediately (opening the MediaStore URI
 * per line was slow enough to disturb capture). That is why [log] needs no
 * Context. No-op in release builds and it never throws.
 */
object DebugLog {
    val enabled: Boolean get() = BuildConfig.DEBUG

    private const val TAG = "Zrec"
    private const val FILE_NAME = "zrec-log.txt"
    private const val LEGACY_FILE_NAME = "zrec-debug.log"

    private val lock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var pfd: ParcelFileDescriptor? = null
    private var out: FileOutputStream? = null

    /** (Re)creates the log file (deleting previous ones with the same name). No-op in release. Never throws. */
    fun init(context: Context) {
        if (!BuildConfig.DEBUG) return
        synchronized(lock) {
            // Idempotent per process: Activity recreation (rotation, language
            // switch) must not wipe the log collected so far.
            if (out != null) return
            closeLocked()
            try {
                val app = context.applicationContext
                val resolver = app.contentResolver
                // Remove previous versions, including the legacy ".log" renamed
                // by the provider ("zrec-debug.log.txt", "... (2).txt", etc.).
                val nameCol = MediaStore.Downloads.DISPLAY_NAME
                val selection = "$nameCol LIKE ? OR $nameCol LIKE ?"
                resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID),
                    selection,
                    arrayOf("$FILE_NAME%", "$LEGACY_FILE_NAME%"),
                    null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0)
                        resolver.delete(
                            Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString()),
                            null,
                            null,
                        )
                    }
                }
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri == null) {
                    Log.w(TAG, "DebugLog.init: insert returned null")
                    return
                }
                // Keep the fd open for the whole process: "wa" appends to the
                // (empty) file just created.
                val descriptor = resolver.openFileDescriptor(uri, "wa")
                if (descriptor == null) {
                    Log.w(TAG, "DebugLog.init: openFileDescriptor returned null")
                    return
                }
                pfd = descriptor
                out = FileOutputStream(descriptor.fileDescriptor)
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                writeLocked(
                    "=== zrec ${SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())} ===\n",
                )
            } catch (t: Throwable) {
                // Never crash the app because of the debug log.
                Log.w(TAG, "DebugLog.init failed", t)
                closeLocked()
            }
        }
    }

    fun log(message: String) {
        if (!BuildConfig.DEBUG) return
        synchronized(lock) {
            val stamp = timeFormat.format(Date())
            writeLocked("$stamp  $message\n")
        }
    }

    private fun writeLocked(line: String) {
        try {
            val stream = out ?: return
            stream.write(line.toByteArray())
            stream.flush()
        } catch (_: Exception) {
        }
    }

    private fun closeLocked() {
        try { out?.close() } catch (_: Exception) {}
        out = null
        try { pfd?.close() } catch (_: Exception) {}
        pfd = null
    }
}
