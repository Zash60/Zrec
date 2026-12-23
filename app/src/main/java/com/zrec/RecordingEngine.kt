package com.zrec

import android.annotation.SuppressLint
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
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

    /** true once the first video frame was written (or the MediaRecorder watchdog fired). */
    private fun isFirstFrameSeen(): Boolean = synchronized(firstFrameLock) { firstFrameSeen }

    private val contentResolver = context.contentResolver

    /** Atomic: stop() may be called from several threads (service, watchdog, emergency path). */
    private val stopRequested = AtomicBoolean(false)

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
    @Volatile
    private var usingMediaRecorder = false
    @Volatile
    private var mediaRecorderFailed = false

    private var videoThread: Thread? = null
    private var audioDrainThread: Thread? = null
    private var audioFeedThread: Thread? = null

    private var samplesWrittenVideo = 0
    private var samplesWrittenAudio = 0
    private var samplesDropped = 0

    /**
     * Shared PTS clock: audio is anchored to CLOCK_MONOTONIC like the video
     * surface timestamps, and both tracks are normalized against the same
     * base (first video frame), preserving the real A/V offset.
     */
    private val ptsClock = PtsClock()

    /** Audio configuration actually in use (may differ from the preferred one). */
    private var audioSampleRate = settings.audioSampleRate.hz
    private var audioChannelMask = if (settings.audioChannels == AudioChannels.MONO) {
        AudioCaptureAttempts.CHANNEL_MASK_MONO
    } else {
        AudioCaptureAttempts.CHANNEL_MASK_STEREO
    }

    /** true when the AAC encoder + playback AudioRecord were created successfully. */
    @Volatile
    private var audioCaptured = false

    /** Samples produced before the muxer starts (audio track not ready yet); guarded by [muxerLock]. */
    private val pendingSamples = ArrayDeque<PendingSample>()
    private var pendingBytes = 0
    /** When the video track was added; 0 = not yet. Guarded by [muxerLock]. */
    private var videoTrackAtMs = 0L

    private data class PendingSample(
        val video: Boolean,
        val data: ByteArray,
        val ptsUs: Long,
        val flags: Int,
    )

    /** Returns true if recording started successfully; false on failure (state already updated via onFinished). */
    fun start(): Boolean {
        DebugLog.log("engine.start enter ${width}x${height}@${densityDpi}dpi " +
                "settings res=${settings.videoResolution} bitrate=${settings.videoBitrate.bps} " +
                "fps=${settings.frameRate.fps} orientation=${settings.orientation} " +
                "iFrame=${settings.iFrameInterval.seconds}s audio=${settings.audioInternal} " +
                "aac=${settings.audioBitrate.bps} ${settings.audioChannels} ${settings.audioSampleRate}",
        )
        return try {
            createOutput()
            DebugLog.log("engine.createOutput ok name=$outputName")
            // Audio first: building the playback-capture AudioRecord is the most
            // fragile part on Xiaomi ROMs. If the device refuses, we fall back to
            // video-only with a clear UI warning (never the microphone).
            // If the user disabled internal audio in Settings, go straight to
            // the video path (no warning: explicit user choice).
            val audioOk = if (settings.audioInternal) {
                try {
                    setupAudio()
                    DebugLog.log("engine.setupAudio ok (record state=${audioRecord?.state})")
                    true
                } catch (t: Throwable) {
                    DebugLog.log("engine.setupAudio unavailable: $t — continuing without internal audio")
                    Log.w(TAG, "Internal audio unavailable; recording video only", t)
                    RecordingState.warn(
                        context.getString(R.string.audio_unavailable_warn)
                    )
                    false
                }
            } else {
                DebugLog.log("engine.setupAudio skipped (internal audio disabled in Settings)")
                false
            }
            audioCaptured = audioOk
            if (audioOk) {
                // Manual path (video + internal audio): create the muxer here, fd at offset 0.
                muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                setupVideo()
                DebugLog.log("engine.setupVideo ok (manual path)")
                videoThread = Thread({ drainVideo() }, "zrec-video-drain").apply { start() }
                if (audioOk) {
                    audioDrainThread = Thread({ drainAudio() }, "zrec-audio-drain").apply { start() }
                    audioFeedThread = Thread({ feedAudio() }, "zrec-audio-feed").apply { start() }
                }
                DebugLog.log("engine threads started (audio=$audioOk)")
            } else {
                // Video-only via the manual path (MediaCodec+MediaMuxer, no audio
                // track): the pipeline already proven with audio. MediaRecorder
                // as primary failed in prepare() ("Unable to initialize media
                // recorder") with both fd and path — it stays only as a last
                // resort if the manual encoder setup fails.
                try {
                    muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    setupVideo()
                    DebugLog.log("engine.setupVideo ok (manual video-only)")
                    videoThread = Thread({ drainVideo() }, "zrec-video-drain").apply { start() }
                    DebugLog.log("engine threads started (audio=false, manual)")
                } catch (t: Throwable) {
                    DebugLog.log("manual video-only failed ($t) — trying MediaRecorder")
                    try { videoEncoder?.release() } catch (_: Exception) {}
                    videoEncoder = null
                    try { virtualDisplay?.release() } catch (_: Exception) {}
                    virtualDisplay = null
                    try { muxer?.release() } catch (_: Exception) {}
                    muxer = null
                    startMediaRecorder()
                    DebugLog.log("MediaRecorder started (video without audio)")
                }
            }
            true
        } catch (t: Throwable) {
            DebugLog.log("engine.start failed: $t")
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
        DebugLog.log("engine.stop enter usingMediaRecorder=$usingMediaRecorder")
        // Atomic check-and-set: concurrent stop() calls (notification action,
        // screen-off receiver, projection callback) must not tear down the
        // encoders/muxer twice while the drain threads are still writing.
        if (!stopRequested.compareAndSet(false, true)) {
            DebugLog.log("engine.stop already requested — returning")
            return
        }
        stopRequestedAtMs = System.currentTimeMillis()
        if (usingMediaRecorder) {
            try {
                stopMediaRecorder()
            } catch (t: Throwable) {
                DebugLog.log("engine.stop exception on the MediaRecorder path: $t")
                Log.e(TAG, "Unexpected error in stop()", t)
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
            DebugLog.log("engine.stop: virtualDisplay released")

            // 2) Stop audio capture with a bound (MIUI can hang this call):
            //    run it on another thread and wait at most 1.5s.
            stopAudioRecordBounded()
            DebugLog.log("engine.stop: audioRecord stopped")

            // 3) EOS on the video encoder.
            try {
                videoEncoder?.signalEndOfInputStream()
            } catch (e: Exception) {
                Log.w(TAG, "signalEndOfInputStream failed", e)
            }
            DebugLog.log("engine.stop: EOS signaled")

            try {
                audioFeedThread?.join(FEED_JOIN_TIMEOUT_MS)
                DebugLog.log("engine.stop: feed join ok")
                videoThread?.join(DRAIN_JOIN_TIMEOUT_MS)
                DebugLog.log("engine.stop: video join ok")
                audioDrainThread?.join(DRAIN_JOIN_TIMEOUT_MS)
                DebugLog.log("engine.stop: audio drain join ok")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        } catch (t: Throwable) {
            DebugLog.log("engine.stop exception: $t")
            Log.e(TAG, "Unexpected error in stop()", t)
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
        DebugLog.log("engine.forceFinish enter usingMediaRecorder=$usingMediaRecorder")
        if (stopRequested.compareAndSet(false, true)) {
            stopRequestedAtMs = System.currentTimeMillis()
        } else if (stopRequestedAtMs == 0L) {
            stopRequestedAtMs = System.currentTimeMillis()
        }
        if (usingMediaRecorder) {
            try {
                stopMediaRecorder()
            } catch (_: Exception) {
            }
            // If MediaRecorder finalized the MP4 correctly, save what was captured.
            if (!mediaRecorderFailed) {
                DebugLog.log("engine.forceFinish: MediaRecorder finalized — saving file")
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
        // Fail fast with a clear message when the cache partition cannot hold
        // the recording: copying to MediaStore at the end needs free space too
        // (the temp file + the published copy coexist briefly).
        val available = runCatching { StatFs(context.cacheDir.absolutePath).availableBytes }
            .getOrDefault(Long.MAX_VALUE)
        if (available < MIN_FREE_BYTES) {
            throw IOException(context.getString(R.string.not_enough_space))
        }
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
        DebugLog.log("engine.startMediaRecorder: ${encW}x${encH} bitrate=$videoBitrate")
        @Suppress("DEPRECATION")
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            MediaRecorder()
        }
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
                DebugLog.log("MediaRecorder.stop ok")
            } catch (e: Exception) {
                DebugLog.log("MediaRecorder.stop FAILED: $e")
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
        DebugLog.log("engine.setupVideo: ${encW}x${encH} via ${codecName ?: "default"}")
        codecName?.let { name ->
            runCatching {
                val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .firstOrNull { it.name == name }
                val caps = info?.getCapabilitiesForType(MIME_VIDEO)
                DebugLog.log("engine.caps($name): colorFormats=${caps?.colorFormats?.joinToString()} profileLevels=${caps?.profileLevels?.joinToString { "P${it.profile}/L${it.level}" }}",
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
        DebugLog.log("engine.setupVideo: format ${encW}x${encH} bitrate=$videoBitrate fps=${settings.frameRate.fps} iFrame=${settings.iFrameInterval.seconds}s")
        val encoder = if (codecName != null) {
            MediaCodec.createByCodecName(codecName)
        } else {
            MediaCodec.createEncoderByType(MIME_VIDEO)
        }
        DebugLog.log("engine.setupVideo: encoder ${encoder.name} created")
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        DebugLog.log("engine.setupVideo: encoder configured (surface=$encW x $encH)")
        val inputSurface = encoder.createInputSurface()
        DebugLog.log("engine.setupVideo: inputSurface created")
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
        DebugLog.log("engine.setupVideo: virtualDisplay created (${encW}x${encH})")
        encoder.start()
        DebugLog.log("engine.setupVideo: encoder started")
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
        // even dimensions — EncoderTargets rounds to the nearest even.
        val (forcedW, forcedH) = EncoderTargets.outputAxes(settings, width, height)
        val (baseW, baseH) = EncoderTargets.applyResolutionCap(forcedW, forcedH, settings.videoResolution)
        if (baseW != forcedW || baseH != forcedH) {
            DebugLog.log("engine.resolveVideoTarget: preset ${settings.videoResolution} — target ${forcedW}x${forcedH} -> ${baseW}x${baseH}")
        }

        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val encoder = list.codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MIME_VIDEO, ignoreCase = true) }
        } ?: return Triple(baseW, baseH, null)

        val capabilities = runCatching {
            encoder.getCapabilitiesForType(MIME_VIDEO).videoCapabilities
        }.getOrNull() ?: return Triple(baseW, baseH, encoder.name)

        val maxW = capabilities.supportedWidths.upper
        val maxH = capabilities.supportedHeights.upper
        val (w, h) = EncoderTargets.fitToEncoder(
            baseW, baseH, maxW, maxH,
            capabilities.widthAlignment, capabilities.heightAlignment,
        ) { cw, ch -> capabilities.isSizeSupported(cw, ch) }
        if (w != baseW || h != baseH) {
            DebugLog.log("engine.resolveVideoTarget: ${baseW}x${baseH} -> encoder ${w}x${h} (limit ${maxW}x${maxH}, align ${capabilities.widthAlignment}x${capabilities.heightAlignment})")
        }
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
            if (range != null) EncoderTargets.clampBitrate(requested, range.lower, range.upper) else requested
        }.getOrElse { requested }
    }

    private fun setupAudio() {
        val attempts = AudioCaptureAttempts.build(settings)

        var record: AudioRecord? = null
        var chosen: AudioCaptureAttempt? = null
        var lastError: Throwable? = null
        for (attempt in attempts) {
            try {
                val candidate = buildPlaybackRecord(attempt)
                if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                    candidate.startRecording()
                    record = candidate
                    chosen = attempt
                    DebugLog.log("setupAudio: OK with [${attempt.label}]")
                    break
                }
                DebugLog.log("setupAudio: attempt [${attempt.label}] state=${candidate.state}")
                candidate.release()
            } catch (t: Throwable) {
                lastError = t
                DebugLog.log("setupAudio: attempt [${attempt.label}] failed: $t")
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
        val channelCount = if (chosen.channelMask == AudioCaptureAttempts.CHANNEL_MASK_MONO) 1 else 2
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

    // RECORD_AUDIO is required by Android to authorize playback capture even
    // though the microphone is never used; MainActivity requests it before start.
    @SuppressLint("MissingPermission")
    private fun buildPlaybackRecord(attempt: AudioCaptureAttempt): AudioRecord {
        val usages = attempt.usages.map { usage ->
            when (usage) {
                AudioCaptureAttempts.USAGE_MEDIA -> AudioAttributes.USAGE_MEDIA
                AudioCaptureAttempts.USAGE_GAME -> AudioAttributes.USAGE_GAME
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

    // ------------------------------------------------------------- pump loops

    /**
     * Feeds the AAC encoder from the playback-capture AudioRecord.
     *
     * Two invariants:
     *  - The PCM clock (queued frames) advances on EVERY chunk we read, even
     *    when the encoder is busy and the chunk is dropped: the dropped audio
     *    becomes a gap at the right position instead of a permanent A/V drift.
     *  - Audio is only queued after the first video frame (firstFrameSeen),
     *    so in "Single app" mode the picker delay does not enter the file as
     *    leading silence and both tracks start together.
     */
    private fun feedAudio() {
        val record = audioRecord ?: return
        val encoder = audioEncoder ?: return
        val buffer = ByteArray(AUDIO_CHUNK_BYTES)
        val bytesPerFrame = (if (audioChannelMask == AudioCaptureAttempts.CHANNEL_MASK_MONO) 1 else 2) * 2
        var queuedFrames = 0L
        // Anchor of the PCM clock in CLOCK_MONOTONIC microseconds (same domain
        // as the video surface timestamps), set on the first queued chunk.
        var anchorUs = -1L
        try {
            while (!stopRequested.get()) {
                val read = record.read(buffer, 0, buffer.size)
                if (read <= 0) {
                    // Blocked read or transient error; stopping the recorder unblocks it and the loop exits.
                    Thread.sleep(POLL_SLEEP_MS)
                    continue
                }
                val frames = read / bytesPerFrame
                if (frames <= 0) continue
                if (!isFirstFrameSeen()) {
                    // Wait for the first video frame: no capture start yet.
                    Thread.sleep(POLL_SLEEP_MS)
                    continue
                }
                if (anchorUs < 0L) {
                    val chunkUs = frames * MICROS_PER_SECOND / audioSampleRate
                    anchorUs = System.nanoTime() / 1000L - chunkUs
                }
                val pts = anchorUs + queuedFrames * MICROS_PER_SECOND / audioSampleRate
                // The clock reflects the captured audio, not what the encoder accepted.
                queuedFrames += frames
                val index = encoder.dequeueInputBuffer(INPUT_DEQUEUE_TIMEOUT_US)
                if (index >= 0) {
                    val input = encoder.getInputBuffer(index)
                    if (input != null) {
                        input.clear()
                        input.put(buffer, 0, read)
                        encoder.queueInputBuffer(index, 0, read, pts, 0)
                    }
                }
                // Encoder busy: the chunk is dropped but queuedFrames already
                // advanced above, so the next chunk gets its real timestamp.
            }
            val index = encoder.dequeueInputBuffer(EOS_INPUT_TIMEOUT_US)
            if (index >= 0) {
                val base = if (anchorUs > 0) anchorUs else System.nanoTime() / 1000L
                val pts = base + queuedFrames * MICROS_PER_SECOND / audioSampleRate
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
                        addVideoTrack(encoder.outputFormat)
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // The audio encoder never announced its format: fall back
                        // to video-only instead of waiting forever and losing the file.
                        maybeStartMuxerWithoutAudio()
                        if (stopRequested.get() && drainDeadlineExpired()) break@outer
                    }
                    else -> {
                        if (index >= 0) {
                            val buffer = encoder.getOutputBuffer(index)
                            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (buffer != null && !isConfig && info.size > 0) {
                                val pts = ptsClock.video(info.presentationTimeUs)
                                if (DebugLog.enabled && samplesWrittenVideo + samplesDropped < 8) {
                                    DebugLog.log("drainVideo: sample#$samplesWrittenVideo pts=$pts flags=${info.flags} size=${info.size} track=$videoTrack")
                                }
                                try {
                                    writeSample(buffer, info, video = true, ptsUs = pts)
                                    // First VIDEO frame: screen capture has actually started.
                                    notifyFirstFrame()
                                } catch (t: Throwable) {
                                    samplesDropped++
                                    if (samplesDropped <= 5) {
                                        DebugLog.log("drainVideo: writeSample FAILED#$samplesDropped pts=$pts flags=${info.flags} size=${info.size} track=$videoTrack: $t")
                                    }
                                }
                            }
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            encoder.releaseOutputBuffer(index, false)
                            if (eos) {
                                DebugLog.log("drain: EOS received")
                                // At EOS the audio track may never have appeared: save the video.
                                maybeStartMuxerWithoutAudio(force = true)
                                break@outer
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failure in the video loop", t)
            DebugLog.log("drainVideo fatal exception: $t")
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
                        addAudioTrack(encoder.outputFormat)
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (stopRequested.get() && drainDeadlineExpired()) break@outer
                    }
                    else -> {
                        if (index >= 0) {
                            val buffer = encoder.getOutputBuffer(index)
                            val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (buffer != null && !isConfig && info.size > 0) {
                                val pts = ptsClock.audio(info.presentationTimeUs)
                                try {
                                    writeSample(buffer, info, video = false, ptsUs = pts)
                                } catch (t: Throwable) {
                                    samplesDropped++
                                    if (samplesDropped <= 3) {
                                        DebugLog.log("drainAudio: writeSample failed: $t")
                                    }
                                }
                            }
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            encoder.releaseOutputBuffer(index, false)
                            if (eos) {
                                DebugLog.log("drain: EOS received")
                                break@outer
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failure in the audio loop", t)
            DebugLog.log("drainAudio fatal exception: $t")
        }
    }

    private fun addVideoTrack(format: MediaFormat) {
        synchronized(muxerLock) {
            val current = muxer ?: return
            if (muxerStarted) {
                DebugLog.log("muxer: ignoring late video track (muxer already started)")
                return
            }
            videoTrack = current.addTrack(format)
            if (videoTrackAtMs == 0L) videoTrackAtMs = System.currentTimeMillis()
            startMuxerIfReadyLocked()
        }
    }

    private fun addAudioTrack(format: MediaFormat) {
        synchronized(muxerLock) {
            val current = muxer ?: return
            if (muxerStarted) {
                // The muxer already started video-only after the wait timeout:
                // adding a track now would throw and drop the audio thread.
                DebugLog.log("muxer: ignoring late audio track (video-only already started)")
                return
            }
            audioTrack = current.addTrack(format)
            startMuxerIfReadyLocked()
        }
    }

    /**
     * Starts the muxer once every expected track is added. The rotation matrix
     * (Settings → Orientation) is set before start(); with unrotated pixels the
     * player applies the matrix when displaying.
     */
    private fun startMuxerIfReadyLocked() {
        val current = muxer ?: return
        if (muxerStarted || videoTrack < 0) return
        val audioReady = !audioCaptured || audioTrack >= 0
        if (!audioReady) return
        current.start()
        muxerStarted = true
        flushPendingLocked(current)
        DebugLog.log("MediaMuxer started videoTrack=$videoTrack audioTrack=$audioTrack audio=$audioCaptured")
    }

    /** Starts the muxer video-only when audio was expected but its track never arrived. */
    private fun maybeStartMuxerWithoutAudio(force: Boolean = false) {
        if (!audioCaptured) return
        synchronized(muxerLock) {
            if (muxerStarted || videoTrack < 0 || audioTrack >= 0) return
            val waitedMs = if (videoTrackAtMs > 0) System.currentTimeMillis() - videoTrackAtMs else 0L
            if (!force && waitedMs < AUDIO_TRACK_WAIT_MS) return
            DebugLog.log("muxer: audio track not ready after ${waitedMs}ms — starting video-only")
            // Audio samples still arriving are dropped; the video is saved.
            audioCaptured = false
            startMuxerIfReadyLocked()
        }
    }

    private fun flushPendingLocked(current: MediaMuxer) {
        if (pendingSamples.isEmpty()) return
        var flushed = 0
        while (pendingSamples.isNotEmpty()) {
            val sample = pendingSamples.removeFirst()
            pendingBytes -= sample.data.size
            val track = if (sample.video) videoTrack else audioTrack
            if (track < 0) continue
            val info = MediaCodec.BufferInfo().apply {
                offset = 0
                size = sample.data.size
                presentationTimeUs = sample.ptsUs
                flags = sample.flags
            }
            current.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
            if (sample.video) samplesWrittenVideo++ else samplesWrittenAudio++
            flushed++
        }
        DebugLog.log("muxer: flushed $flushed buffered sample(s)")
    }

    private fun enqueuePendingLocked(video: Boolean, data: ByteArray, ptsUs: Long, flags: Int) {
        // Bounded queue: keep only the most recent samples instead of growing
        // memory while the muxer cannot start.
        while (pendingBytes + data.size > PENDING_LIMIT_BYTES && pendingSamples.isNotEmpty()) {
            pendingBytes -= pendingSamples.removeFirst().data.size
            samplesDropped++
        }
        pendingSamples.addLast(PendingSample(video, data, ptsUs, flags))
        pendingBytes += data.size
    }

    private fun writeSample(buffer: ByteBuffer, source: MediaCodec.BufferInfo, video: Boolean, ptsUs: Long) {
        synchronized(muxerLock) {
            val current = muxer ?: return
            if (ptsUs < 0) return
            if (!muxerStarted) {
                // Track indices only exist after start(): buffer the sample (flushed
                // on start) instead of silently dropping the first frames while
                // the audio encoder announces its format.
                val data = ByteArray(source.size)
                buffer.position(source.offset)
                buffer.get(data, 0, source.size)
                enqueuePendingLocked(video, data, ptsUs, source.flags)
                return
            }
            val track = if (video) videoTrack else audioTrack
            if (track < 0) return
            val info = MediaCodec.BufferInfo().apply {
                offset = 0
                size = source.size
                presentationTimeUs = ptsUs
                flags = source.flags
            }
            buffer.position(source.offset)
            buffer.limit(source.offset + source.size)
            current.writeSampleData(track, buffer, info)
            if (video) samplesWrittenVideo++ else samplesWrittenAudio++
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
        DebugLog.log("engine.finishAndNotify failure=$failure muxerStarted=${synchronized(muxerLock) { muxerStarted }}",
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
            pendingSamples.clear()
            pendingBytes = 0
            videoTrackAtMs = 0L
            DebugLog.log("finishAndNotify: samples video=$samplesWrittenVideo audio=$samplesWrittenAudio drops=$samplesDropped failure=$failure")
            if (current != null) {
                if (failure == null) {
                    try {
                        current.stop()
                        DebugLog.log("MediaMuxer.stop ok")
                    } catch (e: Exception) {
                        Log.w(TAG, "MediaMuxer.stop failed", e)
                        DebugLog.log("MediaMuxer.stop FAILED: $e")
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
                // Never throw away the finished recording because publishing to
                // MediaStore failed: keep a copy in the app-specific folder and
                // tell the user where it is.
                val keptPath = keepRecoveredCopy(temp, nameForCallback)
                failure = if (keptPath != null) {
                    context.getString(R.string.gallery_save_failed_kept, keptPath)
                } else {
                    context.getString(R.string.gallery_save_failed)
                }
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
            DebugLog.log("saveToMediaStore: insert returned null")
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
            DebugLog.log("saveToMediaStore ok uri=$uri size=${file.length()}")
            uri
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save to MediaStore", e)
            DebugLog.log("saveToMediaStore failed: $e")
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            null
        }
    }

    /**
     * Fallback when publishing to MediaStore fails: keeps the finished MP4 in
     * the app-specific external folder (Android/data/com.zrec/files/Movies) so
     * the recording is not lost, and returns its absolute path.
     */
    private fun keepRecoveredCopy(file: File, name: String): String? {
        return try {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: return null
            if (!dir.exists() && !dir.mkdirs()) return null
            val dest = File(dir, name)
            file.inputStream().use { input ->
                dest.outputStream().use { out -> input.copyTo(out, COPY_BUFFER_BYTES) }
            }
            DebugLog.log("keepRecoveredCopy ok path=${dest.absolutePath} size=${dest.length()}")
            dest.absolutePath
        } catch (t: Throwable) {
            DebugLog.log("keepRecoveredCopy failed: $t")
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
                DebugLog.log("scanIntoMediaStore: timeout waiting for scan of $name")
            }
        } catch (t: Throwable) {
            DebugLog.log("scanIntoMediaStore failed: $t")
        }
    }

    companion object {
        private const val TAG = "Zrec"

        private const val MIME_VIDEO = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MIME_AUDIO = MediaFormat.MIMETYPE_AUDIO_AAC

        private const val AUDIO_CHUNK_BYTES = 4_096
        private const val MIN_AUDIO_BUFFER_BYTES = 4_096
        private const val BUFFER_MULTIPLIER = 4
        private const val MAX_AUDIO_INPUT_SIZE = 16 * 1024

        /** Minimum free space on the cache partition required to start recording. */
        private const val MIN_FREE_BYTES = 128L * 1024 * 1024

        /** Max bytes of samples buffered while waiting for the audio track to be added. */
        private const val PENDING_LIMIT_BYTES = 8 * 1024 * 1024

        /** How long to wait for the audio track before starting the muxer video-only. */
        private const val AUDIO_TRACK_WAIT_MS = 2_000L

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
