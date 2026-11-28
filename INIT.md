# INIT — Getting Started with Zrec

Zrec is an Android screen recorder with internal audio capture, built with Kotlin and Jetpack Compose.

## 1. Clone the repository

```bash
git clone https://github.com/Zash60/Zrec.git
cd Zrec
```

## 2. Requirements

- Android Studio (latest stable) or the Gradle command line
- JDK 17
- Android SDK with `compileSdk 37`, `minSdk 29`
- An Android 10 (API 29) or newer device/emulator for internal audio capture

## 3. Build

### Debug APK

```bash
./gradlew assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

### Release APK

Release signing is configured through `gradle.properties` / environment variables:

```properties
ZREC_KEYSTORE_PATH=/path/to/release.keystore
ZREC_KEYSTORE_PASSWORD=your-store-password
ZREC_KEY_ALIAS=your-key-alias
ZREC_KEY_PASSWORD=your-key-password
```

Then:

```bash
./gradlew assembleRelease
```

Output: `app/build/outputs/apk/release/app-release.apk`

## 4. Run on a device

```bash
./gradlew installDebug
```

Grant the screen capture permission when the system MediaProjection dialog appears.

## 5. Project structure

| Module | Responsibility |
|--------|----------------|
| `app/src/main/java/com/zrec/MainActivity.kt` | Entry point, language initialization |
| `RecordingEngine.kt` | Capture pipeline (video/audio encoders, muxer, MediaStore output) |
| `RecordingService.kt` | Foreground service, notification, screen-off handling |
| `Settings.kt` | Persisted preferences (SharedPreferences-backed) |
| `SettingsScreen.kt` | Jetpack Compose settings UI |

## 6. Releasing

1. Commit your changes on `main`.
2. Bump the version in `app/build.gradle.kts` (`versionCode` / `versionName`).
3. Create and push an annotated tag:

```bash
git tag -a v1.0.2 -m "v1.0.2 - Release notes here"
git push origin v1.0.2
```

4. Create the GitHub release from the tag:

```bash
gh release create v1.0.2 --title "v1.0.2" --notes-file RELEASE_NOTES.md
```

## 7. License

MIT — see [LICENSE](LICENSE).
