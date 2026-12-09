# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

GyroCam: a dash-cam style Android app. It records camera video while logging gyro/accelerometer (plus optional GPS) data with per-frame timestamps. It is plain HTML/CSS/JS in `www/`, packaged by Capacitor 9, and it has one small custom native plugin.

## Commands

**Never build locally.** The local Android environment isn't set up, so don't run `gradlew`, `npm run build:android`/`release:android`, or `cap sync` here. To check that the app builds, use the GitHub Actions workflow `.github/workflows/android-release.yml` ("Android Release"):

```bash
gh workflow run "Android Release" --ref <branch> -f note="<why>"   # manual build
gh run list --workflow "Android Release" --limit 5
gh run watch <run-id>                                               # follow it
gh run view <run-id> --log-failed                                   # read the failure
```

Every successful run of this workflow (manual dispatch or a pushed `gyrocam-v*` tag) **publishes a public GitHub release** with the APK. A manual run gets the tag `gyrocam-v<YYYY.MM.DD-HHMM>`. Confirm with the user before triggering a run, and push the commits you want to test first.

For reference, CI runs `npm ci`, then `npx cap sync android`, then `./gradlew assembleRelease` with JDK 21 and Node 24. It then signs the APK with `apksigner`. The build needs an Android SDK with platform 37 (`android/variables.gradle`: compile/target SDK 37, min SDK 26).
- There is no bundler, linter, or JS test suite. The only tests are the Capacitor template stubs under `android/app/src/test` and `src/androidTest`, and CI doesn't run them.
- For web development, open `www/index.html` in a desktop browser. Without Capacitor, the app runs in a fallback mode: it uses fake sensor data, and file writes become browser downloads.
- Releases: push a tag `gyrocam-v<version>` and `.github/workflows/android-release.yml` builds, signs, and publishes the APK. Signing uses the `ANDROID_KEYSTORE*` secrets, or a debug key if they are missing. `android/app/build.gradle` takes `versionName` from the `GIT_TAG_NAME` env var. Bump `versionCode`/`versionName` there and update `CHANGELOG.md` (Keep a Changelog format) by hand.

## Architecture

**Web layer (`www/app.js`, a single ~800-line script with no modules or framework).** Keep it that way: there are no imports, and native plugins are reached via `window.Capacitor.Plugins` through the `PLUGINS()` helper, which returns null in a browser. Every native call needs a browser fallback path. The file is split into sections by `/* ---- name ---- */` banners: settings, state, storage ledger, camera, frame clock, motion sensors, GPS, recording, file writing, storage stats, HUD, settings sheet, boot.

**Recording pipeline:** `getUserMedia` → `MediaRecorder`, recorded in segments.
- A session (`sessionBase`, e.g. `20261208_142233_R`) consists of segments `_segNN`. `tick()` runs every 250 ms. It rolls segments via `cycleSegment()` once `segDeadline` passes, and it also acts as a watchdog for stalled or dead recorders.
- **Per-segment context is critical.** `beginSegment()` creates an `ev` object (output sinks `video`/`json`/`csv`; `samples` and `frames` as flat `Float64Array` row buffers via `rowBuf`/`rowAlloc`, NaN = null; `gpsFixes`) that is captured in the recorder's closures. `onSegmentStop()` ignores stale or duplicate `onstop` events by checking `rec !== recorder`, `myStart !== lastSegStart`, and `segSaved`. Sensor, frame, and GPS callbacks write into the module-level `active` (the current `ev`). Don't reintroduce shared mutable session arrays (see the 1.0.1 CHANGELOG entry for the bugs this fixed).
- `onSegmentStop()` is synchronous: it hands the segment to the serial `saveQueue` and, if the same take is still recording (`ev.sess.gen === sessionGen`), starts the next segment immediately. Each take is a `session` object (`gen`, `base`, `bytes`, `segs`, `saved`, `uiDone`); `finishStopUi(sess)` waits for `sess.saved` before reporting totals. `cycling` marks a pending cycle stop; `tick()` calls `recoverSegment()` if an `onstop` is lost for 4 s. `stopRecording()` falls back to a manual save if `onstop` never arrives.
- Per-frame timestamps come from `requestVideoFrameCallback` (`t` = wall-clock ms since segment start, back-dated to `meta.captureTime` when present; `media_time` = video timeline seconds). The `devicemotion` listener is attached only while a take runs (`setMotion`), since it keeps the sensors powered.
- **Sensor logs are written while recording.** `tick()` calls `flushLog(ev)` every 2 s; it writes samples older than `LOG_LAG` (3 s, so their nearest frame and GPS fix have arrived) to the JSON and CSV sinks, joining the nearest frame and fix with forward-only cursors (`ev.fi`/`ev.gi`). The JSON head is written at segment start (`jsonHead`); `frames`, `gps`, `sensors` and `duration_s` follow the streamed `samples` at the end (`writeJsonTail`). Bulk work runs in `LOG_ROWS` slices with `settle()` yields so the main thread never stalls. Never go back to building a whole log in memory at segment end.
- MIME: `pickMime()` prefers `video/mp4` (avc1) and falls back to WebM. The file extension comes from the MIME type (`extFor`).

**Saving and retention:** Each segment file is a *sink* (`openSink`/`sinkWrite`/`closeSink`; `sinkFail` reports once and deletes the partial file). On native, `openSink` calls `insert` up front and writes go through the sink's ordered promise chain `s.chain` → `appendBlob`, in 1 MB slices: over the binary `GyroCamPipe` with up to `PIPE_DEPTH` writes in flight (window `s.win`, drained by `drainWin`), or base64 through the bridge on old WebViews. `tick()` warns once per take when unacknowledged video bytes pile up. `saveSegment(ev)` flushes the rest of the log, then closes all three sinks in parallel; `markDone` closes the stream and publishes in one call. In the browser fallback, sinks buffer and download. Per-segment settings are snapshotted into `ev.cfg` (`snapshotCfg()`), and the JSON reports those. Each saved segment is recorded in a `localStorage` ledger (`gyrocam.ledger.v1`). `runRetention()` deletes the oldest ledger entries by keep-count and GB cap, with one `deleteMany` call. Settings persist under `gyrocam.settings.v1`.

**Sensor log schema:** `format: "gyrocam-sensors"`, `version: 1` (documented in README.md). If you change the JSON or CSV shape, bump the version and update the README.

**Native layer (`android/app/src/main/java/com/gyrocam/dash/`).**
- `FileSavePlugin.java` (`@CapacitorPlugin(name = "FileSave")`) chooses the destination by MIME type: `video/*` goes to MediaStore Video → `Movies/GyroCam`, and everything else goes to MediaStore Files → `Documents/GyroCam`. On API 29+ it uses `IS_PENDING` rows; on API ≤28 it writes to a direct file path and then runs a media scan. Open streams are tracked per URI in memory. `markDone` closes a still-open stream before publishing; `deleteMany` takes a URI array. `append` intentionally rejects URIs it doesn't know about instead of reopening them, because reopening could corrupt already-published media. `storageStats` returns `availableBytes: null` (not -1) when the value is unavailable.
- `MainActivity.java` must register custom plugins via `registerPlugins()` **before** `super.onCreate()`.
- `android/app/src/main/assets/public` and the Capacitor config copies are generated by `cap sync`. Edit `www/`, not the copies.

## Conventions

- UI visibility uses the `hidden` attribute. `style.css` has a `[hidden] { display: none !important }` rule that must keep winning over component `display` rules.
- The HUD reports what the camera actually delivers (`actual` state) rather than the requested settings. Never silently downgrade settings.
- Camera changes are blocked while recording. Resolution, fps, and bitrate changes take effect on the next segment or camera restart.
