package com.zrec

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Global recording state, exposed to the UI as a [StateFlow]. */
data class RecordingUiState(
    val isRecording: Boolean = false,
    val startedAtMillis: Long = 0L,
    /** true after stop was requested and while the MP4 is being finalized/saved. */
    val isFinishing: Boolean = false,
    /** Wall-clock instant of the stop request (freezes the timer while finishing). */
    val stoppedAtMillis: Long = 0L,
    val error: String? = null,
    /** Non-fatal warning (e.g. the device blocked internal-audio capture). */
    val warning: String? = null,
    /** Name of the last saved file (e.g. "Zrec_20261113_142355.mp4"). */
    val savedFileName: String? = null,
    /** Increments whenever the video list must be reloaded. */
    val refreshTick: Int = 0,
)

object RecordingState {
    private val _state = MutableStateFlow(RecordingUiState())
    val state: StateFlow<RecordingUiState> = _state.asStateFlow()

    fun started(atMillis: Long) = _state.update {
        it.copy(
            isRecording = true,
            startedAtMillis = atMillis,
            isFinishing = false,
            stoppedAtMillis = 0L,
            error = null,
            savedFileName = null,
            // warning is set by the engine before started(); preserve it
        )
    }

    /** Stop requested: the timer freezes and the UI shows the saving state. */
    fun stopping(atMillis: Long = System.currentTimeMillis()) = _state.update {
        if (!it.isRecording || it.isFinishing) it
        else it.copy(isFinishing = true, stoppedAtMillis = atMillis)
    }

    fun failed(message: String) = _state.update {
        it.copy(
            isRecording = false,
            startedAtMillis = 0L,
            isFinishing = false,
            stoppedAtMillis = 0L,
            error = message,
            refreshTick = it.refreshTick + 1,
        )
    }

    fun warn(message: String) = _state.update { it.copy(warning = message) }

    fun clearWarning() = _state.update { it.copy(warning = null) }

    fun finished(savedName: String?) = _state.update {
        it.copy(
            isRecording = false,
            startedAtMillis = 0L,
            isFinishing = false,
            stoppedAtMillis = 0L,
            savedFileName = savedName,
            // warning (if any) stays visible until the user dismisses it
            refreshTick = it.refreshTick + 1,
        )
    }

    fun refresh() = _state.update { it.copy(refreshTick = it.refreshTick + 1) }

    fun clearError() = _state.update { it.copy(error = null) }

    fun clearSaved() = _state.update { it.copy(savedFileName = null) }
}
