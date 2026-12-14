# Changelog

All notable changes to GyroCam are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
semantic versioning.

## [2.0.0] — 2026-12-14

### Changed

- GyroCam is now a native Kotlin app. The WebView, Capacitor and the
  HTML/JS layer are gone. Video is recorded by CameraX with the phone's
  hardware encoder and written straight to storage, so video bytes no longer
  pass through JavaScript and the bridge. The preview is drawn by a
  SurfaceView, so it no longer competes with the HUD for the main thread. The
  sensors and GPS are read on a background thread.
- Videos are always MP4 (H.264, AAC audio). The Video format setting and
  WebM are gone: the MP4 crash in 1.0.5–1.0.7 was in the WebView's
  recorder, which the app no longer uses. The crash guard that switched
  formats after a crash is gone with it.
- Timestamps are more accurate. Sensor samples, frames and GPS fixes carry
  the time they were measured (the sensor event, the camera's frame
  timestamp, the GPS fix time), not the time a callback got to run. The
  log format is unchanged (`gyrocam-sensors` version 1); its `units`
  descriptions say where the times come from.
- The HUD's fps is the rate the camera actually delivers, measured live.
- Resolution choices are 2160p, 1080p, 720p and 480p. CameraX has no 1440p
  setting. A resolution the phone can't record falls back to the next lower
  one, and the app says so.
- Changing resolution, frame rate or bitrate during a recording takes effect
  when the recording stops. The microphone, sensor rate and log format still
  change from the next segment.
- The INTERNET, VIBRATE and READ_MEDIA_VIDEO permissions are no longer
  requested.

### Removed

- The browser preview mode. Development now needs an Android build (see
  README).

### Upgrade notes

- Settings and the loop-retention ledger start fresh. Segments saved by 1.x
  are not deleted by loop retention; remove them by hand from Movies/GyroCam
  and Documents/GyroCam if needed.

## [1.0.7] — 2026-12-09

### Added

- Vertical / horizontal switch: a new HUD button, and an Orientation option in
  Settings, lock the screen to portrait or landscape. The camera follows the
  screen, so the lock decides whether videos are recorded vertical or
  horizontal. Either way up of the chosen orientation still works, so a phone
  mounted upside down still records upright video. Auto (the default) keeps the
  old behaviour of following the device. The orientation can't be changed
  during a recording.
- Video format setting: WebM (VP8) or MP4 (H.264). If the chosen format isn't
  available, GyroCam records the other one and says so when recording starts.

### Changed

- Videos are recorded as WebM (VP8) by default, in `.webm` files; MP4 is
  still available in Settings. On phones without a VP8 hardware encoder, VP8
  is encoded in software, which uses more battery at high resolutions.

### Fixed

- The app crashed a few seconds after a recording started, at any resolution
  or bitrate. This was not a memory problem, as the 1.0.6 entry assumed. The
  crash points to the WebView's MP4 recorder: Android has no software H.264
  encoder, so MP4 always runs on the phone's hardware encoder, and on some
  phones that crashes the recorder. WebM is now the default (see Changed).
- A crash inside the WebView no longer closes the whole app: GyroCam reloads
  instead. If the app crashed during a recording, the next launch says so and
  switches to the other video format, unless that format has crashed before
  too.
- The HUD resolution now follows the frame size the camera actually delivers
  after a rotation, and a portrait stream no longer triggers a false "device
  limit reached" warning.

## [1.0.6] — 2026-12-09

### Added

- Animated splash and a permission page on first launch: it explains why
  GyroCam needs the camera, microphone and location, asks for them in one
  go, and shows which were granted. The page also returns whenever the
  camera permission is missing; it opens the app's settings page if Android
  will no longer show the dialog. Later launches show only a short splash.

### Changed

- Sensor logs (JSON and CSV) are now written to storage while recording,
  every couple of seconds, instead of being built in one go when a segment
  ends. Long single-file takes no longer hold their whole log in memory or
  freeze the app for seconds when you stop, and segment changes no longer
  pause frame and sensor capture. The JSON has the same fields as before
  (format version 1) but is written compactly, one sample per line, and
  `frames`, `gps`, `sensors` and `duration_s` now come after `samples`.
  Reported sizes now count bytes rather than characters.
- Frame timestamps use the camera's capture time when the WebView provides
  it, so a busy main thread no longer shifts them.
- Faster video writes: up to three 1 MB writes are in flight at once
  instead of one. If storage can't keep up with the chosen bitrate,
  GyroCam now says so instead of quietly queueing data in memory.
- Fewer native calls per segment: closing and publishing a file is one
  call, and loop retention deletes old files in one batch.
- Lower GPU and battery use while recording: the HUD no longer blurs the
  live preview behind its controls, it only updates the parts that
  changed, the storage bar animates without layout, the motion sensors are
  only powered during a recording, and free space is not polled while
  the app is in the background.

### Fixed

- Permission dialogs no longer get stuck or silently fail on first launch
  (which required quitting and reopening the app). Camera, microphone,
  location and (Android 8/9) storage are now requested together in one
  batch before the camera and GPS start, instead of in overlapping requests
  that Android cancels. If the camera permission has been permanently
  denied, Retry opens the app's settings page.
- Crash a few seconds into recording, caused by running out of memory.
  Video chunks are now written to disk as raw bytes through a binary
  channel to the native plugin, in 1 MB slices. Before, each chunk was
  base64-encoded and sent through the JSON plugin bridge in up to 6 MB
  slices, which made several copies of it in memory. On WebViews that
  can't send binary messages, the bridge is still used, but with 1 MB
  slices.

## [1.0.5] — 2026-12-09

### Fixed

- Segments no longer leave a gap of several seconds between them: the next
  segment starts as soon as the previous recorder stops, and video is
  streamed to storage while recording instead of being buffered in memory
  (single-file takes could run out of memory).
- A recorder error, or an `onstop` that never fires, no longer stalls the
  take: the session rolls to a new segment and the abandoned segment is saved.
- Stopping and immediately restarting during a save no longer leaves an
  orphaned recorder running or reports wrong totals; the stop toast waits
  for every save of its own take.
- The last chunk is no longer lost when stopping a recorder that has
  already gone inactive.
- Dragging the retention sliders no longer deletes recordings mid-drag;
  retention runs when the slider is released.
- Failed writes no longer leave half-written files that retention can't
  reach.
- Camera, resolution, fps and microphone changes made while recording are
  applied when recording stops; the camera selector is reverted while
  recording. The sensor JSON reports the settings each segment was actually
  recorded with, and the codec choice follows the stream's real audio tracks.
- Rapid camera switches no longer leak a camera stream.
- A camera disconnect while recording now stops the take instead of hanging.
- Turning GPS off while it is starting no longer leaves a watch running.
- Toasts and the settings sheet are no longer hidden by a leftover timer;
  the IMU rate no longer goes stale when sensors stop.
- Saving on Android 8/9 now requests the storage permission at runtime.
- The screen stays on while the app is open, so recording doesn't stop when
  the screen times out.
- Deleting a file on Android 8/9 no longer leaves a broken gallery entry;
  deleting a file that is still being written closes it first.
- The sensor JSON `app` field reports the real version.

## [1.0.1] — 2026-12-08

### Fixed

- The "Camera unavailable" overlay never hid: the `hidden` attribute was
  out-cascaded by `.overlay { display: grid }`, so the modal rendered on
  every launch and Retry could not dismiss it. A `[hidden] { display: none !important }`
  rule now wins for the overlay, settings sheet, toast, and HUD.
- Camera retry/flip left the old stream alive: `getUserMedia` was called
  before stopping the previous tracks, so the device stayed held and every
  retry failed until the app was restarted. `startCamera()` now releases the
  old stream first, and the retry path is safe.
- Switching camera or changing resolution/fps mid-recording silently did
  nothing for the current take; the settings now say what they will do, and
  camera changes are blocked while recording.
- Session context bled across takes: per-segment data (chunks, frames,
  samples, GPS fixes) moved into a per-segment context guarded against
  late/duplicate recorder `onstop` events, so segments can no longer be
  corrupted or double-saved.
- Stopping a recording saved nothing when the recorder had already died:
  `stopRecording` now runs the save path manually, and the wrap-up toast
  says so instead of reporting "Saved 0 segments · 0.0 MB".
- Recorder errors no longer start a duplicate recorder while one is already
  recording (re-entry guard); the tick watchdog recovers the session instead.
- Stopped camera track no longer renders as a stale preview: `stopStream`
  clears the video element's `srcObject`, and the `ended` handler checks it
  is still the live track before showing "Camera disconnected".
- Record button state now reflects recording (square inner icon + pressed
  state for a11y); IMU HUD no longer shows a stale rate after stop; storage
  bar dims when unused.
- Video files fall back to a `video/mp4` container (matching
  `MediaRecorder` output on Android) instead of an invalid
  `video/webm` Blob type that made the file unusable.
- Web preview storage estimate guards negative quotas, and the native
  `storageStats` returns null instead of -1, so the HUD prints "free —"
  rather than "free -1.0 GB".
- Android: missing `values/colors.xml` broke `aapt2` link (`color/colorPrimary`
  not found); `EdgeToEdge` is now an explicit dependency instead of arriving
  transitively; `FileSave.append` rejects unknown streams instead of
  reopening finished media in append mode (could corrupt published files).

## [1.0.0] — 2026-12-08

### Added

- Camera recording (front/rear) via `getUserMedia` + `MediaRecorder`, up to
  2160p60 depending on device support, with honest reporting of delivered
  capabilities in the HUD.
- Per-frame timestamps (`requestVideoFrameCallback`): every frame gets a
  wall-clock `t` and video-timeline `media_time`.
- Gyro + accelerometer logging at 5–100 Hz to JSON and/or CSV, with a
  `format: gyrocam-sensors` v1 schema; CSV rows join nearest frame stamp and
  GPS fix.
- GPS logging (lat/lon/speed/heading) via `@capacitor/geolocation`.
- Loop recording: 30 s–5 min segments, retention by count (2–100) and by
  storage cap (0.5–16 GB); oldest segments are deleted first.
- Storage HUD: usage bar, free space, per-session size, retention toasts.
- Dark HUD UI with responsive one-hand layout; settings sheet with 12
  live-applied options persisted to `localStorage`.
- Native `FileSave` plugin (MediaStore, chunked base64 streaming) writing
  videos to `Movies/GyroCam` and sensor logs to `Documents/GyroCam`.
- GitHub Actions release workflow: tag `gyrocam-v*` (or manual dispatch)
  builds, signs (repo keystore or debug key), and attaches the APK with a
  SHA-256 checksum to a GitHub release.
- Browser fallback mode: same UI, downloads files instead of MediaStore.

[1.0.0]: https://github.com/OWNER/gyrocam/releases/tag/gyrocam-v1.0.0
