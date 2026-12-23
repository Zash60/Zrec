package com.zrec

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    /** Receives the screen-capture consent and starts the recording service. */
    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            DebugLog.log("captureLauncher resultCode=${result.resultCode} data=${result.data != null}")
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val intent = Intent(this, RecordingService::class.java).apply {
                    action = RecordingService.ACTION_START
                    putExtra(RecordingService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(RecordingService.EXTRA_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, intent)
            } else {
                RecordingState.failed(getString(R.string.capture_denied))
            }
        }

    /** Requests RECORD_AUDIO (required by Android for internal audio) and POST_NOTIFICATIONS. */
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            // RECORD_AUDIO is only needed when internal audio capture is enabled.
            val audioNeeded = Settings.snapshot().audioInternal
            val audioGranted = !audioNeeded ||
                grants[Manifest.permission.RECORD_AUDIO] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (audioGranted) {
                requestCaptureConsent()
            } else {
                // Android requires RECORD_AUDIO even though the mic is never used:
                // it is what authorizes internal playback capture.
                RecordingState.failed(
                    getString(R.string.audio_permission_msg)
                )
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.init(this)
        Settings.init(this)
        // Apply the saved language before composing the UI so strings appear in
        // the right language from the first frame. No recreate: inside onCreate
        // there is no loop (the configuration applies to the first composition).
        Settings.applyLanguage(this, Settings.snapshot().language, recreate = false)
        DebugLog.log("MainActivity.onCreate")
        // Theme is always dark: light system-bar icons. Without this, the
        // enableEdgeToEdge() default picks dark icons and the clock/battery vanish.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            ZrecTheme {
                var showSettings by rememberSaveable { mutableStateOf(false) }
                if (showSettings) {
                    SettingsScreen(onBack = { showSettings = false })
                } else {
                    RecorderScreen(
                        onToggleRecording = ::toggleRecording,
                        onOpen = ::openRecording,
                        onShare = ::shareRecording,
                        onDelete = ::deleteRecording,
                        onOpenSettings = { showSettings = true },
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------------ actions

    private fun toggleRecording() {
        val state = RecordingState.state.value
        DebugLog.log("toggleRecording isRecording=${state.isRecording}")
        if (state.isRecording) {
            val intent = Intent(this, RecordingService::class.java).apply {
                action = RecordingService.ACTION_STOP
            }
            startService(intent)
            return
        }
        val missing = mutableListOf<String>()
        if (Settings.snapshot().audioInternal) {
            missing += Manifest.permission.RECORD_AUDIO
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        val ungranted = missing.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (ungranted.isNotEmpty()) {
            permissionLauncher.launch(ungranted.toTypedArray())
            return
        }
        requestCaptureConsent()
    }

    private fun requestCaptureConsent() {
        DebugLog.log("requestCaptureConsent")
        val manager = getSystemService(MediaProjectionManager::class.java)
        captureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun openRecording(recording: RecordingInfo) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(recording.uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.open_chooser)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.open_no_app), Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareRecording(recording: RecordingInfo) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, recording.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.share_chooser)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.share_no_app), Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteRecording(recording: RecordingInfo) {
        val deleted = Recordings.delete(this, recording.uri)
        if (deleted) {
            RecordingState.refresh()
            Toast.makeText(this, getString(R.string.delete_success), Toast.LENGTH_SHORT).show()
        } else {
            RecordingState.failed(getString(R.string.delete_error))
        }
    }
}
