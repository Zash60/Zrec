package com.zrec

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.IntentCompat
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service (mediaProjection type) that keeps the capture alive
 * while the app is in the background and exposes a notification with a "Stop" button.
 */
class RecordingService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var engine: RecordingEngine? = null
    @Volatile
    private var finishNotified = false
    private var startedAtMillis: Long = 0L
    @Volatile
    private var projection: MediaProjection? = null
    /** Makes handleStop() idempotent: only one stop thread per recording. */
    private val stopStarted = AtomicBoolean(false)
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Consent revoked by the user: finish safely.
            DebugLog.log("projectionCallback.onStop")
            handleStop()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DebugLog.log("service.onCreate")
        Settings.init(applicationContext)
        createChannel()
        registerScreenOffReceiver()
        cleanupOrphanTempFiles()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DebugLog.log("service.onStartCommand action=${intent?.action} startId=$startId")
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> handleStop()
            else -> {
                DebugLog.log("null/unknown action — stopSelf")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+: service deadline expired — shut down cleanly.
        DebugLog.log("service.onTimeout startId=$startId fgsType=$fgsType")
        handleStop()
    }

    override fun onDestroy() {
        // If the system ended the projection session (e.g. screen locked,
        // "Stop sharing" in the status bar), Android destroys this FGS without
        // finishing the recording. In that case, restore the UI state and discard
        // the pending file so no corrupt MP4 is left invisible in storage.
        DebugLog.log("service.onDestroy finishNotified=$finishNotified engine=${engine != null}")
        val current = engine
        engine = null
        if (!finishNotified) {
            if (current != null) {
                Thread({ current.forceFinish() }, "zrec-emergency-stop").start()
            } else {
                RecordingState.failed(getString(R.string.recording_interrupted))
            }
        }
        try {
            projection?.unregisterCallback(projectionCallback)
        } catch (_: Exception) {
        }
        projection = null
        unregisterScreenOffReceiver()
        super.onDestroy()
    }

    private fun handleStart(intent: Intent) {
        DebugLog.log("handleStart enter engine=${engine != null}")
        if (engine != null) return // already recording — ignore duplicate STARTs
        stopStarted.set(false)
        finishNotified = false

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, android.app.Activity.RESULT_CANCELED)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            DebugLog.log("handleStart abort: resultCode=$resultCode data=${data != null}")
            RecordingState.failed(getString(R.string.capture_denied))
            stopSelf()
            return
        }

        val settings = Settings.snapshot()

        // Android 14+: startForeground with the type BEFORE obtaining the
        // MediaProjection. The initial timestamp only positions the notification
        // timer; the definitive value is rewritten below, when capture really starts.
        startedAtMillis = System.currentTimeMillis()
        val notification = buildNotification(startedAtMillis, settings)
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
            DebugLog.log("startForeground ok (id=$NOTIFICATION_ID)")
        } catch (e: Exception) {
            DebugLog.log("startForeground failed: $e")
            RecordingState.failed(getString(R.string.service_start_failed))
            stopSelf()
            return
        }

        val projectionManager = getSystemService(MediaProjectionManager::class.java)
        val newProjection = try {
            projectionManager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            DebugLog.log("getMediaProjection threw: $e")
            null
        }
        if (newProjection == null) {
            DebugLog.log("getMediaProjection returned null")
            RecordingState.failed(getString(R.string.capture_invalid))
            stopSelf()
            return
        }
        // In "Single app" mode the getMediaProjection above only returns after
        // the user picks the app in the system picker — that delay must NOT
        // enter the timer. Rebase the time to the real capture start and
        // re-publish the notification so its timer follows.
        startedAtMillis = System.currentTimeMillis()
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(startedAtMillis, settings))
        DebugLog.log("projection acquired")
        newProjection.registerCallback(projectionCallback, handler)
        projection = newProjection

        val (width, height, dpi) = displayInfo()
        val newEngine = RecordingEngine(applicationContext, newProjection, width, height, dpi, settings)
        newEngine.onFinished = { _, error, name ->
            DebugLog.log("onFinished error=$error name=$name")
            vibrate()
            try {
                newProjection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                newProjection.stop()
            } catch (_: Exception) {
            }
            projection = null
            finishNotified = true
            if (error != null) {
                RecordingState.failed(error)
            } else {
                RecordingState.finished(name)
            }
            engine = null
            stopSelf()
        }
        newEngine.onFirstFrame = {
            // First recorded frame: capture has really started. Rebase the
            // timers (in "Single app" mode they only start counting here).
            startedAtMillis = System.currentTimeMillis()
            RecordingState.started(startedAtMillis)
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(startedAtMillis, settings))
        }
        engine = newEngine
        // engine.start() handles errors internally and updates state via onFinished.
        val ok = newEngine.start()
        DebugLog.log("engine.start() returned ok=$ok")
        if (ok) {
            RecordingState.started(startedAtMillis)
            vibrate()
            DebugLog.log("handleStart complete — RECORDING")
        }
    }

    private fun handleStop() {
        DebugLog.log("handleStop engine=${engine != null} stopStarted=${stopStarted.get()}")
        val current = engine ?: run {
            DebugLog.log("handleStop without engine — stopSelf")
            stopSelf()
            return
        }
        // stop() blocks (bounded joins + MP4 finalization): off the main thread,
        // once. Repeated STOPs (notification action, screen-off, projection
        // revoked) must not spawn a second thread or touch the engine again.
        if (!stopStarted.compareAndSet(false, true)) {
            DebugLog.log("handleStop already in progress")
            return
        }
        // Freeze the UI timer and show the saving state while the file is finalized.
        RecordingState.stopping()
        Thread({ current.stop() }, "zrec-stop").start()
    }

    /** Short vibration when starting/stopping the recording (if enabled in Settings). */
    private fun vibrate() {
        if (!Settings.snapshot().vibrateOnRecordActions) return
        try {
            val vibrator = applicationContext.getSystemService(android.os.Vibrator::class.java) ?: return
            vibrator.vibrate(
                android.os.VibrationEffect.createOneShot(
                    VIBRATE_MS,
                    android.os.VibrationEffect.DEFAULT_AMPLITUDE,
                ),
            )
        } catch (e: Exception) {
            DebugLog.log("vibrate failed: $e")
        }
    }

    /**
     * Real screen dimensions at recording time, already accounting for the
     * current rotation (landscape swaps width/height). currentWindowMetrics
     * from a service context ignores rotation and always returns the "natural"
     * size \u2014 so the VirtualDisplay must be computed from Display.mode +
     * Display.rotation. Without this, the mirror rotates the content to fit
     * and the video comes out sideways.
     */
    private fun displayInfo(): Triple<Int, Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
        // A service context is not associated with any display: context.display
        // would throw UnsupportedOperationException. defaultDisplay works (and
        // reflects the current rotation).
        @Suppress("DEPRECATION")
        val display = wm.defaultDisplay
        val mode = display.mode // physical size in the natural orientation
        var width = mode.physicalWidth
        var height = mode.physicalHeight
        @Suppress("DEPRECATION")
        val rotation = display.rotation
        if (rotation == android.view.Surface.ROTATION_90 || rotation == android.view.Surface.ROTATION_270) {
            val tmp = width
            width = height
            height = tmp
        }
        // H.264 encoders prefer even dimensions.
        width -= width % 2
        height -= height % 2
        val dpi = resources.configuration.densityDpi
        return Triple(width, height, dpi)
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /**
     * Detects the screen turning off (SCREEN_OFF). On Android 15+ the system
     * can end the MediaProjection session when the screen locks ("auto-stop
     * on lock") without delivering the onStop() callback, leaving the FGS as
     * a "zombie" and an orphan temp file in cache. On detection, finishes the
     * recording cleanly to save the MP4 up to that point.
     */
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action
            DebugLog.log("screenOffReceiver onReceive action=$action")
            if (Intent.ACTION_SCREEN_OFF == action) {
                handleStop()
            }
        }
    }

    private fun registerScreenOffReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        try {
            // System broadcasts are delivered to NOT_EXPORTED receivers; the
            // flag overload only exists from Android 13 on.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, filter)
            }
            DebugLog.log("screenOffReceiver registered")
        } catch (e: Exception) {
            DebugLog.log("registerScreenOffReceiver failed: $e")
        }
    }

    private fun unregisterScreenOffReceiver() {
        try {
            unregisterReceiver(screenOffReceiver)
            DebugLog.log("screenOffReceiver unregistered")
        } catch (e: Exception) {
            // May already have been unregistered.
            DebugLog.log("unregisterScreenOffReceiver failed: $e")
        }
    }

    /** Removes leftover temp recording files (e.g. after a crash/lock). */
    private fun cleanupOrphanTempFiles() {
        try {
            val files = applicationContext.cacheDir.listFiles() ?: emptyArray()
            val now = System.currentTimeMillis()
            var removed = 0
            for (file in files) {
                // Never touch a file that a previous instance's finishing thread
                // (copy to MediaStore) may still be using.
                if (now - file.lastModified() < ORPHAN_MIN_AGE_MS) continue
                if (file.name.startsWith("zrec_") && file.name.endsWith(".tmp.mp4")) {
                    DebugLog.log("cleanupOrphanTempFiles: removing ${file.name} (${file.length()} bytes)")
                    if (file.delete()) removed++
                }
            }
            if (removed > 0) {
                DebugLog.log("cleanupOrphanTempFiles: $removed file(s) removed")
            }
        } catch (e: Exception) {
            DebugLog.log("cleanupOrphanTempFiles failed: $e")
        }
    }

    private fun buildNotification(startedAtMillis: Long, settings: ZrecSettings): Notification {
        val stopIntent = Intent(this, RecordingService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            OPEN_REQUEST_CODE,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(getString(R.string.notification_content_title))
            .setContentText(if (settings.audioInternal) getString(R.string.notification_content_audio) else getString(R.string.notification_content_noaudio))
            .setContentIntent(openPendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setWhen(startedAtMillis)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.notification_stop_action), stopPendingIntent)
            .build()
    }

    companion object {
        const val ACTION_START = "com.zrec.action.START"
        const val ACTION_STOP = "com.zrec.action.STOP"
        const val EXTRA_RESULT_CODE = "com.zrec.extra.RESULT_CODE"
        const val EXTRA_DATA = "com.zrec.extra.DATA"

        private const val CHANNEL_ID = "zrec_recording"
        private const val NOTIFICATION_ID = 4123
        private const val STOP_REQUEST_CODE = 1001
        private const val OPEN_REQUEST_CODE = 1002
        private const val VIBRATE_MS = 70L

        /** Orphan temp files younger than this may belong to a finishing copy. */
        private const val ORPHAN_MIN_AGE_MS = 60_000L
    }
}
