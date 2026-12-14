# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

GyroCam: a dash-cam style Android app. It records camera video while logging gyro/accelerometer (plus optional GPS) data with per-frame timestamps. It is a native Kotlin app (CameraX, plain Views, androidx.preference), with no WebView and no Capacitor.

## Commands

**Never build locally.** The local Android environment isn't set up, so don't run `gradlew` here. To check that the app builds, use the GitHub Actions workflow `.github/workflows/android-release.yml` ("Android Release"):

```bash
gh workflow run "Android Release" --ref <branch> -f note="<why>"   # manual build
gh run list --workflow "Android Release" --limit 5
gh run watch <run-id>                                               # follow it
gh run view <run-id> --log-failed                                   # read the failure
```

Every successful run of this workflow (manual dispatch or a pushed `gyrocam-v*` tag) **publishes a public GitHub release** with the APK. A manual run gets the tag `gyrocam-v<YYYY.MM.DD-HHMM>`. Confirm with the user before triggering a run, and push the commits you want to test first.

CI runs `./gradlew testReleaseUnitTest assembleRelease` with JDK 21, then signs the APK with `apksigner`. The build needs an Android SDK with platform 37 (`android/variables.gradle`: compile/target SDK 37, min SDK 26). AGP 9 compiles Kotlin itself (built-in Kotlin), so there is no Kotlin Gradle plugin in the build files.
- The only tests are the JVM unit tests in `android/app/src/test` (`SegmentLogTest`).
- Releases: push a tag `gyrocam-v<version>`. Signing uses the `ANDROID_KEYSTORE*` secrets, or a debug key if they are missing. `android/app/build.gradle` takes `versionName` from the `GIT_TAG_NAME` env var. Bump `versionCode`/`versionName` there and update `CHANGELOG.md` (Keep a Changelog format) by hand.

## Architecture (`android/app/src/main/java/com/gyrocam/dash/`)

**Threads.** The main thread does UI, CameraX calls and the recording state. One process-wide `HandlerThread` (`log`) receives sensor events, camera frame timestamps and GPS fixes, and does all sensor-log writing. A single-thread executor (`io`) does deletes and free-space checks. `SegmentLog` and the `Segment.log/json/csv` fields are only touched on `log`.

**`MainActivity.kt`.** It holds the camera, the recording, the sensors, GPS, the HUD, the settings sheet and onboarding.
- Camera: `startCamera()` binds a `Preview` (PreviewView in performance/SurfaceView mode) and a `VideoCapture<Recorder>` (quality from the resolution setting, falling back lower; bitrate; target fps). A Camera2Interop session capture callback on the Preview (`frameClock`) delivers every frame's `SENSOR_TIMESTAMP` to the log thread and measures the real fps. `realtimeFrames` records whether the camera clock is elapsedRealtime or monotonic. The activity has `configChanges` for rotation, so it is never recreated; a `DisplayListener` updates `targetRotation`.
- Recording: a take is a `Session` (base name `yyyyMMdd_HHmmss_R|F`); each segment is a `Segment` (`_segNN`) with its own CameraX `Recording` and a per-segment `Cfg` snapshot. `ticker` (250 ms) rolls segments by calling `endSegment()` and then `beginSegment()`; the Recorder queues the new recording until the old one is finalised. A segment reports twice through `partDone()`, once for the video (`Finalize` event) and once for the logs. When both are in, it goes into the ledger and retention runs. `finishStopUi()` reports totals once every segment of a stopped take is saved. A `Finalize` for the current segment that we didn't request ends the take.
- Sensors: accelerometer + gyroscope are registered only while a take runs (`setMotion`), on the log thread. Each accelerometer event becomes a sample with the latest gyro values, rate-limited per segment.
- Camera setting changes are blocked or deferred while recording: camera and orientation are vetoed, and resolution/fps/bitrate set `camDirty` and rebind after the take.
- Settings live in the default SharedPreferences (keys and defaults in `res/xml/preferences.xml`; the defaults in code must match). `onSharedPreferenceChanged` → `applySetting(key)`.

**`SegmentLog.kt`** (pure Kotlin, no Android APIs, unit-tested). It streams one segment's JSON and CSV while recording. `flush()` (every 2 s) writes samples older than `LOG_LAG` (3 s, so that their nearest frame and fix have arrived), joining the nearest frame and fix with forward-only cursors. The JSON head is written up front; `frames`, `gps`, `sensors` and `duration_s` follow the samples in `finish()`. Samples and frames are flat `DoubleArray` rows (NaN = null). Don't go back to building a whole log in memory at segment end.

**Sensor log schema:** `format: "gyrocam-sensors"`, `version: 1` (documented in README.md). If you change the JSON or CSV shape, bump the version and update the README and `SegmentLogTest`.

**`Store.kt`.** Videos go to `Movies/GyroCam` (CameraX `MediaStoreOutputOptions` on API 29+, which handles `IS_PENDING`; `FileOutputOptions` + media scan on API ≤28). Logs go to `Documents/GyroCam` through `Store.create()` (an `IS_PENDING` MediaStore row, or a direct file on ≤28) and `Store.publish()`. `Ledger` (SharedPreferences file `gyrocam`, key `ledger.v1`) lists saved segments; `prune()` drops the oldest by keep-count and GB cap.

## Conventions

- Format user-visible numbers without `String.format`/default locale: on Persian/Arabic phones it prints non-ASCII digits (see `pad2`, `gb`, `mb`).
- The HUD reports what the camera actually delivers (resolution from `resolutionInfo`, measured fps) rather than the requested settings. Never silently downgrade settings.
- Keep `res/xml/preferences.xml` defaults in sync with the defaults passed to `str()/int()/bool()`.
