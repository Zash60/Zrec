# AGENTS.md — Zrec

Guide for agents (and humans) working in this repository.
Contains only what was verified in the code and project files.

## 1. Project overview

- **Zrec**: Android screen recorder with **internal audio** capture (app, media
  and game sound via `AudioPlaybackCaptureConfiguration`). The microphone is
  never used. Output: a single MP4 in `Movies/Zrec` via MediaStore, visible in
  any gallery app — no storage permission needed.
- Android app in **Kotlin + Jetpack Compose (Material 3)**, dark, edge-to-edge,
  UI strings in English (`values/`, `values-en/`) and Brazilian Portuguese
  (`values-pt-rBR/`). Code comments are in English.
- Single module `:app` (`settings.gradle.kts`, `rootProject.name = "Zrec"`),
  package `com.zrec`. No subpackages, DI, navigation library or layered arch.
- MIT license (`LICENSE`). Remote: `github.com/Zash60/Zrec`, branch `main`.

### Versions pinned in the build (do not invent others)

| Item | Value | Where |
|---|---|---|
| Gradle | wrapper `9.5.1-bin` | `gradle/wrapper/gradle-wrapper.properties` |
| Android Gradle Plugin | `9.1.1` | root `build.gradle.kts` |
| Kotlin (Compose plugin) | `2.2.10` | root `build.gradle.kts` |
| Java | 17 (`source/targetCompatibility`) | `app/build.gradle.kts` |
| compileSdk / targetSdk | 37 · minSdk 29 (Android 10+) | `app/build.gradle.kts` |
| applicationId / version | `com.zrec` · `1.0.2` (`versionCode 2`) | `app/build.gradle.kts` |
| Compose BOM | `androidx.compose:compose-bom:2026.09.00` | `app/build.gradle.kts` |

Dependencies are declared directly in `app/build.gradle.kts` (no version
catalog): `activity-compose:1.13.0`, `core-ktx:1.19.1`,
`lifecycle-runtime-compose:2.11.0`, Compose foundation/ui/material3 +
`material-icons-core` (via BOM), `ui-tooling` in debug only. Repositories:
`google()` + `mavenCentral()`, with `FAIL_ON_PROJECT_REPOS`.

`gradle.properties`: `-Xmx2g`, parallel, caching, `useAndroidX`,
`nonTransitiveRClass`, `org.gradle.java.installations.auto-download=false`
(requires a locally installed JDK/SDK).

## 2. Commands — build, test, lint

```bash
./gradlew assembleDebug        # APK at app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease      # release WITH minify; see signing below
```

- **Tests:** none. There is no `app/src/test/` or `app/src/androidTest/`, nor
  test dependencies — so **there is no valid single-test command** today. Do
  not treat `test`/`lint` as existing verification.
- **Lint/CI:** no `.github/workflows/`, `.gitlab-ci.yml`, detekt/ktlint config
  or `.editorconfig` in the repo. The only available verification is building
  (`assembleDebug`) and testing manually on a device via ADB.
- **Release signing** (optional): read from the `ZREC_KEYSTORE_PATH`,
  `ZREC_KEYSTORE_PASSWORD`, `ZREC_KEY_ALIAS`, `ZREC_KEY_PASSWORD`
  properties/env vars (`app/build.gradle.kts`). Without them, release builds
  come out **unsigned**. Never commit keystores/passwords (`*.keystore`,
  `*.jks` are gitignored); `app/proguard-rules.pro` is nearly empty.
- `local.properties` (just `sdk.dir`) is local and gitignored — recreate it on
  a new machine pointing at the Android SDK instead of versioning it.

## 3. Architecture

Everything lives in `app/src/main/java/com/zrec/` (one file per class/screen):

| File | Responsibility |
|---|---|
| `MainActivity.kt` | Entry point. Initializes `Settings`/`DebugLog`, applies the saved language before composing, requests `RECORD_AUDIO` + `POST_NOTIFICATIONS`, asks for MediaProjection consent and starts the service via `ContextCompat.startForegroundService`. Switches screens with `rememberSaveable` (no Navigation). |
| `RecordingService.kt` | Foreground service of type `mediaProjection`: persistent notification with timer and Stop action, vibration, screen-off/on receiver, `onTimeout` (Android 15+) and orphan temp-file cleanup in `onCreate`. Exposes `ACTION_START`/`ACTION_STOP` and the consent extras. |
| `RecordingEngine.kt` | Capture pipeline (~1100 lines): `MediaProjection → VirtualDisplay → MediaCodec H.264 (surface)` + `AudioPlaybackCapture → AudioRecord → MediaCodec AAC → MediaMuxer`. Callbacks `onFinished` and `onFirstFrame` (see §5). Video-only recordings use the same manual pipe without the audio track; `MediaRecorder` is only a last resort. |
| `RecordingState.kt` | Global UI state in an `object` + `StateFlow<RecordingUiState>` (`started/failed/warn/finished/refresh…`). |
| `Settings.kt` | `object Settings` over **SharedPreferences** (`zrec_settings`, exposed as `StateFlow<ZrecSettings>`). Enums for resolution/bitrate/fps/orientation/audio/language; `init/snapshot/update/reset/applyLanguage` always take a `Context`. |
| `RecorderScreen.kt` | Main screen: record/stop button, timer and recordings list (play, share, delete). Single scrollable `LazyColumn` so landscape (short height) can reach the list. |
| `SettingsScreen.kt` | Settings screen; changes apply to the **next** recording, never to one in progress. Audio sub-options are disabled while internal audio is off. |
| `Recordings.kt` | MediaStore query in `Movies/Zrec%` (newest first): `RecordingInfo(id, uri, name, size, duration, dateAdded)`. Duration falls back to the MP4 `mvhd` header (muxer track durations can be 0) and then to `MediaMetadataRetriever`. |
| `DebugLog.kt` | Persistent log in **debug builds only** (`BuildConfig.DEBUG`): `Download/zrec-log.txt` via MediaStore; read with `adb shell cat /sdcard/Download/zrec-log.txt`. Never throws; no-op in release. |
| `ZrecTheme.kt` | Fixed dark Material 3 theme (primary `#E5484D`). |

Resources: `AndroidManifest.xml` (permissions `RECORD_AUDIO`, `VIBRATE`,
`FOREGROUND_SERVICE(_MEDIA_PROJECTION)`, `POST_NOTIFICATIONS`; activity
`singleTask`, service `exported=false`), `res/values*/strings.xml`,
`res/values/themes.xml` (just `windowBackground`), launcher drawables.
Reference screenshots in `docs/screenshots/`.

Recording flow:

```
MainActivity ──consent──► RecordingService.startForeground(mediaProjection)
             ──► getMediaProjection ──► RecordingEngine(audio → video → muxer)
             ──stop──► engine.stop() (own thread) ──► temp file ──► MediaStore
```

## 4. Conventions observed in the code

- **Comments and log messages in English**, identifiers in English. Comment
  the *why* of non-obvious decisions (several in `RecordingEngine`/
  `RecordingService` explain device/Android quirks).
- Flat code in `com.zrec`: `object` singletons for state (`Settings`,
  `RecordingState`, `Recordings`, `DebugLog`) exposed via `StateFlow`;
  Compose with `collectAsStateWithLifecycle`, `stringResource` and `Scaffold`
  + `consumeWindowInsets` (edge-to-edge, always-dark system bars).
- UI texts in `res/values/strings.xml` (+ mirrors `values-en/` and
  `values-pt-rBR/`): when adding a string, add it to **all three** files.
- Capture errors become localized messages (`R.string.*`) shown in the UI via
  `RecordingState.failed/warn`, not silent crashes; stop paths call
  `onFinished` even on unexpected exceptions.
- Debug logging must go through `DebugLog.log(context, …)` (no-op in release),
  not loose `Log` — `Log` appears only for isolated failures.
- Commits: short, imperative, often prefixed (`fix:`, `docs:`, `build:`,
  `gitignore:`), e.g. `fix: correct language handling, recording timer, and
  settings layout`. Single branch `main`.

## 5. Known caveats and pitfalls

- **`minSdk 29` is structural:** below Android 10 there is no internal-audio
  capture. Do not lower it without removing that feature.
- **`RECORD_AUDIO` is required by Android** to authorize playback capture,
  even though the microphone is never used — do not "fix" this or request a
  separate microphone permission.
- **Never use the microphone as a fallback.** If the device refuses the
  playback `AudioRecord` (common on Xiaomi ROMs, see engine comments), the app
  records **video only** (manual pipeline, no audio track) with a clear UI
  warning (`audio_unavailable_warn`). Audio disabled in Settings also records
  video-only, without a warning (explicit user choice). The `MediaRecorder`
  backend is only a last resort if manual encoder setup fails — it used to be
  primary and broke in `prepare()` ("Unable to initialize media recorder").
- **Android 14+:** call `startForeground` with type
  `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` **before** `getMediaProjection`;
  reversing the order kills the service.
- **Timers start at the first frame**, not at start: the engine's
  `onFirstFrame` callback rebases UI and notification (in "single app" mode
  the system picker delays projection). Do not rely on `engine.start()`'s
  return value alone as the start instant.
- **Orientation never rotates or distorts pixels:** forced portrait/landscape
  means 9:16/16:9 and the system fits the screen with black bars
  (letterbox/pillarbox). Dimensions come from `Display.mode` + `rotation` —
  a service-context `currentWindowMetrics` ignores rotation and records the
  video "sideways".
- **Output goes through a temp file:** it records to `cacheDir/zrec_<ts>.tmp.mp4`
  and copies to `Movies/Zrec` only at the end (`IS_PENDING` 1→0), because the
  MediaStore FUSE fd corrupts finalization on the reference device. Do not
  switch to writing straight to MediaStore without testing on a real device.
- **MediaStore duration can stay 0:** files published by copy may not get
  track durations from the scanner (muxer `tkhd` can be 0; the DURATION column
  is not owner-updatable). The app rescans on save and reads the `mvhd`
  header as fallback — do not "fix" by updating the column.
- **`engine.stop()` blocks** (joins + MP4 finalization): the service calls it
  on its own thread (`zrec-stop`); calling it on the main thread freezes the UI.
- **Screen-off can end the capture** (Android 15+): `keepScreenOn` (on by
  default) and the service's `SCREEN_OFF` receiver/timeout exist for this —
  preserve that behavior when touching the service.
- Code comments and debug logs are in English; user-facing strings are
  English + pt-BR. Device quirks surface at runtime: `AudioRecord` attempts
  with different masks/rates, H.264 codec chosen via `MediaCodecList` and
  codec-clamped bitrate (`clampBitrate`). When touching the engine, test on a
  real device/emulator — there is no automated suite covering this.
