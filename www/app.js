'use strict';
/* =========================================================================
 * GyroCam — dash-cam style recorder (camera + IMU/GPS logging)
 * Pure web-platform APIs (getUserMedia / MediaRecorder / DeviceMotion /
 * requestVideoFrameCallback) on top of Capacitor, plus a tiny native
 * FileSave plugin (Movies/GyroCam via MediaStore).
 * ========================================================================= */

/* ------------------------------ helpers ------------------------------ */
const $ = (id) => document.getElementById(id);
const pad2 = (n) => String(n).padStart(2, '0');
const fmtGB = (b) => (b / 1e9).toFixed(1) + ' GB';
const fmtMB = (b) => (b / 1e6).toFixed(1) + ' MB';

const PLUGINS = () => {
  try {
    if (window.Capacitor && window.Capacitor.isNativePlatform && window.Capacitor.isNativePlatform()) {
      return window.Capacitor.Plugins || null;
    }
  } catch (e) { /* ignore */ }
  return null;
};

const APP_VERSION = '1.0.6';

function toast(msg, ms) {
  const el = $('toast');
  // cancel both the pending fade and the pending hide of a previous toast
  clearTimeout(toast._t); clearTimeout(toast._h);
  el.textContent = msg;
  el.hidden = false;
  requestAnimationFrame(() => el.classList.add('show'));
  toast._t = setTimeout(() => { el.classList.remove('show'); toast._h = setTimeout(() => { el.hidden = true; }, 300); }, ms || 2600);
}

/* ------------------------------ settings ------------------------------ */
const DEFAULTS = {
  camera: 'environment',   // 'environment' (rear) | 'user' (front)
  orientation: 'auto',     // 'auto' | 'portrait' (vertical video) | 'landscape' (horizontal video)
  resolution: '1080p',
  fps: 30,
  bitrateMbps: 12,
  videoFormat: 'webm',     // 'webm' (VP8) | 'mp4' (H.264: always the phone's hardware encoder)
  audio: false,
  mirror: true,            // mirror front-camera preview (display only)
  format: 'both',          // sensor log format: 'both' | 'json' | 'csv'
  sensorRateHz: 50,
  segSeconds: 60,          // loop segment length, 0 = single file
  keepSegs: 12,            // loop retention: max segments kept
  maxGB: 8,                // loop retention: cap on GyroCam storage use
  gps: true,
};
const SETTINGS_KEY = 'gyrocam.settings.v1';

function loadSettings() {
  let s;
  try { s = JSON.parse(localStorage.getItem(SETTINGS_KEY) || '{}') || {}; }
  catch (e) { s = {}; }
  const out = Object.assign({}, DEFAULTS);
  for (const k of Object.keys(DEFAULTS)) {
    if (s[k] !== undefined) out[k] = s[k];
  }
  return out;
}
let settings = loadSettings();
const persistSettings = () => localStorage.setItem(SETTINGS_KEY, JSON.stringify(settings));

const RES = {
  '2160p': { w: 3840, h: 2160 },
  '1440p': { w: 2560, h: 1440 },
  '1080p': { w: 1920, h: 1080 },
  '720p': { w: 1280, h: 720 },
  '480p': { w: 854, h: 480 },
};

/* ------------------------------ state ------------------------------ */
let stream = null;              // active getUserMedia stream
let camTrack = null;
let actual = { w: 0, h: 0, fps: 0, facing: '' };  // what the camera really delivers

let recording = false;          // session active
let segmentOpen = false;        // a segment is being captured right now
let recorder = null;            // MediaRecorder for the open segment
let active = null;              // per-segment `ev` of the open segment (see beginSegment)
let cycling = false;            // a cycle stop was requested, onstop pending
let session = null;             // {gen, base, bytes, segs, saved, uiDone} of the current/last take
let sessionGen = 0;             // bumps per startRecording; segments capture it
let segIndex = 0;               // 1-based within session
let segWall0 = 0;               // Date.now() at segment start
let segDeadline = 0;            // wall-clock ms when the segment must roll
let firstFrameMedia = null;     // mediaTime of the segment's first frame
let hudTimer = 0;
let lastSegStart = 0;           // segWall0 of the last segment opened (late-guard)
let segSaved = false;           // onstop for the open segment already ran
let saveQueue = Promise.resolve();  // segment finalisations run one at a time
let camGen = 0;                 // bumps per startCamera; stale getUserMedia results are dropped
let camDirty = false;           // camera settings changed mid-take: restart camera on stop

let freeBytes = null;
let capToastShown = false;

/* rolling IMU rate estimate */
const rateWin = [];
let lastSampleAt = 0;
let sampleIntervalMs = 20;

/* growable flat Float64Array, `stride` numbers per row (NaN = null): a
 * segment's samples and frames live here instead of one object per event.
 * `r` = rows already consumed (written out) from the front. */
const rowBuf = (stride) => ({ a: new Float64Array(stride * 1024), n: 0, r: 0, stride });
// reserve one row and return its offset; read `b.a` after this (it may grow)
function rowAlloc(b) {
  if ((b.n + 1) * b.stride > b.a.length) {
    const g = new Float64Array(b.a.length * 2);
    g.set(b.a);
    b.a = g;
  }
  return b.n++ * b.stride;
}
const nz = (x) => (x == null ? NaN : +x);
// 3-decimal text of a stored value, '' for null/NaN/Infinity
const r3 = (v) => (isFinite(v) ? String(+v.toFixed(3)) : '');

/* ------------------------------ storage ledger ------------------------------ */
const LEDGER_KEY = 'gyrocam.ledger.v1';
let ledger = { entries: [], bytes: 0 };
try {
  const raw = JSON.parse(localStorage.getItem(LEDGER_KEY) || 'null');
  if (raw && Array.isArray(raw.entries)) ledger = raw;
} catch (e) { /* fresh */ }

const saveLedger = () => localStorage.setItem(LEDGER_KEY, JSON.stringify(ledger));

function ledgerAdd(entry) {
  ledger.entries.push(entry);
  ledger.bytes += entry.bytes || 0;
  saveLedger();
}

async function runRetention() {
  const maxBytes = Math.max(0.5, settings.maxGB) * 1e9;
  const keep = Math.max(1, settings.keepSegs);
  const P = PLUGINS();
  let pruned = 0;
  const doomed = [];
  while (ledger.entries.length > keep || (ledger.bytes > maxBytes && ledger.entries.length > 1)) {
    const e = ledger.entries.shift();
    ledger.bytes -= e.bytes || 0;
    if (Array.isArray(e.uris)) for (const uri of e.uris) if (uri) doomed.push(uri);
    pruned++;
  }
  if (!pruned) return 0;
  // one native call for every file, not one round trip each
  if (doomed.length && P && P.FileSave) {
    try { await P.FileSave.deleteMany({ uris: doomed }); } catch (err) { /* already gone */ }
  }
  saveLedger();
  return pruned;
}

/* ------------------------------ camera ------------------------------ */
function stopStream() {
  if (stream) {
    for (const t of stream.getTracks()) { try { t.stop(); } catch (e) { /* ignore */ } }
    stream = null;
  }
  camTrack = null;
  $('preview').srcObject = null;
}

function showErr(title, hint) {
  $('errMsg').textContent = title;
  $('errHint').textContent = hint || 'Check that the camera is not used by another app, then retry.';
  $('errOverlay').hidden = false;
}
const hideErr = () => { $('errOverlay').hidden = true; };

async function startCamera() {
  const gen = ++camGen;
  // release the previous camera before asking for a new one — a track kept
  // alive holds the device and makes every subsequent getUserMedia fail
  // (the "Retry" loop that never recovers)
  stopStream();
  if (!(navigator.mediaDevices && navigator.mediaDevices.getUserMedia)) {
    showErr('Camera unavailable', 'This WebView exposes no mediaDevices API (secure context required).');
    return;
  }

  const res = RES[settings.resolution] || RES['1080p'];
  const video = {
    facingMode: { ideal: settings.camera },
    width: { ideal: res.w },
    height: { ideal: res.h },
    frameRate: { ideal: settings.fps },
  };
  // a newer startCamera ran while we awaited: drop (and release) our result
  const stale = (m) => {
    if (gen === camGen) return false;
    if (m) for (const t of m.getTracks()) { try { t.stop(); } catch (e) { /* ignore */ } }
    return true;
  };
  let media;
  try {
    media = await navigator.mediaDevices.getUserMedia({ audio: settings.audio, video });
  } catch (err1) {
    if (stale()) return;
    if (settings.audio) {
      try {
        media = await navigator.mediaDevices.getUserMedia({ audio: false, video });
        if (stale(media)) return;
        toast('Microphone unavailable — recording without audio');
      } catch (err2) { if (!stale()) showErr('Camera unavailable', String(err2 && err2.message || err2)); return; }
    } else { showErr('Camera unavailable', String(err1 && err1.message || err1)); return; }
  }
  if (stale(media)) return;

  stream = media;
  camTrack = media.getVideoTracks()[0] || null;
  $('preview').srcObject = media;

  if (camTrack) {
    const ts = (typeof camTrack.getSettings === 'function') ? camTrack.getSettings() : {};
    actual = {
      w: ts.width || res.w,
      h: ts.height || res.h,
      fps: Math.round(ts.frameRate || settings.fps),
      facing: ts.facingMode || settings.camera,
    };
    const liveTrack = camTrack;
    camTrack.addEventListener('ended', () => {
      // only relevant if this track is still the live one
      if (camTrack !== liveTrack) return;
      if (recording) stopRecording(true);   // no frames left to record: save and end the take
      stopStream();
      showErr('Camera disconnected', 'The camera stream ended. Retry to restart it.');
    });
  } else {
    actual = { w: res.w, h: res.h, fps: settings.fps, facing: settings.camera };
  }

  $('preview').classList.toggle('mirror', settings.camera === 'user' && settings.mirror);
  hideErr();
  renderHud();

  // frames come rotated to match the display: compare sizes either way round
  if (Math.max(actual.w, actual.h) !== res.w || Math.min(actual.w, actual.h) !== res.h || actual.fps !== settings.fps) {
    toast(`Camera delivered ${actual.w}×${actual.h}@${actual.fps} — device limit reached`);
  }
}

// the camera rotates its frames with the display (an orientation lock, or
// Auto following the device): report the size the preview really gets
$('preview').addEventListener('resize', () => {
  const v = $('preview');
  if (!stream || !v.videoWidth || !v.videoHeight) return;
  if (v.videoWidth === actual.w && v.videoHeight === actual.h) return;
  actual.w = v.videoWidth; actual.h = v.videoHeight;
  renderHud();
});

/* ------------------------------ orientation ------------------------------ */
// Locking the screen decides whether video comes out vertical or horizontal.
// Resolves false if the lock could not be applied.
async function applyOrientation() {
  const mode = settings.orientation;
  const P = PLUGINS();
  if (P && P.Orientation) {
    try { await P.Orientation.lock({ mode }); return true; } catch (e) { return false; }
  }
  // browser: Screen Orientation API, usually only allowed in fullscreen
  const so = screen.orientation;
  if (!so) return mode === 'auto';
  try {
    if (mode === 'auto') { if (so.unlock) so.unlock(); }
    else await so.lock(mode);
    return true;
  } catch (e) { return false; }
}
const screenIsPortrait = () => window.innerHeight >= window.innerWidth;

/* ------------------------------ frame clock ------------------------------ */
(function attachFrameClock() {
  const video = $('preview');
  if (!('requestVideoFrameCallback' in video)) return; // no per-frame stamps available
  const onFrame = (now, meta) => {
    if (segmentOpen && active) {
      const media = meta.mediaTime || 0;
      if (firstFrameMedia == null) firstFrameMedia = media;
      // stamp when the camera captured the frame, not when this callback got
      // to run: a busy main thread delays callbacks, not captures
      const age = meta.captureTime > 0 ? performance.now() - meta.captureTime : 0;
      const F = active.frames;
      const o = rowAlloc(F);
      F.a[o] = Math.round(Date.now() - (age >= 0 && age < 1000 ? age : 0) - segWall0);
      F.a[o + 1] = media - firstFrameMedia;
    }
    video.requestVideoFrameCallback(onFrame);
  };
  video.requestVideoFrameCallback(onFrame);
})();

/* ------------------------------ motion sensors ------------------------------ */
function onMotion(e) {
  const now = Date.now();
  if (!segmentOpen || !active) return;
  if (now - lastSampleAt < sampleIntervalMs - 2) return;

  const a = e.accelerationIncludingGravity;
  const r = e.rotationRate;
  if (!a || !r) return;
  if (a.x == null && a.y == null && a.z == null) return;

  lastSampleAt = now;
  // raw values; rounding happens once, when the row is written out
  const S = active.samples;
  const o = rowAlloc(S);
  const A = S.a;
  A[o] = now - segWall0;
  A[o + 1] = nz(a.x); A[o + 2] = nz(a.y); A[o + 3] = nz(a.z);
  A[o + 4] = nz(r.alpha); A[o + 5] = nz(r.beta); A[o + 6] = nz(r.gamma);

  // rolling ~1 s rate estimate
  rateWin.push(now);
  while (rateWin.length && now - rateWin[0] > 1000) rateWin.shift();
}

// the listener keeps the accelerometer and gyro powered: attach it only
// while a take is running
let motionOn = false;
function setMotion(on) {
  if (on === motionOn) return;
  motionOn = on;
  if (on) window.addEventListener('devicemotion', onMotion);
  else { window.removeEventListener('devicemotion', onMotion); rateWin.length = 0; }
}

/* ------------------------------ GPS ------------------------------ */
let gpsWatch = null;
let gpsWatchPending = false;    // native watchPosition registration in flight
let webGeoWatch = null;
let lastFix = null;
let gpsError = false;

function handleFix(pos) {
  gpsError = false;
  const c = pos.coords;
  const f = (x, d) => (x == null || !isFinite(x)) ? null : +(+x).toFixed(d);
  lastFix = {
    lat: f(c.latitude, 6), lon: f(c.longitude, 6),
    spd: f(c.speed, 2), hdg: c.heading == null ? null : Math.round(c.heading),
    acc: c.accuracy == null ? null : Math.round(c.accuracy),
  };
  if (segmentOpen && active && lastFix) {
    active.gpsFixes.push(Object.assign({ t: Date.now() - segWall0 }, lastFix));
  }
  renderHud();
}

function clearNativeWatch(P, id) {
  try { Promise.resolve(P.Geolocation.clearWatch({ id })).catch(() => { /* ignore */ }); } catch (e) { /* ignore */ }
}

async function syncGps() {
  const P = PLUGINS();
  if (settings.gps) {
    if (P && P.Geolocation) {
      if (gpsWatch != null || gpsWatchPending) return;   // registered, or registering
      gpsWatchPending = true;
      let id = null;
      try {
        id = await P.Geolocation.watchPosition(
          { enableHighAccuracy: true, timeout: 20000, maximumAge: 2000 },
          (pos, err) => {
            if (!settings.gps) return;
            if (err || !pos) { gpsError = true; lastFix = null; renderHud(); return; }
            handleFix(pos);
          }
        );
      } catch (e) { gpsError = true; }
      gpsWatchPending = false;
      if (id == null) return;
      // GPS was switched off while the watch was being registered
      if (settings.gps && gpsWatch == null) gpsWatch = id; else clearNativeWatch(P, id);
    } else if (!P && navigator.geolocation && webGeoWatch == null) {
      webGeoWatch = navigator.geolocation.watchPosition(handleFix, () => { gpsError = true; lastFix = null; renderHud(); }, { enableHighAccuracy: true, maximumAge: 2000, timeout: 20000 });
    }
  } else {
    if (gpsWatch != null && P && P.Geolocation) { clearNativeWatch(P, gpsWatch); gpsWatch = null; }
    if (webGeoWatch != null && navigator.geolocation) { navigator.geolocation.clearWatch(webGeoWatch); webGeoWatch = null; }
    lastFix = null; gpsError = false; renderHud();
  }
}

/* ------------------------------ recording ------------------------------ */
// MP4 is the riskier choice on Android: there is no software H.264 encoder, so
// it always runs on the phone's hardware encoder, and on some phones the
// WebView's MP4 recorder crashes a few seconds into a take
function pickMime(format) {
  if (!window.MediaRecorder) return '';
  // decide from what the stream really carries (mic may have been denied)
  const hasAudio = !!(stream && stream.getAudioTracks().length);
  const webm = hasAudio
    ? ['video/webm;codecs=vp8,opus', 'video/webm;codecs=vp9,opus', 'video/webm']
    : ['video/webm;codecs=vp8', 'video/webm;codecs=vp9', 'video/webm'];
  const mp4 = hasAudio
    ? ['video/mp4;codecs=avc1.64003E,mp4a.40.2', 'video/mp4']
    : ['video/mp4;codecs=avc1.64003E', 'video/mp4'];
  // the chosen format first, the other as a fallback (Safari has no WebM)
  const cands = format === 'mp4' ? mp4.concat(webm) : webm.concat(mp4);
  for (const m of cands) { try { if (MediaRecorder.isTypeSupported(m)) return m; } catch (e) { /* ignore */ } }
  return '';
}
const extFor = (mime) => /mp4/i.test(mime || '') ? 'mp4' : 'webm';
const FORMAT_NAMES = { webm: 'WebM · VP8', mp4: 'MP4 · H.264' };

// fire-and-forget call to the native CrashGuard plugin (absent in a browser)
function crashGuard(method, args) {
  const P = PLUGINS();
  if (!P || !P.CrashGuard) return;
  try { Promise.resolve(P.CrashGuard[method](args || {})).catch(() => { /* ignore */ }); } catch (e) { /* ignore */ }
}

function sessionId() {
  const d = new Date();
  return `${d.getFullYear()}${pad2(d.getMonth() + 1)}${pad2(d.getDate())}` +
    `_${pad2(d.getHours())}${pad2(d.getMinutes())}${pad2(d.getSeconds())}` +
    (settings.camera === 'user' ? '_F' : '_R');
}

// settings as they were when the segment started (what its JSON reports)
const snapshotCfg = () => ({
  camera: settings.camera, actual: Object.assign({}, actual),
  resolution: settings.resolution, fps: settings.fps, bitrateMbps: settings.bitrateMbps,
  videoFormat: settings.videoFormat,
  audio: !!(stream && stream.getAudioTracks().length),
  sensorRateHz: settings.sensorRateHz, format: settings.format,
});

function beginSegment() {
  if (!recording) return;
  if (!stream) { toast('Camera lost — recording stopped'); stopRecording(true); return; }
  const cfg = snapshotCfg();
  const mime = pickMime(cfg.videoFormat);
  let rec;
  try {
    rec = new MediaRecorder(stream, {
      mimeType: mime || undefined,
      videoBitsPerSecond: Math.round(cfg.bitrateMbps * 1e6),
      audioBitsPerSecond: 128000,
    });
  } catch (e) {
    toast('Cannot start the recorder: ' + (e && e.message ? e.message : e));
    stopRecording(true);
    return;
  }
  // per-segment context: everything this segment gathers lives on `ev`,
  // so a late/duplicate onstop from an older recorder can never corrupt
  // or re-save another segment's data.
  const myStart = Date.now();
  const seg = segIndex + 1;
  const ev = {
    sess: session, seg, base: `${session.base}_seg${pad2(seg)}`, start: myStart, cfg, mime: '',
    video: null, json: null, csv: null,           // output sinks (see openSink)
    samples: rowBuf(7), frames: rowBuf(2), gpsFixes: [],
    logged: 0, fi: 0, gi: 0, flushedAt: myStart,  // log flush progress (see flushLog)
    sealed: false, waitFrom: 0,
  };
  recorder = rec;
  active = ev;
  segSaved = false;
  lastSegStart = myStart;
  segIndex = seg;
  segWall0 = myStart;
  segDeadline = settings.segSeconds > 0 ? myStart + settings.segSeconds * 1000 : Infinity;
  sampleIntervalMs = 1000 / Math.max(5, cfg.sensorRateHz);

  rec.ondataavailable = (e) => {
    if (!e.data || !e.data.size || ev.sealed || !ev.video) return;
    sinkWrite(ev.video, e.data);   // native: streamed out as it arrives, in order
  };
  rec.onstop = () => onSegmentStop(myStart, rec, ev);
  rec.onerror = () => {
    if (recorder !== rec) return;   // stale recorder — ignore
    toast('Recorder hiccup — rolling a new segment');
    // the implicit stop fires onstop, which saves and rolls; if it never
    // does, the tick() watchdog recovers the session.
  };
  try { rec.start(1000); } catch (e) {
    if (recorder === rec) { recorder = null; active = null; }
    segmentOpen = false;
    toast('Recorder failed to start: ' + (e && e.message ? e.message : e));
    stopRecording(true);
    return;
  }
  ev.mime = rec.mimeType || mime || 'video/mp4';
  const fmt = extFor(ev.mime);
  if (fmt !== cfg.videoFormat && !session.fmtWarned) {
    // the chosen format isn't available here: say so rather than switch silently
    session.fmtWarned = true;
    toast(`${FORMAT_NAMES[cfg.videoFormat] || cfg.videoFormat} isn’t available here — recording ${FORMAT_NAMES[fmt]}`, 4200);
  }
  // if the app dies during this segment, the next launch learns which format was recording
  crashGuard('arm', { format: fmt });
  // MediaStore gets the bare type ("video/webm", not "video/webm;codecs=vp8")
  ev.video = openSink(`${ev.base}.${fmt}`, ev.mime.split(';')[0], 'Video write failed — this segment is lost');
  // sensor logs are written while recording too (see flushLog), so a long
  // take never holds its whole log in memory
  if (cfg.format !== 'csv') {
    ev.json = openSink(`${ev.base}.json`, 'application/json', 'Sensor log (JSON) write failed');
    sinkWrite(ev.json, jsonHead(ev));
  }
  if (cfg.format !== 'json') {
    ev.csv = openSink(`${ev.base}.csv`, 'text/csv', 'Sensor log (CSV) write failed');
    sinkWrite(ev.csv, CSV_HEAD + '\n');
  }
  firstFrameMedia = null;
  lastSampleAt = 0;
  segmentOpen = true;
  renderHud();
}

function cycleSegment() {
  if (!recording || settings.segSeconds <= 0) return;
  if (cycling) return;
  if (!recorder || recorder.state === 'inactive') {
    // an inactive recorder with an open segment is awaiting onstop (watchdog's job)
    if (!segmentOpen) beginSegment();
    return;
  }
  cycling = true;
  try { recorder.stop(); } catch (e) { onSegmentStop(lastSegStart, recorder, active); }
}

function onSegmentStop(myStart, rec, ev) {
  // accept only the current segment's stop; a late/duplicate stop of an
  // already-replaced recorder must not re-save or clear the new one
  if (!ev || rec !== recorder || myStart !== lastSegStart) return;
  if (segSaved) return;
  segSaved = true;

  ev.sealed = true;   // chunks arriving from here on are dropped
  ev.dur = Math.max(0, (Date.now() - myStart) / 1000);
  segmentOpen = false;
  active = null;
  cycling = false;

  const sess = ev.sess;
  queueSave(ev);
  // roll straight on (cycle, recorder error, watchdog) — the save above
  // finalises in the background
  if (recording && sess.gen === sessionGen) beginSegment();
  else if (!recording) finishStopUi(sess);
  renderHud();
}

// watchdog: onstop never arrived — save what the segment gathered, move on
function recoverSegment() {
  const rec = recorder;
  toast('Recorder stalled — starting a new segment');
  onSegmentStop(lastSegStart, rec, active);
  try { if (rec && rec.state !== 'inactive') rec.stop(); } catch (e) { /* ignore */ }
}

function queueSave(ev) {
  const p = saveQueue.then(() => saveSegment(ev)).catch((err) => {
    console.error('GyroCam: saving segment failed', err);
    toast('Could not save this segment: ' + (err && err.message ? err.message : err), 4200);
  });
  saveQueue = p;
  ev.sess.saved = p;   // the queue is serial: the last save of a session settles last
  return p;
}

function startRecording() {
  if (recording) return;
  if (!stream) { toast('Camera not ready yet'); return; }
  if (!window.MediaRecorder) { toast('MediaRecorder is unavailable in this WebView'); return; }

  // the previous take's final onstop is still pending: save it now
  if (active && recorder) onSegmentStop(lastSegStart, recorder, active);

  recording = true;
  sessionGen++;
  session = { gen: sessionGen, base: sessionId(), bytes: 0, segs: 0, saved: Promise.resolve(), uiDone: false };
  segIndex = 0;
  cycling = false;
  capToastShown = false;
  setMotion(true);

  beginSegment();
  if (!recording) return;   // recorder failed to start
  if (hudTimer) clearInterval(hudTimer);
  hudTimer = setInterval(tick, 250);
  tick();
  if (!session.fmtWarned) toast('Recording — files go to Movies/GyroCam');   // else keep the format notice up
}

function stopRecording(silent) {
  if (!recording) return;
  recording = false;
  if (hudTimer) { clearInterval(hudTimer); hudTimer = 0; }
  const rec = recorder, ev = active, start = lastSegStart;
  if (ev && rec && rec.state !== 'inactive') {
    try { rec.stop(); } catch (e) { onSegmentStop(start, rec, ev); }
    // onstop normally lands first (guards make this a no-op); if lost, save anyway
    setTimeout(() => onSegmentStop(start, rec, ev), 4000);
  } else if (ev) {
    // recorder already inactive: its last dataavailable/onstop may still be
    // queued — give them a moment before running the save path manually
    setTimeout(() => onSegmentStop(start, rec, ev), 1000);
  } else {
    try { if (rec && rec.state !== 'inactive') rec.stop(); } catch (e) { /* ignore */ }
    finishStopUi(session);
  }
  renderHud();
}

function tick() {
  if (!recording) return;
  const now = Date.now();
  if (segmentOpen && active && recorder && (cycling || recorder.state === 'inactive')) {
    // a stop is pending (cycle or recorder died); recover if onstop is lost
    if (!active.waitFrom) active.waitFrom = now;
    else if (now - active.waitFrom > 4000) recoverSegment();
  } else if (settings.segSeconds > 0 && segmentOpen && now >= segDeadline) {
    cycleSegment();
  }
  if (segmentOpen && active) {
    if (now - active.flushedAt >= 2000) flushLog(active);
    // native writes falling behind the encoder: the queue (and memory) grows
    const v = active.video;
    if (v && v.chain && !session.slowWarned &&
        v.bytes - v.win.acked > Math.max(16e6, active.cfg.bitrateMbps * 1e6 / 8 * 4)) {
      session.slowWarned = true;
      toast('Storage can’t keep up with this bitrate — lower it in Settings', 5000);
    }
  }
  renderHud();
}

async function finishStopUi(sess) {
  if (!sess || sess.uiDone) return;
  sess.uiDone = true;
  if (sess === session && !recording) { segmentOpen = false; recorder = null; active = null; cycling = false; }
  if (!recording) { setMotion(false); crashGuard('disarm'); }   // the last recorder has stopped cleanly
  renderHud();
  await sess.saved;   // report totals only once every save of the take landed
  if (sess.gen !== sessionGen || recording) return;   // a new take started meanwhile
  renderHud();
  if (sess.segs > 0) {
    toast(`Saved ${sess.segs} segment${sess.segs === 1 ? '' : 's'} · ${fmtMB(sess.bytes)} in Movies/GyroCam`, 3600);
  } else {
    toast('Nothing saved — segments were empty or saving failed', 3600);
  }
  if (camDirty) { camDirty = false; startCamera(); }
}

/* ------------------------------ file writing ------------------------------ */
// bytes per native write; small slices keep the peak footprint of a write
// bounded no matter how large a recorder chunk or log file is
const SLICE = 1024 * 1024;
// pipe writes in flight per file; the native side writes them in arrival order
const PIPE_DEPTH = 3;

function blobToBase64(blob) {
  return new Promise((resolve, reject) => {
    const fr = new FileReader();
    fr.onload = () => { const s = String(fr.result); resolve(s.slice(s.indexOf(',') + 1)); };
    fr.onerror = () => reject(fr.error);
    fr.readAsDataURL(blob);
  });
}

// binary pipe to FileSave (injected by the native plugin when the WebView
// supports ArrayBuffer messages): raw bytes, no base64, no JSON bridge.
// Message: [u32 id][u32 uriLen][uri utf-8][payload]; reply "id:ok" | "id:err:msg".
const pipe = (() => {
  const port = window.GyroCamPipe;
  if (!PLUGINS() || !port || typeof port.postMessage !== 'function') return null;
  const waiting = new Map();
  port.onmessage = (e) => {
    const msg = String(e.data);
    const i = msg.indexOf(':');
    const w = waiting.get(+msg.slice(0, i));
    if (!w) return;
    waiting.delete(+msg.slice(0, i));
    clearTimeout(w.timer);
    const rest = msg.slice(i + 1);
    if (rest === 'ok') w.resolve(); else w.reject(new Error(rest.replace(/^err:/, '')));
  };
  return { port, waiting, seq: 0, broken: false };
})();

// post one slice to the pipe; resolves once posted, to {ack}: a promise
// settled by the native reply. Throws `pipeRefused` if the WebView rejects
// ArrayBuffer messages.
async function pipePost(uri, part) {
  const id = ++pipe.seq;
  const uriBytes = new TextEncoder().encode(uri);
  const head = new DataView(new ArrayBuffer(8));
  head.setUint32(0, id);
  head.setUint32(4, uriBytes.length);
  const buf = await new Blob([head, uriBytes, part]).arrayBuffer();
  let w;
  const ack = new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      pipe.waiting.delete(id);
      reject(new Error('native write timed out'));
    }, 20000);
    w = { resolve, reject, timer };
  });
  pipe.waiting.set(id, w);
  try { pipe.port.postMessage(buf); } catch (e) {
    clearTimeout(w.timer);
    pipe.waiting.delete(id);
    pipe.broken = true;   // WebView refused the ArrayBuffer: use the bridge from now on
    throw Object.assign(e, { pipeRefused: true });
  }
  return { ack };
}

// per-file write window: pipe writes posted but not acknowledged yet
const newWin = () => ({ pending: new Set(), acked: 0, err: null });

async function drainWin(win) {
  await Promise.all(Array.from(win.pending));
  if (win.err) throw win.err;
}

// append a blob to an open native file slice by slice, with up to PIPE_DEPTH
// pipe writes in flight. Resolves once every slice is posted; drainWin()
// waits for them to land. `stop()` aborts between slices.
async function appendBlob(uri, blob, stop, win) {
  const P = PLUGINS();
  for (let off = 0; off < blob.size; off += SLICE) {
    if (stop && stop()) return;
    if (win.err) throw win.err;
    const part = blob.slice(off, Math.min(off + SLICE, blob.size));
    if (pipe && !pipe.broken) {
      while (win.pending.size >= PIPE_DEPTH) await Promise.race(win.pending);
      if (win.err) throw win.err;
      if (stop && stop()) return;
      let posted = null;
      try { posted = await pipePost(uri, part); } catch (e) { if (!e.pipeRefused) throw e; }
      if (posted) {
        const p = posted.ack
          .then(() => { win.acked += part.size; }, (e) => { if (!win.err) win.err = e; })
          .then(() => { win.pending.delete(p); });
        win.pending.add(p);
        continue;
      }
      await drainWin(win);   // the bridge must not overtake pipe writes still in flight
    }
    const b64 = await blobToBase64(part);
    if (stop && stop()) return;
    await P.FileSave.append({ uri, b64, close: false });
    win.acked += part.size;
  }
}

async function deleteUri(uri) {
  const P = PLUGINS();
  if (!uri || !(P && P.FileSave)) return;
  try { await P.FileSave.delete({ uri }); } catch (e) { /* already gone */ }
}

// One output file of a segment (video, JSON or CSV log). Native: created up
// front and written while recording, through an ordered chain of appends.
// Browser: buffered, then downloaded when the segment closes.
function openSink(name, mime, failMsg) {
  const P = PLUGINS();
  const s = { name, mime, failMsg, uri: null, chain: null, win: newWin(), bytes: 0, failed: false, parts: [] };
  if (P && P.FileSave) {
    s.chain = P.FileSave.insert({ name, mime, subDir: 'GyroCam' })
      .then((r) => { s.uri = r.uri; })
      .catch((err) => sinkFail(s, err));
  }
  return s;
}

function sinkWrite(s, data) {
  if (s.failed) return;
  const blob = typeof data === 'string' ? new Blob([data]) : data;
  if (!blob.size) return;
  s.bytes += blob.size;
  if (!s.chain) { s.parts.push(blob); return; }
  s.chain = s.chain
    .then(() => { if (!s.failed && s.uri) return appendBlob(s.uri, blob, () => s.failed, s.win); })
    .catch((err) => sinkFail(s, err));
}

// a write failed: say so once, stop sending, drop the partial file
function sinkFail(s, err) {
  if (s.failed) return;
  s.failed = true;
  console.error('GyroCam: ' + s.failMsg, err);
  toast(s.failMsg + ': ' + (err && err.message ? err.message : err), 4200);
  const uri = s.uri;
  s.uri = null;
  deleteUri(uri);
}

function download(blob, name) {
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = name;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(a.href), 60000);
}

// let the queued writes land, then close and publish the file. Resolves
// true when the file was kept (browser: downloaded).
async function closeSink(s) {
  if (!s.chain) {
    if (!s.bytes) return false;
    download(new Blob(s.parts, { type: s.mime }), s.name);
    s.parts = [];
    return true;
  }
  await s.chain;
  if (!s.failed) { try { await drainWin(s.win); } catch (err) { sinkFail(s, err); } }
  if (s.failed || !s.uri) return false;   // already reported and deleted by sinkFail
  if (!s.bytes) { await deleteUri(s.uri); return false; }
  // markDone closes the stream and publishes the file in one call
  try { await PLUGINS().FileSave.markDone({ uri: s.uri }); } catch (err) { await deleteUri(s.uri); throw err; }
  return true;
}

// yield to the event loop once the sinks' queued writes are posted, so
// bulk log output neither blocks the main thread nor piles up in memory
const settle = (...sinks) =>
  Promise.all(sinks.map((s) => s && s.chain)).then(() => new Promise((r) => setTimeout(r, 0)));

/* ---- sensor logs: written while recording ---- */
const CSV_HEAD = 't_ms,media_time_s,ax,ay,az,ra,rb,rg,lat,lon,speed_mps,heading_deg';
const FRAME_GAP = 150;   // ms — frame stamp attached to nearest sample
const GPS_GAP = 2500;    // ms — fix attached to nearest sample
// a sample is written out once it is this old: its nearest frame (stamped
// at capture, <1 s before arrival) and GPS fix (stamped on arrival) are in
const LOG_LAG = 3000;
const LOG_ROWS = 4096;   // rows formatted per main-thread slice
const cn = (x) => (x == null ? '' : String(x));

// everything known when the segment starts; samples stream in after it and
// the keys known only at the end (frames, gps, sensors, duration_s) follow
// them — JSON key order carries no meaning
function jsonHead(ev) {
  const cfg = ev.cfg;
  const head = JSON.stringify({
    format: 'gyrocam-sensors',
    version: 1,
    app: 'GyroCam ' + APP_VERSION,
    session: ev.sess.base,
    segment: ev.seg,
    video_file: ev.video.name,
    started_at: new Date(ev.start).toISOString(),
    camera: { selected: cfg.camera, actual: cfg.actual },
    video_settings: {
      resolution: cfg.resolution, fps: cfg.fps,
      bitrate_mbps: cfg.bitrateMbps, audio: cfg.audio, mime: ev.mime,
    },
  });
  return head.slice(0, -1) + ',\n"samples":[';
}

// write out pending samples that are LOG_LAG old (all: every pending one, at
// the segment's end), at most LOG_ROWS per call; the CSV gets each sample's
// nearest frame and GPS fix joined on
function flushLog(ev, all) {
  ev.flushedAt = Date.now();
  const S = ev.samples, A = S.a;
  const cut = all ? Infinity : ev.flushedAt - ev.start - LOG_LAG;
  const from = S.r;
  let to = from;
  while (to < S.n && to - from < LOG_ROWS && A[to * 7] <= cut) to++;
  if (to === from) return;
  const F = ev.frames.a, nF = ev.frames.n, G = ev.gpsFixes;
  let js = '', cs = '';
  for (let i = from; i < to; i++) {
    const o = i * 7, t = A[o];
    const ax = r3(A[o + 1]), ay = r3(A[o + 2]), az = r3(A[o + 3]);
    const ra = r3(A[o + 4]), rb = r3(A[o + 5]), rg = r3(A[o + 6]);
    if (ev.json) {
      js += (ev.logged ? ',\n' : '\n') +
        `{"t":${t},"ax":${ax || 'null'},"ay":${ay || 'null'},"az":${az || 'null'},` +
        `"ra":${ra || 'null'},"rb":${rb || 'null'},"rg":${rg || 'null'}}`;
    }
    ev.logged++;
    if (ev.csv) {
      // samples come in time order, so the nearest frame / fix only moves forward
      while (ev.fi + 1 < nF && Math.abs(F[(ev.fi + 1) * 2] - t) < Math.abs(F[ev.fi * 2] - t)) ev.fi++;
      while (ev.gi + 1 < G.length && Math.abs(G[ev.gi + 1].t - t) < Math.abs(G[ev.gi].t - t)) ev.gi++;
      const fm = nF && Math.abs(F[ev.fi * 2] - t) <= FRAME_GAP ? r3(F[ev.fi * 2 + 1]) : '';
      const gp = G.length && Math.abs(G[ev.gi].t - t) <= GPS_GAP ? G[ev.gi] : null;
      cs += `${t},${fm},${ax},${ay},${az},${ra},${rb},${rg},` +
        (gp ? `${cn(gp.lat)},${cn(gp.lon)},${cn(gp.spd)},${cn(gp.hdg)}` : ',,,') + '\n';
    }
  }
  S.r = to;
  // drop written rows once they are at least half the buffer (amortised O(1))
  if (S.r * 2 >= S.n) { A.copyWithin(0, S.r * 7, S.n * 7); S.n -= S.r; S.r = 0; }
  if (ev.json) sinkWrite(ev.json, js);
  if (ev.csv) sinkWrite(ev.csv, cs);
}

async function writeJsonTail(ev) {
  const s = ev.json, F = ev.frames;
  let js = '\n],\n"frames":[';
  for (let k = 0; k < F.n; k++) {
    js += (k ? ',\n' : '\n') + `{"t":${F.a[k * 2]},"media_time":${r3(F.a[k * 2 + 1]) || 'null'}}`;
    if ((k + 1) % LOG_ROWS === 0) { sinkWrite(s, js); js = ''; await settle(s); }
  }
  js += '\n],\n"gps":[' + ev.gpsFixes.map((g) => '\n' + JSON.stringify(g)).join(',') + '\n],\n' +
    JSON.stringify({
      sensors: {
        requested_rate_hz: ev.cfg.sensorRateHz,
        received_samples: ev.logged,
        units: {
          t: 'ms since segment start (wall clock)',
          ax_ay_az: 'm/s^2, including gravity (DeviceMotion accelerationIncludingGravity)',
          ra_rb_rg: 'deg/s rotation rate (alpha=z, beta=x, gamma=y axes)',
          media_time: 's on the video element timeline, relative to this segment',
        },
      },
      duration_s: +(ev.dur || 0).toFixed(2),
    }).slice(1) + '\n';
  sinkWrite(s, js);
}

async function saveSegment(ev) {
  const sinks = [ev.video, ev.json, ev.csv];
  const uris = [];
  let wrote = 0;
  let failure = null;
  try {
    // the rest of the log, in slices: the next segment's frame and sensor
    // callbacks keep running in between
    while (ev.samples.n > ev.samples.r) { flushLog(ev, true); await settle(ev.json, ev.csv); }
    if (ev.json) await writeJsonTail(ev);
    // close all three at once: the native calls queue up instead of
    // waiting on each other's round trip
    const done = await Promise.allSettled(sinks.map((s) => (s ? closeSink(s) : false)));
    done.forEach((d, i) => {
      if (d.status === 'rejected') { failure = failure || d.reason; return; }
      if (!d.value) return;
      const s = sinks[i];
      if (s.uri) uris.push(s.uri);
      wrote += s.bytes;
      if (s === ev.video) ev.sess.segs++;
    });
    if (ev.video && !ev.video.failed && !ev.video.bytes) toast('Empty segment skipped (encoder produced no data)');
  } finally {
    // whatever made it to disk goes into the ledger, so retention can reach it
    if (wrote > 0 || uris.length) ledgerAdd({ ts: Date.now(), base: ev.base, bytes: wrote, uris });
    ev.sess.bytes += wrote;
  }
  await runRetention();
  if (failure) throw failure;
}

/* ------------------------------ storage stats ------------------------------ */
async function refreshStorage() {
  const P = PLUGINS();
  if (P && P.FileSave) {
    try {
      const s = await P.FileSave.storageStats({});
      // JS null (plugin sends null when the stat is unavailable); guard
      // against legacy -1 too
      freeBytes = s && s.availableBytes != null && s.availableBytes >= 0 ? s.availableBytes : null;
    } catch (e) { freeBytes = null; }
  } else if (navigator.storage && navigator.storage.estimate) {
    try { const q = await navigator.storage.estimate(); freeBytes = q.quota - (q.usage || 0); } catch (e) { /* ignore */ }
  }
  if (freeBytes != null && freeBytes < 0) freeBytes = null; // quota unknown
  renderHud();
}

/* ------------------------------ HUD ------------------------------ */
// every DOM write invalidates style/layout: write a HUD value only when it
// changed (what: 'text' | 'html' | 'style.<prop>' | attribute name)
const hudLast = {};
function hud(id, what, val) {
  const k = id + ':' + what;
  if (hudLast[k] === val) return;
  hudLast[k] = val;
  const el = $(id);
  if (what === 'text') el.textContent = val;
  else if (what === 'html') el.innerHTML = val;
  else if (what.startsWith('style.')) el.style[what.slice(6)] = val;
  else el.setAttribute(what, val);
}

function renderHud() {
  const on = recording && segmentOpen;
  $('recBadge').classList.toggle('on', on);
  hud('recLabel', 'text', on ? 'REC' : (recording ? '…' : 'STANDBY'));
  $('btnRec').classList.toggle('on', recording);
  hud('btnRec', 'aria-pressed', recording ? 'true' : 'false');

  const segElapsed = segmentOpen ? Math.max(0, (Date.now() - segWall0) / 1000) : 0;
  hud('recClock', 'text', `${pad2(Math.floor(segElapsed / 60))}:${pad2(Math.floor(segElapsed % 60))}`);

  hud('segInfo', 'text', recording
    ? (settings.segSeconds > 0 ? `seg ${segIndex} · ${settings.segSeconds}s` : 'single file')
    : 'seg —');

  hud('resInfo', 'text', actual.w
    ? `${actual.w}×${actual.h}@${actual.fps} · ${active ? active.cfg.bitrateMbps : settings.bitrateMbps} Mb/s`
    : '—');

  const now = Date.now();
  while (rateWin.length && now - rateWin[0] > 1000) rateWin.shift();   // sensors may have gone quiet
  hud('imuInfo', 'text', `IMU ${segmentOpen ? (rateWin.length || '—') : '—'} Hz`);

  // always as html, so the cache key stays the same across the three states
  hud('gpsInfo', 'html', !settings.gps ? 'GPS off'
    : lastFix ? `GPS <b>${lastFix.lat},${lastFix.lon}</b> · ${lastFix.spd == null ? '—' : lastFix.spd + ' m/s'}`
    : (gpsError ? 'GPS denied' : 'GPS —'));

  hud('spaceInfo', 'text', `GyroCam ${fmtGB(ledger.bytes)} · free ${freeBytes == null ? '—' : fmtGB(freeBytes)}`);

  const cap = Math.max(0.5, settings.maxGB) * 1e9;
  const fill = $('storeFill');
  const pct = Math.min(100, ledger.bytes / cap * 100);
  // scaleX animates on the compositor; animating width re-runs layout per frame
  hud('storeFill', 'style.transform', `scaleX(${(pct / 100).toFixed(3)})`);
  fill.classList.toggle('warn', pct >= 75 && pct < 97);
  fill.classList.toggle('full', pct >= 97);
  hud('storeFill', 'style.opacity', ledger.bytes > 0 ? '1' : '0.25');
  if (pct >= 97 && !capToastShown && recording) {
    capToastShown = true;
    toast('Storage cap reached — oldest segments are being deleted', 4000);
  }
}

/* ------------------------------ settings sheet ------------------------------ */
function syncInputs() {
  $('set-camera').value = settings.camera;
  $('set-orientation').value = settings.orientation;
  for (const g of $('btnOrient').querySelectorAll('[data-orient]')) g.hidden = g.dataset.orient !== settings.orientation;
  $('btnOrient').title = { auto: 'Orientation: auto', portrait: 'Vertical video', landscape: 'Horizontal video' }[settings.orientation];
  $('set-resolution').value = settings.resolution;
  $('set-fps').value = String(settings.fps);
  $('set-bitrate').value = String(settings.bitrateMbps);
  $('v-bitrate').textContent = settings.bitrateMbps + ' Mb/s';
  $('set-video-format').value = settings.videoFormat;
  $('set-audio').checked = !!settings.audio;
  $('set-mirror').checked = !!settings.mirror;
  $('set-format').value = settings.format;
  $('set-rate').value = String(settings.sensorRateHz);
  $('v-rate').textContent = settings.sensorRateHz + ' Hz';
  $('set-seg').value = String(settings.segSeconds);
  $('set-keep').value = String(settings.keepSegs);
  $('v-keep').textContent = settings.keepSegs + (settings.keepSegs === 2 ? ' (min)' : '');
  $('set-max').value = String(settings.maxGB);
  $('v-max').textContent = settings.maxGB + ' GB';
  $('set-gps').checked = !!settings.gps;
  $('btnMic').setAttribute('aria-pressed', settings.audio ? 'true' : 'false');
  $('btnMic').classList.toggle('off', !settings.audio);
  const P = PLUGINS();
  $('saveLocNote').textContent = P && P.FileSave
    ? 'Files are saved to Movies/GyroCam on the device (visible in Gallery and file managers). Old segments are deleted automatically when the caps above are exceeded.'
    : 'Web preview mode: files are downloaded to your browser’s download folder. Install the Android app for Movies/GyroCam storage and loop retention.';
}

function applySetting(key) {
  switch (key) {
    case 'camera':
      if (recording) toast('Stop recording before switching cameras');
      else startCamera();
      break;
    case 'orientation':
      applyOrientation().then((ok) => {
        if (!ok) toast('This browser can\u2019t lock the screen orientation');
        else toast({ auto: 'Orientation follows the device', portrait: 'Vertical video', landscape: 'Horizontal video' }[settings.orientation]);
      });
      break;
    case 'resolution':
    case 'fps':
    case 'audio':
      // the camera can't restart under a running recorder: do it once the take ends
      if (recording) { camDirty = true; toast((key === 'audio' ? 'Microphone' : 'Camera') + ' change applies when you stop recording'); }
      else if (stream) startCamera();
      break;
    case 'mirror':
      $('preview').classList.toggle('mirror', settings.camera === 'user' && settings.mirror);
      break;
    case 'sensorRateHz':
      // mid-take the rate is per segment (beginSegment), matching its JSON
      if (!recording) sampleIntervalMs = 1000 / Math.max(5, settings.sensorRateHz);
      else toast(settings.segSeconds > 0 ? 'Sensor rate applies from the next segment' : 'Sensor rate applies to the next recording');
      break;
    case 'segSeconds':
      if (recording && segmentOpen) {
        segDeadline = settings.segSeconds > 0 ? segWall0 + settings.segSeconds * 1000 : Infinity;
      }
      break;
    case 'keepSegs':
    case 'maxGB':
      runRetention().then(renderHud);
      break;
    case 'gps':
      syncGps();
      break;
    case 'bitrateMbps':
    case 'videoFormat': {
      const what = key === 'bitrateMbps' ? 'Bitrate' : 'Video format';
      if (recording) toast(settings.segSeconds > 0 ? `${what} applies from the next segment` : `${what} applies to the next recording`);
      break;
    }
    default:
      break;
  }
}

function bindSettings() {
  const map = [
    ['set-camera', 'camera', 'value'],
    ['set-orientation', 'orientation', 'value'],
    ['set-resolution', 'resolution', 'value'],
    ['set-fps', 'fps', 'int'],
    ['set-bitrate', 'bitrateMbps', 'int'],
    ['set-video-format', 'videoFormat', 'value'],
    ['set-audio', 'audio', 'checked'],
    ['set-mirror', 'mirror', 'checked'],
    ['set-format', 'format', 'value'],
    ['set-rate', 'sensorRateHz', 'int'],
    ['set-seg', 'segSeconds', 'int'],
    ['set-keep', 'keepSegs', 'int'],
    ['set-max', 'maxGB', 'float'],
    ['set-gps', 'gps', 'checked'],
  ];
  for (const [id, key, kind] of map) {
    // retention sliders delete files: update the label while dragging,
    // prune only once the value is committed
    const onCommit = key === 'keepSegs' || key === 'maxGB';
    $(id).addEventListener('input', () => {
      const el = $(id);
      if (key === 'camera' && recording) {
        el.value = settings.camera;
        toast('Stop recording before switching cameras');
        return;
      }
      if (key === 'orientation' && recording) {
        el.value = settings.orientation;
        toast('Stop recording before changing orientation');
        return;
      }
      if (kind === 'checked') settings[key] = el.checked;
      else if (kind === 'int') settings[key] = parseInt(el.value, 10);
      else if (kind === 'float') settings[key] = parseFloat(el.value);
      else settings[key] = el.value;
      persistSettings();
      syncInputs();
      if (onCommit) renderHud(); else applySetting(key);
    });
    if (onCommit) $(id).addEventListener('change', () => applySetting(key));
  }
}

/* ------------------------------ sheet open/close ------------------------------ */
let sheetHideT = 0;
function openSheet() {
  clearTimeout(sheetHideT);   // a close still fading out must not hide the reopened sheet
  $('sheet').hidden = false; $('sheetBackdrop').hidden = false;
  requestAnimationFrame(() => { $('sheet').classList.add('show'); $('sheetBackdrop').classList.add('show'); });
}
function closeSheet() {
  $('sheet').classList.remove('show');
  $('sheetBackdrop').classList.remove('show');
  clearTimeout(sheetHideT);
  sheetHideT = setTimeout(() => { $('sheet').hidden = true; $('sheetBackdrop').hidden = true; }, 280);
}

/* ------------------------------ buttons ------------------------------ */
function bindButtons() {
  $('btnRec').addEventListener('click', () => { recording ? stopRecording() : startRecording(); });
  $('btnFlip').addEventListener('click', async () => {
    if (recording) { toast('Stop recording before switching cameras'); return; }
    settings.camera = settings.camera === 'user' ? 'environment' : 'user';
    persistSettings(); syncInputs(); applySetting('camera');
  });
  $('btnOrient').addEventListener('click', () => {
    // a rotated frame size can't change under a running recorder
    if (recording) { toast('Stop recording before changing orientation'); return; }
    const o = settings.orientation;
    // from Auto, switch away from whatever the screen shows now
    settings.orientation = (o === 'auto' ? screenIsPortrait() : o === 'portrait') ? 'landscape' : 'portrait';
    persistSettings(); syncInputs(); applySetting('orientation');
  });
  $('btnMic').addEventListener('click', () => {
    settings.audio = !settings.audio;
    persistSettings(); syncInputs(); applySetting('audio');
    if (!recording) toast(settings.audio ? 'Microphone on' : 'Microphone off');
  });
  $('btnSettings').addEventListener('click', openSheet);
  $('btnCloseSheet').addEventListener('click', closeSheet);
  $('sheetBackdrop').addEventListener('click', closeSheet);
  $('btnRetry').addEventListener('click', async () => {
    hideErr();
    const perms = await ensurePermissions();
    if (perms && perms.camera !== 'granted') {
      // Android stops showing the dialog after repeated denials: only the
      // app's settings page can grant it now
      const P = PLUGINS();
      try { await P.AppPermissions.openSettings(); } catch (e) { /* ignore */ }
      showErr('Camera permission needed', 'Allow Camera (and Microphone, Location) under Permissions, then come back and tap Retry.');
      return;
    }
    startCamera();
  });
}

/* ------------------------------ boot ------------------------------ */
// Ask for every missing runtime permission in one native batch (Retry after a
// revoked grant). Separate overlapping requests (getUserMedia + Geolocation)
// get cancelled by Android, leaving a dialog that never answers until the
// app is restarted. Resolves to the per-permission states, or null in a browser.
async function ensurePermissions() {
  const P = PLUGINS();
  if (!P || !P.AppPermissions) return null;
  try { return await P.AppPermissions.requestAll(); } catch (e) { return null; }
}

window.addEventListener('pageshow', () => { renderHud(); });
document.addEventListener('visibilitychange', () => { if (!document.hidden) refreshStorage(); });

/* ------------------------------ crash recovery ------------------------------ */
// Native notes the video format while a take runs (crashGuard 'arm'). If the
// previous run crashed mid-take, the recorder's format is the prime suspect:
// switch to the other one, unless that has crashed before too. Resolves to a
// message for the user, or ''.
const BAD_FORMATS_KEY = 'gyrocam.badFormats.v1';

async function checkLastExit() {
  const P = PLUGINS();
  if (!P || !P.CrashGuard) return '';
  let r = null;
  try { r = await P.CrashGuard.lastExit(); } catch (e) { return ''; }
  const cause = r && r.cause, fmt = r && r.format;
  if (!cause) return '';
  if (!fmt) return cause === 'renderer-killed' ? '' : 'GyroCam restarted after a crash';
  if (cause === 'renderer-killed') return 'Android closed GyroCam during the last recording (low on memory?)';

  let bad;
  try { bad = JSON.parse(localStorage.getItem(BAD_FORMATS_KEY) || '[]'); } catch (e) { bad = null; }
  if (!Array.isArray(bad)) bad = [];
  if (!bad.includes(fmt)) bad.push(fmt);
  localStorage.setItem(BAD_FORMATS_KEY, JSON.stringify(bad));
  const other = fmt === 'mp4' ? 'webm' : 'mp4';
  const name = FORMAT_NAMES[fmt] || fmt;
  if (settings.videoFormat === fmt && !bad.includes(other)) {
    settings.videoFormat = other;
    persistSettings();
    syncInputs();
    return `The last recording crashed with ${name}. Switched to ${FORMAT_NAMES[other]} (Settings → Video format)`;
  }
  return `The last recording crashed with ${name}` + (bad.includes(other) ? `, and ${FORMAT_NAMES[other]} has crashed before too` : '');
}

/* ------------------------------ onboarding ------------------------------ */
// Splash, then (first launch, or while a required grant is missing) a
// permission page. Resolves once the app may start the camera and GPS.
const ONBOARD_KEY = 'gyrocam.onboarded.v1';
const REQUIRED_PERMS = ['camera', 'storage'];   // storage is only reported on Android <= 9
const SPLASH_MS = 1400;
const wait = (ms) => new Promise((r) => setTimeout(r, ms));

async function checkPermissions() {
  const P = PLUGINS();
  if (!P || !P.AppPermissions) return null;
  try { return await P.AppPermissions.check(); } catch (e) { return null; }
}
const requiredGranted = (st) => REQUIRED_PERMS.every((k) => !(k in st) || st[k] === 'granted');
const allGranted = (st) => Object.keys(st).every((k) => st[k] === 'granted');
// 'denied' from the plugin means Android won't show the dialog again
const requiredBlocked = (st) => REQUIRED_PERMS.some((k) => st[k] === 'denied');

function runOnboarding() {
  return new Promise((resolve) => {
    const ob = $('onboard');
    const btn = $('obAllow');
    const t0 = Date.now();
    let st = null;
    let asked = false;   // a request ran: anything not granted is shown as refused
    let done = false;

    const render = () => {
      for (const li of $('obList').children) {
        const k = li.dataset.perm;
        li.hidden = !(k in st);
        li.classList.remove('asking');
        li.classList.toggle('granted', st[k] === 'granted');
        li.classList.toggle('denied', k in st && st[k] !== 'granted' && (asked || st[k] === 'denied'));
      }
      const hint = $('obHint');
      if (requiredGranted(st)) {
        btn.textContent = 'Continue';
        hint.hidden = !asked || allGranted(st);
        hint.textContent = 'You can still record. Allow the rest later from Android Settings → Apps → GyroCam.';
      } else if (requiredBlocked(st)) {
        btn.textContent = 'Open settings';
        hint.hidden = false;
        hint.textContent = 'Android won\u2019t ask again. Allow Camera under Permissions, then come back here.';
      } else {
        btn.textContent = asked ? 'Try again' : 'Allow access';
        hint.hidden = !asked;
        hint.textContent = 'GyroCam can\u2019t record without the camera.';
      }
    };

    const onVisible = async () => {
      // back from the settings page: pick up what the user changed there
      if (document.hidden || done || !st) return;
      st = (await checkPermissions()) || st;
      render();
    };

    const leave = async () => {
      if (done) return;
      done = true;
      document.removeEventListener('visibilitychange', onVisible);
      await wait(Math.max(0, SPLASH_MS - (Date.now() - t0)));
      ob.classList.add('leaving');
      setTimeout(() => { ob.hidden = true; }, 450);
      resolve();
    };

    btn.addEventListener('click', async () => {
      const P = PLUGINS();
      if (requiredGranted(st)) { localStorage.setItem(ONBOARD_KEY, '1'); leave(); return; }
      if (requiredBlocked(st)) {
        try { await P.AppPermissions.openSettings(); } catch (e) { /* ignore */ }
        return;
      }
      btn.disabled = true;
      for (const li of $('obList').children) {
        if (!li.hidden && st[li.dataset.perm] !== 'granted') li.classList.add('asking');
      }
      try { st = await P.AppPermissions.requestAll(); } catch (e) { st = (await checkPermissions()) || st; }
      asked = true;
      btn.disabled = false;
      render();
      if (allGranted(st)) {
        localStorage.setItem(ONBOARD_KEY, '1');
        await wait(700);   // let the check marks land
        leave();
      }
    });

    (async () => {
      st = await checkPermissions();
      // browser, returning user with the camera, or nothing left to ask
      if (!st || allGranted(st) || (requiredGranted(st) && localStorage.getItem(ONBOARD_KEY))) { leave(); return; }
      render();
      document.addEventListener('visibilitychange', onVisible);
      await wait(Math.max(0, SPLASH_MS - (Date.now() - t0)));
      ob.classList.add('ask');
      $('obPerms').hidden = false;
    })();
  });
}

(async function init() {
  const exitNote = checkLastExit();   // early: a format switch must land before the first take
  bindButtons();
  bindSettings();
  syncInputs();
  applyOrientation();   // before the camera starts, so its first frames are already the right way round
  refreshStorage();
  setInterval(() => { if (!document.hidden) refreshStorage(); }, 15000);   // visibilitychange covers the return
  await runOnboarding();
  $('hud').hidden = false;
  syncGps();
  await startCamera();
  const note = await exitNote;   // after the camera's own toasts, so this one stays up
  if (note) toast(note, 6000);
})();
