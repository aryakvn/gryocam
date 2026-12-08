# Changelog

All notable changes to GyroCam are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project uses
semantic versioning.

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
