# GyroCam 📹

Dash-cam style native Android app (Kotlin). It records video from the front
or rear camera at the highest quality the device allows, and saves
**gyroscope + accelerometer data with per-frame timestamps** next to each clip.

CameraX records with the phone's hardware encoder straight to storage; the
sensors, camera frame timestamps and GPS are logged on a background thread.

## Features

- 🎥 **High-quality recording** — rear or front camera; 2160p/1080p/720p/480p,
  15–60 fps, 2–80 Mb/s bitrate, MP4 (H.264). The app requests
  what you set and shows what the camera actually delivers (device caps are
  reported, never silently ignored).
- 🧭 **Motion logging** — accelerometer + gyro at 5–100 Hz. Two formats per
  segment, switchable in Settings:
  - `*_seg01.json` — structured: settings, camera capabilities, `samples[]`,
    `frames[]` (every frame with wall-clock `t` and video-timeline
    `media_time`), `gps[]`.
  - `*_seg01.csv` — one row per sensor sample; the nearest frame timestamp and
    GPS fix are joined onto each row.
- 📑 **Per-frame timestamps** — each frame gets `{t_ms, media_time_s}` from
  the camera's own frame timestamp; `media_time` is seconds on the video
  timeline (what a player shows), `t` shares its clock with the sensor
  samples and GPS fixes.
- 🔁 **Loop recording** — 30 s / 1 / 2 / 5 min segments or single-file; keeps
  the newest N segments and deletes the rest.
- 📍 **GPS** — optional lat/lon/speed/heading in the logs and on the HUD.
- 📊 **Storage HUD** — live usage bar (teal → amber → red) with free-space and
  per-session size; a hard GB cap deletes oldest segments first.
- 🌙 Dark HUD UI, one-hand layout.

## Install (GitHub Release)

1. Push a tag: `git tag gyrocam-v1.0.0 && git push origin gyrocam-v1.0.0`
2. The [Android Release workflow](.github/workflows/android-release.yml) builds
   the APK, signs it, and attaches it to a GitHub release automatically.
   A manual build is available under *Actions → Android Release → Run workflow*.
3. On the phone: download `GyroCam.apk` from the release, allow *Install
   unknown apps*, open the APK.

First launch asks for camera/mic/location permissions — allow them (that is
the whole point of the app).

## Use

| Control | Action |
| --- | --- |
| ⏺ | Start / stop recording (segments roll automatically in loop mode) |
| 🔄 | Switch front / rear camera |
| 🎙 | Toggle microphone |
| 📱 | Switch between vertical and horizontal video (locks the screen orientation) |
| ⚙ | Settings |
| HUD | Live status: resolution, IMU rate, GPS fix, storage |

Files land in **`Movies/GyroCam`** (videos) and **`Documents/GyroCam`** (sensor
logs) — visible in any gallery or file manager. A session looks like:

```
20261208_142233_R_seg01.mp4
20261208_142233_R_seg01.json
20261208_142233_R_seg01.csv
20261208_142233_R_seg02.mp4   …
```

## Sensor log formats

**JSON** (`format: gyrocam-sensors`, version 1) — an example from one segment:

```json
{
  "format": "gyrocam-sensors", "version": 1,
  "session": "20261208_142233_R", "segment": 1,
  "video_file": "20261208_142233_R_seg01.mp4",
  "video_settings": { "resolution": "1080p", "fps": 30, "bitrate_mbps": 12 },
  "sensors": {
    "requested_rate_hz": 50,
    "units": {
      "t": "ms since segment start (sensor and camera timestamps)",
      "ax_ay_az": "m/s^2, including gravity (Android accelerometer)",
      "ra_rb_rg": "deg/s rotation rate (alpha=z, beta=x, gamma=y axes)",
      "media_time": "s on the video timeline, from the first recorded frame"
    }
  },
  "samples": [ { "t": 12, "ax": 0.21, "ay": 9.81, "az": 0.44,
                 "ra": 12.5, "rb": -1.2, "rg": 0.8 } ],
  "frames": [ { "t": 16, "media_time": 0.033 } ],
  "gps": [ { "t": 40, "lat": 52.123456, "lon": 21.654321, "spd": 12.5 } ]
}
```

**CSV** — one row per sensor sample (frame stamp and GPS fix joined by nearest
time):

```
t_ms,media_time_s,ax,ay,az,ra,rb,rg,lat,lon,speed_mps,heading_deg
12,0.033,0.21,9.81,0.44,12.5,-1.2,0.8,52.123456,21.654321,12.5,90
```

## Project layout

```
android/app/src/main/java/com/gyrocam/dash/
  MainActivity.kt      camera, recording, sensors, GPS, HUD, onboarding
  SegmentLog.kt        one segment's JSON/CSV sensor log, streamed while recording
  Store.kt             Movies/ and Documents/GyroCam output, loop-retention ledger
  SettingsFragment.kt  the settings sheet (res/xml/preferences.xml)
android/app/src/test/  JVM unit test for SegmentLog
.github/workflows/android-release.yml
```

## Build from source

```bash
cd android
./gradlew testReleaseUnitTest   # SegmentLog unit test
./gradlew assembleDebug         # debug APK
./gradlew assembleRelease       # what CI signs & ships
```

Requires JDK 21 and an Android SDK with platform 37.

## Settings reference

| Setting | Range | Default |
| --- | --- | --- |
| Camera | rear / front | rear |
| Orientation | auto / vertical / horizontal | auto |
| Resolution | 480p / 720p / 1080p / 2160p | 1080p |
| Frame rate | 15 / 24 / 30 / 60 | 30 |
| Bitrate | 2–80 Mb/s | 12 |
| Microphone | on / off | off |
| Log format | JSON / CSV / both | both |
| Sensor rate | 5–100 Hz | 50 |
| Segment length | 30 s – 5 min / off | 60 s |
| Keep segments | 2–100 | 12 |
| Max storage | 0.5–16 GB | 8 GB |
| GPS | on / off | on |

Settings apply immediately where possible. Resolution, frame rate and bitrate
changed during a recording take effect when it stops; microphone, sensor rate
and log format from the next segment.

## Notes & limits

- Actual quality is capped by the device: the app asks for your setting, then
  reports what the camera delivered — honest HUD, no silent downgrades.
- Motion sensors are requested at the chosen rate (Android 12+ allows up to
  200 Hz without extra permissions); the HUD shows the achieved rate.
- `media_time` starts at the first frame captured after the recorder
  reported it started; it can be off by a frame or two at the very start of
  a segment.
- Background recording: Android pauses the camera when the app is backgrounded,
  so keep GyroCam in the foreground while driving (screen-on, e.g. mounted).

## License

MIT — see [LICENSE](LICENSE).
