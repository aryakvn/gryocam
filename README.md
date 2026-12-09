# GyroCam 📹

Dash-cam style Android app built with **HTML/CSS/JS on Capacitor**. It records
video from the front or rear camera at the highest quality the device allows,
and saves **gyroscope + accelerometer data with per-frame timestamps** next to
each clip.

Pure web-platform recording pipeline (`getUserMedia` → `MediaRecorder`), so the
whole app is a few hundred lines of readable web code; Capacitor packages it as
an Android app and a tiny native plugin saves files to public storage.

## Features

- 🎥 **High-quality recording** — rear or front camera; 2160p/1440p/1080p/720p/480p,
  15–60 fps, 2–80 Mb/s bitrate, WebM (VP8) or MP4 (H.264). The app requests
  what you set and shows what the camera actually delivers (device caps are
  reported, never silently ignored).
- 🧭 **Motion logging** — accelerometer + gyro at 5–100 Hz. Two formats per
  segment, switchable in Settings:
  - `*_seg01.json` — structured: settings, camera capabilities, `samples[]`,
    `frames[]` (every frame with wall-clock `t` and video-timeline
    `media_time`), `gps[]`.
  - `*_seg01.csv` — one row per sensor sample; the nearest frame timestamp and
    GPS fix are joined onto each row.
- 📑 **Per-frame timestamps** — each frame gets `{t_ms, media_time_s}` via
  `requestVideoFrameCallback`; `media_time` maps directly onto the video
  timeline (what a player shows), `t` is the wall clock.
- 🔁 **Loop recording** — 30 s / 1 / 2 / 5 min segments or single-file; keeps
  the newest N segments and deletes the rest.
- 📍 **GPS** — optional lat/lon/speed/heading in the logs and on the HUD.
- 📊 **Storage HUD** — live usage bar (teal → amber → red) with free-space and
  per-session size; a hard GB cap deletes oldest segments first.
- 🌙 Dark HUD UI, one-hand layout, browser preview fallback.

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
20261208_142233_R_seg01.webm    (.mp4 with the MP4 video format)
20261208_142233_R_seg01.json
20261208_142233_R_seg01.csv
20261208_142233_R_seg02.webm   …
```

## Sensor log formats

**JSON** (`format: gyrocam-sensors`, version 1) — an example from one segment:

```json
{
  "format": "gyrocam-sensors", "version": 1,
  "session": "20261208_142233_R", "segment": 1,
  "video_file": "20261208_142233_R_seg01.webm",
  "video_settings": { "resolution": "1080p", "fps": 30, "bitrate_mbps": 12 },
  "sensors": {
    "requested_rate_hz": 50,
    "units": {
      "t": "ms since segment start (wall clock)",
      "ax_ay_az": "m/s^2, including gravity",
      "ra_rb_rg": "deg/s (alpha=z, beta=x, gamma=y)",
      "media_time": "s on the video timeline"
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
www/                 the app — index.html, style.css, app.js (no build step)
android/             native shell (Capacitor-generated + the FileSave plugin)
  app/src/main/java/com/gyrocam/dash/FileSavePlugin.java
.github/workflows/android-release.yml
```

The web app intentionally uses no bundler and no frameworks — open `www/` in a
browser to develop, then `npx cap sync android` to package. On a desktop
browser recording works with fake sensor data and downloads files instead of
writing to Movies/GyroCam.

## FileSave plugin API

`FileSavePlugin.java` (registered in `MainActivity`) exposes:

| Method | Purpose |
| --- | --- |
| `insert({name, mime, subDir})` | Create the file in `Movies/<subDir>` (video) or `Documents/<subDir>` (other), returns `uri` |
| `append({uri, b64, close})` | Stream base64 chunks (6 MB slices → ~8 MB calls) |
| `markDone({uri})` | Publish the finished file (MediaStore) |
| `delete({uri})` | Delete for loop retention |
| `storageStats()` | `{availableBytes}` |

## Build from source

```bash
npm ci
npx cap sync android
cd android && ./gradlew assembleDebug    # debug APK
./gradlew assembleRelease                 # what CI signs & ships
```

Requires JDK 21 and an Android SDK with platform 37.

## Settings reference

| Setting | Range | Default |
| --- | --- | --- |
| Camera | rear / front | rear |
| Orientation | auto / vertical / horizontal | auto |
| Resolution | 480p → 2160p | 1080p |
| Frame rate | 15 / 24 / 30 / 60 | 30 |
| Bitrate | 2–80 Mb/s | 12 |
| Video format | WebM (VP8) / MP4 (H.264) | WebM |
| Microphone | on / off | off |
| Log format | JSON / CSV / both | both |
| Sensor rate | 5–100 Hz | 50 |
| Segment length | 30 s – 5 min / off | 60 s |
| Keep segments | 2–100 | 12 |
| Max storage | 0.5–16 GB | 8 GB |
| GPS | on / off | on |

Settings persist in `localStorage` and apply immediately where possible;
camera/bitrates take effect on the next segment.

## Notes & limits

- Actual quality is capped by the device: the app asks for your setting, then
  reports what the camera delivered — honest HUD, no silent downgrades.
- `devicemotion` on Android Chromium delivers accelerometer-including-gravity
  and rotation-rate at the platform rate (typically 50–60 Hz, some phones
  cap at 100 Hz); the HUD shows the achieved rate.
- Videos are WebM (VP8) by default. MP4 (H.264) is available in Settings,
  but on Android it always runs on the phone's hardware encoder, and on some
  phones the WebView's MP4 recorder crashes a few seconds into a recording.
  If the app crashes during a recording, the next launch switches to the other
  format and says so. If the chosen format isn't available, the other one is
  recorded and the app says so. The JSON header's `mime` is always the actual
  format.
- Background recording: Android pauses the camera when the app is backgrounded,
  so keep GyroCam in the foreground while driving (screen-on, e.g. mounted).

## License

MIT — see [LICENSE](LICENSE).
