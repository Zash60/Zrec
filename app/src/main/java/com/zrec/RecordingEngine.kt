package com.zrec

import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Screen + INTERNAL audio capture pipeline into a single MP4:
 *
 *   MediaProjection ──► VirtualDisplay ──► MediaCodec(H.264, surface) ─┐
 *   MediaProjection ──► AudioPlaybackCaptureConfiguration ──► AudioRecord  ┤
 *                                                                          ▼
 *   AudioRecord ──► MediaCodec(AAC) ──────────────────────────────► MediaMuxer ──► MediaStore
 *
 * The microphone is NOT used at any stage.
 */
class RecordingEngine(
    private val context: Context,
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val densityDpi: Int,
    private val settings: ZrecSettings,
) {

    /** (saved file uri, error message, display name) — exactly one of the first two is non-null. */
    var onFinished: ((Uri?, String?, String?) -> Unit)? = null

    /**
     * Called once when SCREEN capture truly starts (first recorded video
     * frame). In "Single app" mode, getMediaProjection and AudioRecord return
     * before the user picks the app; only the first video frame marks the
     * real start — used to rebase the UI and notification timers.
     */
    var onFirstFrame: (() -> Unit)? = null

    private val firstFrameLock = Any()
    private var firstFrameSeen = false

    private fun notifyFirstFrame() {
        synchronized(firstFrameLock) {
            if (firstFrameSeen) return
            firstFrameSeen = true
        }
        try {
            onFirstFrame?.invoke()
        } catch (t: Throwable) {
            Log.w(TAG, "onFirstFrame threw", t)
        }
    }

    private val contentResolver = context.contentResolver

    @Volatile
    private var stopRequested = false

    /** Wall-clock instant when stop was requested; 0 = still recording. */
    @Volatile
    private var stopRequestedAtMs = 0L

    /** Guarantees [finishAndNotify] runs exactly once. */
    private val finishLock = Any()

    @Volatile
    private var finishStarted = false

    private var outputName: String? = null
    private var pfd: ParcelFileDescriptor? = null

    private val muxerLock = Any()
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var videoTrack = -1
    private var audioTrack = -1

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    /** true when the MediaRecorder (video-only) path is in use. */
    private var usingMediaRecorder = false
    private var mediaRecorderFailed = false

    private var videoThread: Thread? = null
    private var audioDrainThread: Thread? = null
    private var audioFeedThread: Thread? = null

    // Monotonic per-track PTS, normalized from the encoder PTS minus the 1st frame's PTS.
    private var samplesWrittenVideo = 0
    private var samplesWrittenAudio = 0
    private var samplesDropped = 0
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L

    /** Audio configuration actually in use (may differ from the preferred one). */
    private var audioSampleRate = settings.audioSampleRate.hz
    private var audioChannelMask = if (settings.audioChannels == AudioChannels.MONO) {
        AudioFormat.CHANNEL_IN_MONO
    } else {
        AUDIO_CHANNEL_MASK
    }

    /** true when the AAC encoder + playback AudioRecord were created successfully. */
    private var audioCaptured = false

    /**
     * Base recording dimensions, per Orientation + Resolution in Settings:
     * Automatic => the screen's, untouched.
     * Forced Portrait/Landscape => the exact Resolution preset for the chosen
     * axis (e.g. Landscape + 1080p => 1920x1080). Content NEVER rotates: the
     * system mirror fits the screen into the axis with black bars when it
     * does not fit.
     * With Resolution=Automatic on a forced axis, uses the axis's native size.
     */
    private fun outputAxes(): Pair<Int, Int> {
        val nativePortrait = height >= width
        fun nativeFor(portrait: Boolean) =
            if (portrait == nativePortrait) width to height else height to width
        return when (settings.orientation) {
            VideoOrientation.AUTO -> width to height
            VideoOrientation.PORTRAIT -> when (settings.videoResolution) {
                VideoResolution.NATIVE -> nativeFor(true)
                VideoResolution.P1080 -> 1080 to 1920
                VideoResolution.P720 -> 720 to 1280
                VideoResolution.P480 -> 480 to 854
            }
            VideoOrientation.LANDSCAPE -> when (settings.videoResolution) {
                VideoResolution.NATIVE -> nativeFor(false)
                VideoResolution.P1080 -> 1920 to 1080
                VideoResolution.P720 -> 1280 to 720
                VideoResolution.P480 -> 854 to 480
            }
        }
    }

    /** Returns true if recording started successfully; false on failure (state already updated via onFinished). */
    fun start(): Boolean {        DebugLog.log(
            context,
            "engine.start enter ${width}x${height}@${densityDpi}dpi " +
                "settings res=${settings.videoResolution} bitrate=${settings.videoBitrate.bps} " +
                "fps=${settings.frameRate.fps} orientation=${settings.orientation} " +
                "iFrame=${settings.iFrameInterval.seconds}s audio=${settings.audioInternal} " +
                "aac=${settings.audioBitrate.bps} ${settings.audioChannels} ${settings.audioSampleRate}",
        )
        return try {
            createOutput()
            DebugLog.log(context, "engine.createOutput ok name=$outputName")
            // Audio first: building the playback-capture AudioRecord is the most
            // fragile part on Xiaomi ROMs. If the device refuses, we fall back to
            // video-only with a clear UI warning (never the microphone).
            // If the user disabled internal audio in Settings, go straight to
            // the video path (no warning: explicit user choice).
            val audioOk = if (settings.audioInternal) {
                try {
                    setupAudio()
                    DebugLog.log(context, "engine.setupAudio ok (record state=${audioRecord?.state})")
                    true
                } catch (t: Throwable) {
                    DebugLog.log(context, "engine.setupAudio unavailable: $t — continuing without internal audio")
                    Log.w(TAG, "Internal audio unavailable; recording video only", t)
                    RecordingState.warn(
                        context.getString(R.string.audio_unavailable_warn)
                    )
                    false
                }
            } else {
                DebugLog.log(context, "engine.setupAudio skipped (internal audio disabled in Settings)")
                false
            }
            audioCaptured = audioOk
            if (audioOk) {
                // Manual path (video + internal audio): create the muxer here, fd at offset 0.
                muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                setupVideo()
                DebugLog.log(context, "engine.setupVideo ok (caminho manual)")
                videoThread = Thread({ drainVideo() }, "zrec-video-drain").apply { start() }
                if (audioOk) {
                    audioDrainThread = Thread({ drainAudio() }, "zrec-audio-drain").apply { start() }
                    audioFeedThread = Thread({ feedAudio() }, "zrec-audio-feed").apply { start() }
                }
                DebugLog.log(context, "engine threads started (audio=$audioOk)")
            } else {
                // Video-only via the manual path (MediaCodec+MediaMuxer, no audio
                // track): the pipeline already proven with audio. MediaRecorder
                // as primary failed in prepare() ("Unable to initialize media
                // recorder") with both fd and path — it stays only as a last
                // resort if the manual encoder setup fails.
                try {
                    muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    setupVideo()
                    DebugLog.log(context, "engine.setupVideo ok (manual video-only)")
                    videoThread = Thread({ drainVideo() }, "zrec-video-drain").apply { start() }
                    DebugLog.log(context, "engine threads started (audio=false, manual)")
                } catch (t: Throwable) {
                    DebugLog.log(context, "manual video-only failed ($t) — trying MediaRecorder")
                    try { videoEncoder?.release() } catch (_: Exception) {}
                    videoEncoder = null
                    try { virtualDisplay?.release() } catch (_: Exception) {}
                    virtualDisplay = null
                    try { muxer?.release() } catch (_: Exception) {}
                    muxer = null
                    startMediaRecorder()
                    DebugLog.log(context, "MediaRecorder started (video without audio)")
                }
            }
            true
        } catch (t: Throwable) {
            DebugLog.log(context, "engine.start failed: $t")
            Log.e(TAG, "Failed to start recording", t)
            finishAndNotify(t.message ?: context.getString(R.string.start_failed))
            false
        }
    }

    /**
     * Blocking with hard limits: finishes all encodes and closes the file.
     * Always ends by calling [onFinished], even on unexpected errors.
     */
    fun stop() {
        DebugLog.log(context, "engine.stop enter usingMediaRecorder=$usingMediaRecorder")
        if (stopRequested) {
            DebugLog.log(context, "engine.stop already requested — returning")
            return
        }
        stopRequested = true
        stopRequestedAtMs = System.currentTimeMillis()
        if (usingMediaRecorder) {
            try {
                stopMediaRecorder()
            } catch (t: Throwable) {
                DebugLog.log(context, "engine.stop exception on the MediaRecorder path: $t")
                Log.e(TAG, "Erro inesperado em stop()", t)
            } finally {
                finishAndNotify(if (mediaRecorderFailed) context.getString(R.string.no_media_captured) else null)
            }
            return
        }
        try {
            // 1) Release the VirtualDisplay first: stop feeding frames to the encoder.
            try {
                virtualDisplay?.release()
            } catch (e: Exception) {
                Log.w(TAG, "virtualDisplay.release() failed", e)
            }
            virtualDisplay = null
            DebugLog.log(context, "engine.stop: virtualDisplay released")

            // 2) Stop audio capture with a bound (MIUI can hang this call):
            //    run it on another thread and wait at most 1.5s.
            stopAudioRecordBounded()
            DebugLog.log(context, "engine.stop: audioRecord stopped")

            // 3) EOS on the video encoder.
            try {
                videoEncoder?.signalEndOfInputStream()
            } catch (e: Exception) {
                Log.w(TAG, "signalEndOfInputStream failed", e)
            }
            DebugLog.log(context, "engine.stop: EOS sinalizado")

            try {
                audioFeedThread?.join(FEED_JOIN_TIMEOUT_MS)
                DebugLog.log(context, "engine.stop: feed join ok")
                videoThread?.join(DRAIN_JOIN_TIMEOUT_MS)
                DebugLog.log(context, "engine.stop: video join ok")
                audioDrainThread?.join(DRAIN_JOIN_TIMEOUT_MS)
                DebugLog.log(context, "engine.stop: audio drain join ok")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        } catch (t: Throwable) {
            DebugLog.log(context, "engine.stop exception: $t")
            Log.e(TAG, "Erro inesperado em stop()", t)
        } finally {
            finishAndNotify(null)
        }
    }

    /**
     * Emergency path used by the service when Android ends the projection
     * session or destroys the FGS without finishing the recording: discards
     * the pending file so no corrupt MP4 is left invisible in MediaStore.
     */
    fun forceFinish() {
        // Release the VirtualDisplay to stop the frame flow before finishing.
        // finishAndNotify guarantees single execution even if stop() is running.
        DebugLog.log(context, "engine.forceFinish enter usingMediaRecorder=$usingMediaRecorder")
        stopRequested = true
        stopRequestedAtMs = System.currentTimeMillis()
        if (usingMediaRecorder) {
            try {
                stopMediaRecorder()
            } catch (_: Exception) {
            }
            // If MediaRecorder finalized the MP4 correctly, save what was captured.
            if (!mediaRecorderFailed) {
                DebugLog.log(context, "engine.forceFinish: MediaRecorder finalized — saving file")
                finishAndNotify(null)
            } else {
                finishAndNotify(context.getString(R.string.recording_interrupted))
            }
            return
        }
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        finishAndNotify(context.getString(R.string.recording_interrupted))
    }

    private fun stopAudioRecordBounded() {
        val record = audioRecord ?: return
        val worker = Thread({
            try {
                record.stop()
            } catch (e: Exception) {
                Log.w(TAG, "audioRecord.stop() failed", e)
            }
        }, "zrec-audio-stop")
        try {
            worker.start()
            worker.join(AUDIO_STOP_TIMEOUT_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ------------------------------------------------------------------ setup

    private var tempFile: File? = null

    private fun createOutput() {
        // Write to a private app file (native POSIX) and copy to MediaStore only
        // at the end. The MediaStore FUSE/FD corrupts finalization on this device.
        val file = File(context.cacheDir, "zrec_${System.currentTimeMillis()}.tmp.mp4")
        tempFile = file
        outputName = "Zrec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        // READ_WRITE (not write-only): MediaRecorder seeks back to the start of
        // the file to close the MP4 (moov) and fails with "Unable to initialize
        // media recorder" on a write-only fd — MediaMuxer tolerates it, it doesn't.
        pfd = ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
        )
        // The MediaMuxer is created only on the manual path (video+internal
        // audio), with the fd at offset 0, before anything else writes.
    }

    /**
     * MediaRecorder backend (video only, no internal audio): last-resort path
     * used when the manual encoder setup fails.
     */
    private fun startMediaRecorder() {
        val (encW, encH, codecName) = resolveVideoTarget()
        val videoBitrate = clampBitrate(settings.videoBitrate.bps, codecName)
        DebugLog.log(context, "engine.startMediaRecorder: ${encW}x${encH} bitrate=$videoBitrate")
        val rec = MediaRecorder(context)
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)

        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setVideoSize(encW, encH)
        rec.setVideoFrameRate(settings.frameRate.fps)
        rec.setVideoEncodingBitRate(videoBitrate)

        // By path (not by fd): MediaRecorder opens its own fd; passing the
        // ParcelFileDescriptor's FileDescriptor made native prepare() fail
        // with "Unable to initialize media recorder" on this device.
        rec.setOutputFile(tempFile!!.absolutePath)
        rec.prepare()
        usingMediaRecorder = true
        // Same semantics as the manual path: capture starts only when the first
        // frame arrives. With no sample callback, detect it via the temp file
        // growth (MediaRecorder only writes when frames arrive).
        startCaptureStartWatchdog()
        virtualDisplay = projection.createVirtualDisplay(
            "ZrecCapture",
            encW,
            encH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            rec.surface,
            /* callback = */ null,
            /* handler = */ null,
        )
        rec.start()
        recorder = rec
    }

    /**
     * Watches the temp file until the first byte is written (MediaRecorder's
     * first frame). Safety timeout: with no detection, assume capture started.
     */
    private fun startCaptureStartWatchdog() {
        Thread({
            val deadline = System.currentTimeMillis() + CAPTURE_START_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val size = runCatching { tempFile?.length() ?: 0L }.getOrDefault(0L)
                if (size >= CAPTURE_START_MIN_BYTES) break
                try {
                    Thread.sleep(CAPTURE_START_POLL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            notifyFirstFrame()
        }, "zrec-capture-start").start()
    }

    private fun stopMediaRecorder() {
        // Correct order: stop MediaRecorder BEFORE releasing the VirtualDisplay.
        // Releasing the surface first can invalidate the recorder's input
        // surface and make stop() fail on some ROMs (file dropped for no reason).
        val rec = recorder
        if (rec != null) {
            try {
                rec.stop()
                DebugLog.log(context, "MediaRecorder.stop ok")
            } catch (e: Exception) {
                DebugLog.log(context, "MediaRecorder.stop FALHOU: $e")
                Log.w(TAG, "MediaRecorder.stop failed", e)
                mediaRecorderFailed = true
            }
            try {
                rec.reset()
            } catch (_: Exception) {
            }
            rec.release()
            recorder = null
        }
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.w(TAG, "virtualDisplay.release() failed", e)
        }
        virtualDisplay = null
    }

    private fun setupVideo() {
        val (encW, encH, codecName) = resolveVideoTarget()
        DebugLog.log(context, "engine.setupVideo: ${encW}x${encH} via ${codecName ?: "default"}")
        codecName?.let { name ->
            runCatching {
                val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .firstOrNull { it.name == name }
                val caps = info?.getCapabilitiesForType(MIME_VIDEO)
                DebugLog.log(
                    context,
                    "engine.caps($name): colorFormats=${caps?.colorFormats?.joinToString()} profileLevels=${caps?.profileLevels?.joinToString { "P${it.profile}/L${it.level}" }}",
                )
            }
        }
        val videoBitrate = clampBitrate(settings.videoBitrate.bps, codecName)
        val format = MediaFormat.createVideoFormat(MIME_VIDEO, encW, encH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, settings.frameRate.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, settings.iFrameInterval.seconds)
        }
        DebugLog.log(
            context,
            "engine.setupVideo: formato ${encW}x${encH} bitrate=$videoBitrate fps=${settings.frameRate.fps} iFrame=${settings.iFrameInterval.seconds}s",
        )
        val encoder = if (codecName != null) {
            MediaCodec.createByCodecName(codecName)
        } else {
            MediaCodec.createEncoderByType(MIME_VIDEO)
        }
        DebugLog.log(context, "engine.setupVideo: encoder ${encoder.name} criado")
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        DebugLog.log(context, "engine.setupVideo: encoder configurado (surface=$encW x $encH)")
        val inputSurface = encoder.createInputSurface()
        DebugLog.log(context, "engine.setupVideo: inputSurface criada")
        // The VirtualDisplay reflects the axis chosen in Settings; content that
        // does not fit the axis is fitted by the system with black bars
        // (letterbox), never rotated or distorted.
        virtualDisplay = projection.createVirtualDisplay(
            "ZrecCapture",
            encW,
            encH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface,
            /* callback = */ null,
            /* handler = */ null,
        )
        DebugLog.log(context, "engine.setupVideo: virtualDisplay criada (${encW}x${encH})")
        encoder.start()
        DebugLog.log(context, "engine.setupVideo: encoder started")
        videoEncoder = encoder
    }

    /**
     * Picks the size and H.264 encoder compatible with the device.
     * Applies the Settings resolution cap first (longest video side), then the
     * encoder size limit (e.g. 1088 on goldfish): if neither the native nor
     * the capped size fits, shrinks keeping the aspect ratio.
     */
    private fun resolveVideoTarget(): Triple<Int, Int, String?> {
        // Base: size chosen by Orientation (screen as-is / 9:16 / 16:9),
        // reduced by the chosen resolution preset. H.264 encoders require
        // even dimensions — rounds to the NEAREST EVEN.
        fun Int.toEven(): Int = (this + this % 2).coerceAtLeast(2)
        val (forcedW, forcedH) = outputAxes()
        var baseW = forcedW
        var baseH = forcedH
        settings.videoResolution.maxLongSide?.let { cap ->
            val longSide = maxOf(baseW, baseH)
            if (longSide > cap) {
                val scale = cap.toFloat() / longSide
                baseW = (baseW * scale).toInt().toEven()
                baseH = (baseH * scale).toInt().toEven()
                DebugLog.log(
                    context,
                    "engine.resolveVideoTarget: preset ${settings.videoResolution} — alvo ${forcedW}x${forcedH} -> ${baseW}x${baseH}",
                )
            }
        }

        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val encoder = list.codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MIME_VIDEO, ignoreCase = true) }
        } ?: return Triple(baseW, baseH, null)

        val capabilities = runCatching {
            encoder.getCapabilitiesForType(MIME_VIDEO).videoCapabilities
        }.getOrNull() ?: return Triple(baseW, baseH, encoder.name)

        if (capabilities.isSizeSupported(baseW, baseH)) {
            return Triple(baseW, baseH, encoder.name)
        }
        // Shrink keeping the aspect ratio until the size fits the encoder limits.
        val maxW = capabilities.supportedWidths.upper
        val maxH = capabilities.supportedHeights.upper
        var w = baseW
        var h = baseH
        val scale = minOf(1f, maxW.toFloat() / baseW, maxH.toFloat() / baseH)
        if (scale < 1f) {
            w = (baseW * scale).toInt().toEven()
            h = (baseH * scale).toInt().toEven()
        }
        // Ensure even (H.264 encoders require 2x2) and try to fit the limits.
        while (!capabilities.isSizeSupported(w, h) && w >= 16 && h >= 16) {
            w -= 32
            h -= 32
            w = w and 0x7FFFFFFE
            h = h and 0x7FFFFFFE
        }
        DebugLog.log(context, "engine.resolveVideoTarget: nativo ${width}x${height} -> encoder ${w}x${h} (limite ${maxW}x${maxH})")
        return Triple(w, h, encoder.name)
    }

    /**
     * Clamps the chosen bitrate to the encoder's real capabilities, so that
     * "Max" on a device with a lower cap does not make configure() throw.
     */
    private fun clampBitrate(requested: Int, codecName: String?): Int {
        if (codecName == null) return requested
        return runCatching {
            val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .firstOrNull { it.name == codecName }
            val range = info?.getCapabilitiesForType(MIME_VIDEO)?.videoCapabilities?.bitrateRange
            if (range != null) requested.coerceIn(range.lower, range.upper) else requested
        }.getOrElse { requested }
    }

    private fun setupAudio() {
        val attempts = buildAttempts()

        var record: AudioRecord? = null
        var chosen: Attempt? = null
        var lastError: Throwable? = null
        for (attempt in attempts) {
            try {
                val candidate = buildPlaybackRecord(attempt)
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    candidate.startRecording()
                    record = candidate
                    chosen = attempt
                    DebugLog.log(context, "setupAudio: OK com [${attempt.label}]")
                    break
                }
                DebugLog.log(context, "setupAudio: attempt [${attempt.label}] state=${candidate.state}")
                candidate.release()
            } catch (t: Throwable) {
                lastError = t
                DebugLog.log(context, "setupAudio: attempt [${attempt.label}] failed: $t")
            }
        }
        if (record == null || chosen == null) {
            throw IOException(
                "Internal audio unavailable on this device (audio policy refused the capture)",
                lastError,
            )
        }
        audioRecord = record
        audioSampleRate = chosen.sampleRate
        audioChannelMask = chosen.channelMask

        // Encoder configured with the SAME sample rate/channels as the acquired capture.
        val channelCount = if (chosen.channelMask == AudioFormat.CHANNEL_IN_MONO) 1 else 2
        val format = MediaFormat.createAudioFormat(MIME_AUDIO, chosen.sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, settings.audioBitrate.bps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_AUDIO_INPUT_SIZE)
        }
        val encoder = MediaCodec.createEncoderByType(MIME_AUDIO)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        audioEncoder = encoder
    }

    /**
     * Builds capture attempts in order: the Settings preference first, then
     * alternative combinations, always starting from the broad usage set and,
     * finally, reduced subsets. No combination uses the microphone.
     */
    private fun buildAttempts(): List<Attempt> {
        fun rateLabel(rate: Int) = if (rate == 44_100) "44.1k" else "${rate / 1000}k"
        fun channelLabel(mask: Int) = if (mask == AUDIO_CHANNEL_MASK) "stereo" else "mono"
        val preferredRate = settings.audioSampleRate.hz
        val rates = listOf(preferredRate) + listOf(48_000, 44_100).filter { it != preferredRate }
        val preferredMask = if (settings.audioChannels == AudioChannels.MONO) {
            AudioFormat.CHANNEL_IN_MONO
        } else {
            AUDIO_CHANNEL_MASK
        }
        val otherMask = if (preferredMask == AUDIO_CHANNEL_MASK) {
            AudioFormat.CHANNEL_IN_MONO
        } else {
            AUDIO_CHANNEL_MASK
        }
        val masks = listOf(preferredMask, otherMask)
        val attempts = mutableListOf<Attempt>()
        for (rate in rates) {
            for (mask in masks) {
                attempts += Attempt(
                    rate,
                    mask,
                    listOf(1, 2, 3),
                    "media+game+unknown ${channelLabel(mask)} ${rateLabel(rate)}",
                )
            }
        }
        // Reduced usage only for the preferred combination (extra compatibility).
        attempts += Attempt(preferredRate, preferredMask, listOf(1), "media ${channelLabel(preferredMask)} ${rateLabel(preferredRate)}")
        attempts += Attempt(preferredRate, preferredMask, listOf(1, 2), "media+game ${channelLabel(preferredMask)} ${rateLabel(preferredRate)}")
        attempts += Attempt(preferredRate, otherMask, listOf(1), "media ${channelLabel(otherMask)} ${rateLabel(preferredRate)}")
        return attempts
    }

    private fun buildPlaybackRecord(attempt: Attempt): AudioRecord {
        val usages = attempt.usages.map { usage ->
            when (usage) {
                1 -> AudioAttributes.USAGE_MEDIA
                2 -> AudioAttributes.USAGE_GAME
                else -> AudioAttributes.USAGE_UNKNOWN
            }
        }
        val captureBuilder = AudioPlaybackCaptureConfiguration.Builder(projection)
        usages.forEach { captureBuilder.addMatchingUsage(it) }
        val captureConfig = captureBuilder.build()

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(attempt.sampleRate)
            .setChannelMask(attempt.channelMask)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(attempt.sampleRate, attempt.channelMask, AudioFormat.ENCODING_PCM_16BIT)
        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(maxOf(minBuffer, MIN_AUDIO_BUFFER_BYTES) * BUFFER_MULTIPLIER)
            .build()
    }

    private data class Attempt(
        val sampleRate: Int,
        val channelMask: Int,
        val usages: List<Int>,
        val label: String,
    )

    // ------------------------------------------------------------- pump loops

    /** Feeds the AAC encoder from the playback-capture AudioRecord. */
    private fun feedAudio() {
        val record = audioRecord ?: return
        val encoder = audioEncoder ?: return
        val buffer = ByteArray(AUDIO_CHUNK_BYTES)
        val bytesPerFrame = (if (audioChannelMask == AudioFormat.CHANNEL_IN_MONO) 1 else 2) * 2
        var queuedFrames = 0L
        try {
            while (!stopRequested) {
                val read = record.read(buffer, 0, buffer.size)
                if (read <= 0) {
                    // Blocked read or transient error; stopping the recorder unblocks it and the loop exits.
                    Thread.sleep(POLL_SLEEP_MS)
                    continue
                }
                val index = encoder.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
                if (index >= 0) {
                    val input = encoder.getInputBuffer(index)
                    if (input != null) {
                        input.clear()
                        input.put(buffer, 0, read)
                        val pts = queuedFrames * MICROS_PER_SECOND / audioSampleRate
                        encoder.queueInputBuffer(index, 0, read, pts, 0)
                        queuedFrames += read / bytesPerFrame
                    }
                }
                // If the encoder is busy, the chunk is dropped and the PCM clock
                // does not advance: audio stays in sync with A/V, no partial-frame corruption.
            }
            val index = encoder.dequeueInputBuffer(EOS_INPUT_TIMEOUT_US)
            if (index >= 0) {
                val pts = queuedFrames * MICROS_PER_SECOND / audioSampleRate
                encoder.queueInputBuffer(index, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failure in the audio feed loop", t)
        }
    }

    /** true when the graceful post-stop drain deadline has expired. */
    private fun drainDeadlineExpired(): Boolean {
        val started = stopRequestedAtMs
        return started > 0 && System.currentTimeMillis() - started >= DRAIN_STOP_DEADLINE_MS
    }

    private fun drainVideo() {
        val encoder = videoEncoder ?: return
        val info = MediaCodec.BufferInfo()
        try {
            outer@
            while (true) {
                when (val index = encoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        addTrackLocked { current ->
                            videoTrack = current.addTrack(encoder.outputFormat)
                        }
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (stopRequested && drainDeadlineExpired()) break@outer
                    }
                    else -> {
                        if (index >= 0) {
                            val buffer = encoder.getOutputBuffer(index)
                            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (buffer != null && !isConfig && info.size > 0) {
                                val pts = monotonicVideoPtsUs(info.presentationTimeUs)
                                if (DebugLog.enabled && samplesWrittenVideo + samplesDropped < 8) {
                                    DebugLog.log(
                                        context,
                                        "drainVideo: sample#$samplesWrittenVideo pts=$pts flags=${info.flags} size=${info.size} track=$videoTrack",
                                    )
                                }
                                try {
                                    writeSample(buffer, info, videoTrack, pts)
                                    // First VIDEO frame: screen capture has actually
                                    // started (audio may write earlier in single-app mode).
                                    notifyFirstFrame()
                                } catch (t: Throwable) {
                                    samplesDropped++
                                    if (samplesDropped <= 5) {
                                        DebugLog.log(
                                            context,
                                            "drainVideo: writeSample FALHA#$samplesDropped pts=$pts flags=${info.flags} size=${info.size} track=$videoTrack: $t",
                                        )
                                    }
                                }
                            }
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            encoder.releaseOutputBuffer(index, false)
                            if (eos) {
                                DebugLog.log(context, "drain: EOS recebido")
                                break@outer
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failure in the video loop", t)
            DebugLog.log(context, "drainVideo fatal exception: $t")
        }
    }

    private fun drainAudio() {
        val encoder = audioEncoder ?: return
        val info = MediaCodec.BufferInfo()
        try {
            outer@
            while (true) {
                when (val index = encoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        addTrackLocked { current ->
                            audioTrack = current.addTrack(encoder.outputFormat)
                        }
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (stopRequested && drainDeadlineExpired()) break@outer
                    }
                    else -> {
                        if (index >= 0) {
                            val buffer = encoder.getOutputBuffer(index)
                            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (buffer != null && !isConfig && info.size > 0) {
                                val pts = monotonicAudioPtsUs(info.presentationTimeUs)
                                try {
                                    writeSample(buffer, info, audioTrack, pts)
                                } catch (t: Throwable) {
                                    samplesDropped++
                                    if (samplesDropped <= 3) {
                                        DebugLog.log(context, "drainAudio: writeSample failed: $t")
                                    }
                                }
                            }
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            encoder.releaseOutputBuffer(index, false)
                            if (eos) {
                                DebugLog.log(context, "drain: EOS recebido")
                                break@outer
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failure in the audio loop", t)
            DebugLog.log(context, "drainAudio fatal exception: $t")
        }
    }

    private inline fun addTrackLocked(block: (MediaMuxer) -> Unit) {
        synchronized(muxerLock) {
            val current = muxer ?: return
            block(current)
            val audioReady = !audioCaptured || audioTrack >= 0
            if (!muxerStarted && videoTrack >= 0 && audioReady) {
                // The rotation matrix (Settings → Orientation) is set before
                // start(); with unrotated pixels, the player applies the matrix when displaying.
                current.start()
                muxerStarted = true
                DebugLog.log(context, "MediaMuxer started videoTrack=$videoTrack audioTrack=$audioTrack audio=$audioCaptured")
            }
        }
    }

    /** Video PTS: encoder PTS (monotonic with Baseline profile) minus the 1st frame's PTS, clamped. */
    private var videoBasePtsUs = -1L

    private fun monotonicVideoPtsUs(rawPtsUs: Long): Long {
        if (videoBasePtsUs < 0) videoBasePtsUs = rawPtsUs
        var pts = rawPtsUs - videoBasePtsUs
        if (pts < 0) pts = 0
        val last = lastVideoPtsUs
        if (last >= 0 && pts <= last) pts = last + 1
        lastVideoPtsUs = pts
        return pts
    }

    private var audioBasePtsUs = -1L

    /** Audio PTS: encoder PTS minus the 1st audio frame's PTS, monotonic-clamped. */
    private fun monotonicAudioPtsUs(rawPtsUs: Long): Long {
        if (audioBasePtsUs < 0) audioBasePtsUs = rawPtsUs
        var pts = (rawPtsUs - audioBasePtsUs).coerceAtLeast(0)
        val last = lastAudioPtsUs
        if (last >= 0 && pts <= last) pts = last + 1
        lastAudioPtsUs = pts
        return pts
    }

    private fun writeSample(buffer: java.nio.ByteBuffer, source: MediaCodec.BufferInfo, track: Int, ptsUs: Long) {
        synchronized(muxerLock) {
            if (!muxerStarted || track < 0 || ptsUs < 0) return
            val info = MediaCodec.BufferInfo().apply {
                offset = 0
                size = source.size
                presentationTimeUs = ptsUs
                flags = source.flags
            }
            buffer.position(source.offset)
            buffer.limit(source.offset + source.size)
            muxer!!.writeSampleData(track, buffer, info)
            if (track == videoTrack) samplesWrittenVideo++ else samplesWrittenAudio++
        }
    }

    // ------------------------------------------------------------ teardown

    /** Finishes or discards the pending file and notifies the caller. Always releases everything. */
    private fun finishAndNotify(error: String?) {
        synchronized(finishLock) {
            if (finishStarted) return
            finishStarted = true
        }

        var failure = error
        if (failure == null) {
            // With no muxed frame, the MP4 would come out empty/corrupt: discard it.
            if (!usingMediaRecorder) {
                val started = synchronized(muxerLock) { muxerStarted }
                if (!started) failure = context.getString(R.string.no_media_captured)
            } else if (mediaRecorderFailed) {
                failure = context.getString(R.string.no_media_captured)
            }
        }
        DebugLog.log(
            context,
            "engine.finishAndNotify failure=$failure muxerStarted=${synchronized(muxerLock) { muxerStarted }}",
        )

        // ---------------------------------------------------- step 1: finalize and close
        virtualDisplay?.release()
        virtualDisplay = null
        videoEncoder?.let { encoder ->
            try { encoder.stop() } catch (_: Exception) {}
            encoder.release()
        }
        videoEncoder = null
        audioEncoder?.let { encoder ->
            try { encoder.stop() } catch (_: Exception) {}
            encoder.release()
        }
        audioEncoder = null
        audioRecord?.release()
        audioRecord = null

        synchronized(muxerLock) {
            val current = muxer
            muxer = null
            muxerStarted = false
            videoTrack = -1
            audioTrack = -1
            DebugLog.log(
                context,
                "finishAndNotify: samples video=$samplesWrittenVideo audio=$samplesWrittenAudio drops=$samplesDropped failure=$failure",
            )
            if (current != null) {
                if (failure == null) {
                    try {
                        current.stop()
                        DebugLog.log(context, "MediaMuxer.stop ok")
                    } catch (e: Exception) {
                        Log.w(TAG, "MediaMuxer.stop failed", e)
                        DebugLog.log(context, "MediaMuxer.stop FALHOU: $e")
                        failure = context.getString(R.string.mp4_finalize_failed)
                    }
                }
                current.release()
            }
        }

        try { pfd?.close() } catch (_: Exception) {}
        pfd = null

        // --------------------------------- step 2: copy the temp file to MediaStore
        val nameForCallback = outputName
        val temp = tempFile
        val uriForCallback: Uri?
        if (failure == null && temp != null && nameForCallback != null) {
            val uri = saveToMediaStore(temp, nameForCallback)
            if (uri != null) {
                uriForCallback = uri
            } else {
                failure = context.getString(R.string.gallery_save_failed)
                uriForCallback = null
            }
        } else {
            uriForCallback = null
        }

        // ----------------------------------------------- step 3: clean up everything
        temp?.let { try { it.delete() } catch (_: Exception) {} }
        tempFile = null
        outputName = null

        try {
            onFinished?.invoke(uriForCallback, failure, nameForCallback)
        } catch (t: Throwable) {
            Log.e(TAG, "onFinished threw", t)
        }
    }

    private fun saveToMediaStore(file: File, name: String): Uri? {
        val resolver = contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            // Saved to Movies/Zrec so it shows up in galleries, with no storage permission.
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Zrec")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: run {
            DebugLog.log(context, "saveToMediaStore: insert retornou null")
            return null
        }
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
            } ?: throw IOException(context.getString(R.string.output_open_failed))
            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            // Without this, the row keeps DURATION=0: copying into MediaStore via
            // openOutputStream does not trigger metadata extraction. Scanning
            // the file (and waiting) makes the scanner fill duration/resolution
            // before the list reloads. Runs on the stop thread — never main.
            scanIntoMediaStore(name)
            // The displayed duration comes from the mvhd header on query
            // (see Recordings): the MediaStore DURATION column is not always
            // filled for copy-published files (the scan above helps galleries).
            DebugLog.log(context, "saveToMediaStore ok uri=$uri size=${file.length()}")
            uri
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao salvar no MediaStore", e)
            DebugLog.log(context, "saveToMediaStore failed: $e")
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            null
        }
    }

    /** Scans the already-published MP4 so MediaStore extracts duration etc. */
    private fun scanIntoMediaStore(name: String) {
        try {
            val path = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "Zrec/$name",
            ).absolutePath
            val latch = CountDownLatch(1)
            MediaScannerConnection.scanFile(context, arrayOf(path), null) { _, _ -> latch.countDown() }
            if (!latch.await(5, TimeUnit.SECONDS)) {
                DebugLog.log(context, "scanIntoMediaStore: timeout esperando scan de $name")
            }
        } catch (t: Throwable) {
            DebugLog.log(context, "scanIntoMediaStore failed: $t")
        }
    }

    companion object {
        private const val TAG = "Zrec"

        private const val MIME_VIDEO = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MIME_AUDIO = MediaFormat.MIMETYPE_AUDIO_AAC

        private const val AUDIO_CHANNEL_MASK = AudioFormat.CHANNEL_IN_STEREO
        private const val AUDIO_CHUNK_BYTES = 4_096
        private const val MIN_AUDIO_BUFFER_BYTES = 4_096
        private const val BUFFER_MULTIPLIER = 4
        private const val MAX_AUDIO_INPUT_SIZE = 16 * 1024

        private const val MICROS_PER_SECOND = 1_000_000L
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val INPUT_DEQUEUE_TIMEOUT_US = 10_000L
        private const val EOS_INPUT_TIMEOUT_US = 1_000_000L
        private const val POLL_SLEEP_MS = 2L
        private const val FEED_JOIN_TIMEOUT_MS = 5_000L
        private const val DRAIN_JOIN_TIMEOUT_MS = 8_000L
        private const val AUDIO_STOP_TIMEOUT_MS = 1_500L
        /** Max polling time with no output after stop before force-draining. */
        private const val DRAIN_STOP_DEADLINE_MS = 8_000L

        /** First-frame detection on the MediaRecorder path (temp file growth). */
        private const val CAPTURE_START_MIN_BYTES = 4_096L
        private const val CAPTURE_START_POLL_MS = 150L
        private const val CAPTURE_START_TIMEOUT_MS = 10_000L
        private const val COPY_BUFFER_BYTES = 256 * 1024
    }
}
