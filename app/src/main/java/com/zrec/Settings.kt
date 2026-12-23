package com.zrec

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * All Zrec settings, persisted in SharedPreferences.
 * Defaults preserve the app's original behavior (automatic 1080p,
 * 8 Mbps, 30 fps, 128 kbps stereo 48 kHz, screen on, no rotation lock).
 */

/** Maximum recording resolution (applied to the video's longest side). */
enum class VideoResolution(val maxLongSide: Int?) {
    NATIVE(null),
    P1080(1920),
    P720(1280),
    P480(854),
}

/** H.264 video bitrate ("quality"). */
enum class VideoBitrate(val bps: Int) {
    LOW(4_000_000),
    MEDIUM(8_000_000),
    HIGH(12_000_000),
    MAX(20_000_000),
}

enum class FrameRate(val fps: Int) {
    F24(24),
    F30(30),
    F60(60),
}

/**
 * Recorded-video orientation. Automatic follows the screen (portrait records
 * portrait, landscape records landscape). Forced Portrait/Landscape force the
 * FILE format (9:16 or 16:9). Pixels are NEVER rotated or distorted: the
 * system mirror fits the content into the axis with black bars
 * (letterbox/pillarbox) when it does not fit \u2014 the video stays as the
 * screen is, always upright.
 */
enum class VideoOrientation {
    AUTO,
    PORTRAIT,
    LANDSCAPE,
}

enum class IFrameInterval(val seconds: Int) {
    S1(1),
    S2(2),
    S5(5),
}

enum class AudioBitrate(val bps: Int) {
    KBPS_96(96_000),
    KBPS_128(128_000),
    KBPS_192(192_000),
    KBPS_256(256_000),
}

enum class AudioChannels {
    STEREO,
    MONO,
}

enum class AudioSampleRate(val hz: Int) {
    RATE_48(48_000),
    RATE_44(44_100),
}

/** App UI language. */
enum class AppLanguage {
    EN,
    PT_BR;

    /** Corresponding locale. */
    fun toLocale(): Locale = when (this) {
        EN -> Locale.ENGLISH
        PT_BR -> Locale("pt", "BR")
    }

    fun label(context: Context): String = when (this) {
        EN -> context.getString(R.string.language_english)
        PT_BR -> context.getString(R.string.language_portuguese)
    }
}

data class ZrecSettings(
    // ------------------------------------------------------------- video
    val videoResolution: VideoResolution = VideoResolution.NATIVE,
    val videoBitrate: VideoBitrate = VideoBitrate.MEDIUM,
    val frameRate: FrameRate = FrameRate.F30,
    val orientation: VideoOrientation = VideoOrientation.AUTO,
    val iFrameInterval: IFrameInterval = IFrameInterval.S2,
    // ------------------------------------------------------------- audio
    /** If disabled, internal audio is not captured (video comes out silent, no warning). */
    val audioInternal: Boolean = true,
    val audioBitrate: AudioBitrate = AudioBitrate.KBPS_128,
    val audioChannels: AudioChannels = AudioChannels.STEREO,
    val audioSampleRate: AudioSampleRate = AudioSampleRate.RATE_48,
    // ------------------------------------------------------------- general
    /** UI language. Default: English. */
    val language: AppLanguage = AppLanguage.EN,
    /** Keeps the screen on while recording (recommended: avoids Android 15 auto-stop). */
    val keepScreenOn: Boolean = true,
    val vibrateOnRecordActions: Boolean = true,
)

object Settings {

    private const val PREFS = "zrec_settings"

    private const val KEY_RESOLUTION = "video_resolution"
    private const val KEY_VIDEO_BITRATE = "video_bitrate"
    private const val KEY_FRAME_RATE = "frame_rate"
    private const val KEY_ORIENTATION = "orientation"
    private const val KEY_IFRAME = "i_frame_interval"
    private const val KEY_AUDIO_INTERNAL = "audio_internal"
    private const val KEY_AUDIO_BITRATE = "audio_bitrate"
    private const val KEY_AUDIO_CHANNELS = "audio_channels"
    private const val KEY_AUDIO_SAMPLE_RATE = "audio_sample_rate"
    private const val KEY_LANGUAGE = "language"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_VIBRATE = "vibrate_on_record_actions"

    private val _state = MutableStateFlow(ZrecSettings())

    /** Current state (always available after [init]; defaults before that). */
    val state: StateFlow<ZrecSettings> = _state.asStateFlow()

    @Volatile
    private var initialized = false

    /** Loads the preferences (idempotent). Call with the applicationContext. */
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        _state.value = load(context.applicationContext)
    }

    /** Synchronous snapshot for the recording pipeline. */
    fun snapshot(): ZrecSettings = _state.value

    /** Applies the transformation, persists the result and notifies the UI. */
    fun update(context: Context, transform: (ZrecSettings) -> ZrecSettings) {
        val next = transform(_state.value)
        _state.value = next
        persist(context.applicationContext, next)
    }

    /** Restores all defaults. */
    fun reset(context: Context) = update(context) { ZrecSettings() }

    /**
     * Applies the language to the context's resources. Must be called in EVERY
     * Activity onCreate: the resource configuration does NOT survive process
     * death, so a cold start must re-apply the locale.
     *
     * Android 13+: uses the system per-app locale ([LocaleManager]); the system
     * applies it and recreates the Activity when it changes. It falls back to
     * the resource override if that API is unavailable.
     *
     * [recreate] = true only when the language changed at runtime (Settings
     * change or reset): the Activity must be recreated to recompose strings.
     * In onCreate, false avoids a recreation loop.
     */
    fun applyLanguage(context: Context, language: AppLanguage, recreate: Boolean) {
        val locale = language.toLocale()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val manager = context.getSystemService(LocaleManager::class.java)
                if (manager != null) {
                    val current = manager.applicationLocales
                    if (current.isEmpty || current[0] != locale) {
                        manager.applicationLocales = LocaleList(locale)
                    }
                    return
                }
            } catch (t: Throwable) {
                DebugLog.log("applyLanguage: LocaleManager unavailable, using resources: $t")
            }
        }
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        @Suppress("DEPRECATION")
        context.resources.updateConfiguration(config, context.resources.displayMetrics)
        if (recreate && context is android.app.Activity) {
            context.recreate()
        }
    }

    // ------------------------------------------------------------------ disk

    private fun load(context: Context): ZrecSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return runCatching {
            ZrecSettings(
                videoResolution = prefs.enumPref(KEY_RESOLUTION, VideoResolution.NATIVE),
                videoBitrate = prefs.enumPref(KEY_VIDEO_BITRATE, VideoBitrate.MEDIUM),
                frameRate = prefs.enumPref(KEY_FRAME_RATE, FrameRate.F30),
                orientation = prefs.enumPref(KEY_ORIENTATION, VideoOrientation.AUTO),
                iFrameInterval = prefs.enumPref(KEY_IFRAME, IFrameInterval.S2),
                audioInternal = prefs.getBoolean(KEY_AUDIO_INTERNAL, true),
                audioBitrate = prefs.enumPref(KEY_AUDIO_BITRATE, AudioBitrate.KBPS_128),
                audioChannels = prefs.enumPref(KEY_AUDIO_CHANNELS, AudioChannels.STEREO),
                audioSampleRate = prefs.enumPref(KEY_AUDIO_SAMPLE_RATE, AudioSampleRate.RATE_48),
                language = prefs.enumPref(KEY_LANGUAGE, AppLanguage.EN),
                keepScreenOn = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true),
                vibrateOnRecordActions = prefs.getBoolean(KEY_VIBRATE, true),
            )
        }.getOrElse { ZrecSettings() }
    }

    private fun persist(context: Context, settings: ZrecSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putString(KEY_RESOLUTION, settings.videoResolution.name)
            putString(KEY_VIDEO_BITRATE, settings.videoBitrate.name)
            putString(KEY_FRAME_RATE, settings.frameRate.name)
            putString(KEY_ORIENTATION, settings.orientation.name)
            putString(KEY_IFRAME, settings.iFrameInterval.name)
            putBoolean(KEY_AUDIO_INTERNAL, settings.audioInternal)
            putString(KEY_AUDIO_BITRATE, settings.audioBitrate.name)
            putString(KEY_AUDIO_CHANNELS, settings.audioChannels.name)
            putString(KEY_AUDIO_SAMPLE_RATE, settings.audioSampleRate.name)
            putString(KEY_LANGUAGE, settings.language.name)
            putBoolean(KEY_KEEP_SCREEN_ON, settings.keepScreenOn)
            putBoolean(KEY_VIBRATE, settings.vibrateOnRecordActions)
            apply()
        }
    }

    /** Parses an enum stored by [name]; unknown/null values fall back to [default]. */
    internal inline fun <reified T : Enum<T>> enumOrDefault(raw: String?, default: T): T {
        if (raw == null) return default
        return enumValues<T>().firstOrNull { it.name == raw } ?: default
    }

    private inline fun <reified T : Enum<T>> android.content.SharedPreferences.enumPref(key: String, default: T): T =
        enumOrDefault(getString(key, null), default)
}
