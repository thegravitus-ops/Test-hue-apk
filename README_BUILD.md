# Test Studio (`Test.apk`) — Android Build Guide

Everything is already wired and ready to compile for **Samsung Galaxy S22 Ultra** (Android 8–14+):
- **Reaches Samsung Music & Samsung Gallery directly** (`Music App` + `Gallery` buttons + Android Share Sheet: *Share → Test*).
- **MP4 / M4A / MP3 / WAV / FLAC / OGG / AAC audio** streamed on the same secure origin with HTTP `206` byte-range support so scrubbing & waveform trimming work cleanly.
- **Erased-background transparent PNG / WebP / HEIC images** decoded with `ImageDecoder` preserving the full alpha channel without "unsupported image" errors.
- **Touch-freeze fix:** Native `ActivityResultLauncher` + `onResume()` / `__unlockUI()` failsafe ensures you never lose touch control when cancelling or returning from the media picker.
- **Microphone fix:** Serves assets over `https://appassets.androidplatform.net/` (secure origin) **AND** runs a native Kotlin `AudioRecord` + radix-2 FFT bridge (`AudioEngineBridge.kt`) with automatic sample-rate/source fallback (`48kHz / 44.1kHz / 16kHz`) bypassing Samsung WebView mic bugs.
- **S Pen hardware hover bridge:** `dispatchGenericMotionEvent` forwards stylus hover position, pressure, and tilt directly into the circular reveal effect.
- **Background 1080p export:** `ExportForegroundService` keeps rendering alive with a `WakeLock` + notification progress bar when you swipe off, saving output directly into `Pictures/TestStudio` or `Movies/TestStudio`.

## Option A — Build `Test.apk` in the Cloud (No PC Needed)
1. Create a new empty repository on [GitHub](https://github.com) (free).
2. Upload the contents of this folder (make sure `.github/workflows/build-apk.yml` is included).
3. Open the **Actions** tab → select **Build Test.apk** → wait ~2–3 minutes.
4. Download the **Test-APK** artifact, unzip it, and tap **`Test.apk`** on your S22 Ultra to install.

## Option B — Build Locally in Android Studio
1. Open this folder in **Android Studio (Jellyfish / Ladybug or newer)**.
2. Let Gradle sync (JDK 17, Android SDK 34).
3. Run the Gradle task **`exportTestApk`** (or **Build → Build APK(s)**) — output lands at `app/out/Test.apk`.
