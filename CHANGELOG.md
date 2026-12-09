# Changelog

All notable changes to GyroCam are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
semantic versioning.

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
