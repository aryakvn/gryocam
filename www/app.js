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

function toast(msg, ms) {
  const el = $('toast');
  el.textContent = msg;
  el.hidden = false;
  requestAnimationFrame(() => el.classList.add('show'));
  clearTimeout(toast._t);
  toast._t = setTimeout(() => { el.classList.remove('show'); setTimeout(() => { el.hidden = true; }, 300); }, ms || 2600);
}

/* ------------------------------ settings ------------------------------ */
const DEFAULTS = {
  camera: 'environment',   // 'environment' (rear) | 'user' (front)
  resolution: '1080p',
  fps: 30,
  bitrateMbps: 12,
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
let active = null;              // {frames, samples, gpsFixes} of the open segment
let stopMode = null;            // 'stop' | 'cycle' — what to do once the save lands
let cycling = false;            // re-entry guard for cycleSegment
let stopUiDone = true;          // finishStopUi fires once per session
let sessionBase = '';           // e.g. 20261208_142233_R
let segIndex = 0;               // 1-based within session
let segWall0 = 0;               // Date.now() at segment start
let segDeadline = 0;            // wall-clock ms when the segment must roll
let firstFrameMedia = null;     // mediaTime of the segment's first frame
let lastMime = '';
let hudTimer = 0;
let sessionBytes = 0;           // bytes written this session (for the stop toast)
let sessionSegs = 0;
let lastSegStart = 0;           // segWall0 of the last segment opened (late-guard)
let segSaved = false;           // onstop for the open segment already ran

let freeBytes = null;
let capToastShown = false;

/* rolling IMU rate estimate */
const rateWin = [];
let lastSampleAt = 0;
let sampleIntervalMs = 20;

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
  while (ledger.entries.length > keep || (ledger.bytes > maxBytes && ledger.entries.length > 1)) {
    const e = ledger.entries.shift();
    ledger.bytes -= e.bytes || 0;
    if (P && P.FileSave && Array.isArray(e.uris)) {
      for (const uri of e.uris) {
        if (!uri) continue;
        try { await P.FileSave.delete({ uri }); } catch (err) { /* already gone */ }
      }
    }
    pruned++;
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
  let media;
  try {
    media = await navigator.mediaDevices.getUserMedia({ audio: settings.audio, video });
  } catch (err1) {
    if (settings.audio) {
      try {
        media = await navigator.mediaDevices.getUserMedia({ audio: false, video });
        toast('Microphone unavailable — recording without audio');
      } catch (err2) { showErr('Camera unavailable', String(err2 && err2.message || err2)); return; }
    } else { showErr('Camera unavailable', String(err1 && err1.message || err1)); return; }
  }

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
      stopStream();
      showErr('Camera disconnected', 'The camera stream ended. Retry to restart it.');
    });
  } else {
    actual = { w: res.w, h: res.h, fps: settings.fps, facing: settings.camera };
  }

  $('preview').classList.toggle('mirror', settings.camera === 'user' && settings.mirror);
  hideErr();
  renderHud();

  if (actual.w !== res.w || actual.h !== res.h || actual.fps !== settings.fps) {
    toast(`Camera delivered ${actual.w}×${actual.h}@${actual.fps} — device limit reached`);
  }
}

/* ------------------------------ frame clock ------------------------------ */
(function attachFrameClock() {
  const video = $('preview');
  if (!('requestVideoFrameCallback' in video)) return; // no per-frame stamps available
  const onFrame = (now, meta) => {
    if (segmentOpen && active && firstFrameMedia == null) firstFrameMedia = meta.mediaTime || 0;
    if (segmentOpen && active) {
      active.frames.push({
        t: Date.now() - segWall0,
        media: +(((meta.mediaTime || 0) - firstFrameMedia)).toFixed(3),
      });
    }
    video.requestVideoFrameCallback(onFrame);
  };
  video.requestVideoFrameCallback(onFrame);
})();

/* ------------------------------ motion sensors ------------------------------ */
window.addEventListener('devicemotion', (e) => {
  const now = Date.now();
  if (!segmentOpen || !active) return;
  if (now - lastSampleAt < sampleIntervalMs - 2) return;

  const a = e.accelerationIncludingGravity;
  const r = e.rotationRate;
  if (!a || !r) return;
  if (a.x == null && a.y == null && a.z == null) return;

  lastSampleAt = now;
  const f = (x) => (x == null || !isFinite(x)) ? null : +(+x).toFixed(3);
  active.samples.push({
    t: now - segWall0,
    ax: f(a.x), ay: f(a.y), az: f(a.z),
    ra: f(r.alpha), rb: f(r.beta), rg: f(r.gamma),
  });

  // rolling ~1 s rate estimate
  rateWin.push(now);
  while (rateWin.length && now - rateWin[0] > 1000) rateWin.shift();
});

/* ------------------------------ GPS ------------------------------ */
let gpsWatch = null;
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

async function syncGps() {
  const P = PLUGINS();
  if (settings.gps) {
    if (P && P.Geolocation && gpsWatch == null) {
      try {
        gpsWatch = await P.Geolocation.watchPosition(
          { enableHighAccuracy: true, timeout: 20000, maximumAge: 2000 },
          (pos, err) => { if (err || !pos) { gpsError = true; lastFix = null; renderHud(); return; } handleFix(pos); }
        );
      } catch (e) { gpsError = true; }
    } else if (!P && navigator.geolocation && webGeoWatch == null) {
      webGeoWatch = navigator.geolocation.watchPosition(handleFix, () => { gpsError = true; lastFix = null; renderHud(); }, { enableHighAccuracy: true, maximumAge: 2000, timeout: 20000 });
    }
  } else {
    if (gpsWatch != null && P && P.Geolocation) { try { P.Geolocation.clearWatch({ id: gpsWatch }); } catch (e) { /* ignore */ } gpsWatch = null; }
    if (webGeoWatch != null && navigator.geolocation) { navigator.geolocation.clearWatch(webGeoWatch); webGeoWatch = null; }
    lastFix = null; gpsError = false; renderHud();
  }
}

/* ------------------------------ recording ------------------------------ */
function pickMime() {
  if (!window.MediaRecorder) return '';
  const cands = settings.audio
    ? ['video/mp4;codecs=avc1.64003E,mp4a.40.2', 'video/mp4', 'video/webm;codecs=vp9,opus', 'video/webm;codecs=vp8,opus', 'video/webm']
    : ['video/mp4;codecs=avc1.64003E', 'video/mp4', 'video/webm;codecs=vp9', 'video/webm;codecs=vp8', 'video/webm'];
  for (const m of cands) { try { if (MediaRecorder.isTypeSupported(m)) return m; } catch (e) { /* ignore */ } }
  return '';
}
const extFor = (mime) => /mp4/i.test(mime || '') ? 'mp4' : 'webm';

function sessionId() {
  const d = new Date();
  return `${d.getFullYear()}${pad2(d.getMonth() + 1)}${pad2(d.getDate())}` +
    `_${pad2(d.getHours())}${pad2(d.getMinutes())}${pad2(d.getSeconds())}` +
    (settings.camera === 'user' ? '_F' : '_R');
}

function beginSegment() {
  if (!recording || !stream) return;
  const mime = pickMime();
  lastMime = mime;
  let rec;
  try {
    rec = new MediaRecorder(stream, {
      mimeType: mime || undefined,
      videoBitsPerSecond: Math.round(settings.bitrateMbps * 1e6),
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
  const ev = { chunks: [], frames: [], samples: [], gpsFixes: [] };
  const myStart = Date.now();
  recorder = rec;
  active = ev;
  segSaved = false;
  lastSegStart = myStart;
  segIndex++;
  segWall0 = myStart;
  segDeadline = settings.segSeconds > 0 ? myStart + settings.segSeconds * 1000 : Infinity;

  rec.ondataavailable = (e) => { if (e.data && e.data.size) ev.chunks.push(e.data); };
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
  firstFrameMedia = null;
  lastSampleAt = 0;
  segmentOpen = true;
  renderHud();
}

function cycleSegment() {
  if (!recording || settings.segSeconds <= 0) return;
  if (cycling) return;
  if (!recorder || recorder.state === 'inactive') { beginSegment(); return; }
  cycling = true;
  stopMode = 'cycle';
  try { recorder.stop(); } catch (e) { cycling = false; beginSegment(); }
}

async function onSegmentStop(myStart, rec, ev) {
  // accept only the current segment's stop; a late/duplicate stop of an
  // already-replaced recorder must not re-save or clear the new one
  if (!ev || rec !== recorder || myStart !== lastSegStart) return;
  if (segSaved) return;
  segSaved = true;

  segmentOpen = false;
  active = null;
  const wasCycle = stopMode === 'cycle';
  stopMode = null;
  cycling = false;

  const doneSeg = segIndex;
  const doneBase = `${sessionBase}_seg${pad2(doneSeg)}`;
  const doneChunks = ev.chunks;
  const doneFrames = ev.frames;
  const doneSamples = ev.samples;
  const doneGps = ev.gpsFixes;
  const startedAt = new Date(myStart).toISOString();
  const dur = Math.max(0, (Date.now() - myStart) / 1000);

  try {
    await saveSegment(doneBase, doneChunks, doneFrames, doneSamples, doneGps, startedAt, dur, doneSeg);
  } catch (err) {
    console.error('GyroCam: saving segment failed', err);
    toast('Could not save this segment: ' + (err && err.message ? err.message : err), 4200);
  }

  if (!recording) { finishStopUi(); return; }
  if (wasCycle) beginSegment();
}

async function startRecording() {
  if (recording) return;
  if (!stream) { toast('Camera not ready yet'); return; }
  if (!window.MediaRecorder) { toast('MediaRecorder is unavailable in this WebView'); return; }

  recording = true;
  sessionBytes = 0; sessionSegs = 0; segIndex = 0;
  capToastShown = false;
  sessionBase = sessionId();
  stopUiDone = false;
  sampleIntervalMs = 1000 / Math.max(5, settings.sensorRateHz);

  beginSegment();
  if (hudTimer) clearInterval(hudTimer);
  hudTimer = setInterval(tick, 250);
  tick();
  toast('Recording — files go to Movies/GyroCam');
}

function stopRecording(silent) {
  if (!recording) return;
  recording = false;
  stopMode = 'stop';
  if (hudTimer) { clearInterval(hudTimer); hudTimer = 0; }
  if (recorder && recorder.state !== 'inactive') {
    try { recorder.stop(); } catch (e) { onSegmentStop(lastSegStart, recorder, active); }
  } else if (active) {
    // recorder already dead: run the save path manually
    onSegmentStop(lastSegStart, recorder, active);
  } else {
    finishStopUi();
  }
}

function tick() {
  if (!recording) return;
  const now = Date.now();
  if (settings.segSeconds > 0 && segmentOpen && now >= segDeadline) { cycleSegment(); return; }
  // watchdog: a stop that never fired, or a stalled recorder
  if (settings.segSeconds > 0 && !segmentOpen && recorder && recorder.state === 'recording' && now > segDeadline + 4000) { cycleSegment(); return; }
  if (segmentOpen && recorder && recorder.state === 'inactive' && now > segDeadline + 4000) { beginSegment(); return; }
  renderHud();
}

function finishStopUi() {
  if (stopUiDone) return;
  stopUiDone = true;
  segmentOpen = false;
  recorder = null; active = null;
  renderHud();
  if (sessionSegs > 0) {
    toast(`Saved ${sessionSegs} segment${sessionSegs === 1 ? '' : 's'} · ${fmtMB(sessionBytes)} in Movies/GyroCam`, 3600);
  } else {
    toast('Nothing saved — segments were empty or saving failed', 3600);
  }
}

/* ------------------------------ file writing ------------------------------ */
function sliceToBase64(blob, start, end) {
  return new Promise((resolve, reject) => {
    const fr = new FileReader();
    fr.onload = () => resolve(String(fr.result).split(',')[1] || '');
    fr.onerror = () => reject(fr.error);
    fr.readAsDataURL(blob.slice(start, end));
  });
}

async function writeNative(blob, name, mime) {
  const P = PLUGINS();
  if (!(P && P.FileSave)) {
    // web-browser fallback: plain download
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = name;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 60000);
    return null;
  }
  const { uri } = await P.FileSave.insert({ name, mime, subDir: 'GyroCam' });
  const CHUNK = 6 * 1024 * 1024; // 6 MB slices -> 8 MB base64 payloads
  if (blob.size === 0) {
    await P.FileSave.append({ uri, b64: '', close: true });
  } else {
    for (let off = 0; off < blob.size; off += CHUNK) {
      const end = Math.min(off + CHUNK, blob.size);
      const b64 = await sliceToBase64(blob, off, end);
      await P.FileSave.append({ uri, b64, close: off + CHUNK >= blob.size });
    }
  }
  await P.FileSave.markDone({ uri });
  return uri;
}

function nearestIdx(events, t, maxGap) {
  // events sorted by .t — binary search closest
  if (!events.length) return -1;
  let lo = 0, hi = events.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (events[mid].t < t) lo = mid + 1; else hi = mid;
  }
  let i = lo;
  if (i > 0 && Math.abs(events[i - 1].t - t) <= Math.abs(events[i].t - t)) i = i - 1;
  if (Math.abs(events[i].t - t) > maxGap) return -1;
  return i;
}

function buildJson(base, videoName, mime, segFrames, segSamples, segGps, startedAt, dur, doneSeg) {
  return JSON.stringify({
    format: 'gyrocam-sensors',
    version: 1,
    app: 'GyroCam 1.0.0',
    session: sessionBase,
    segment: doneSeg,
    video_file: videoName,
    started_at: startedAt,
    duration_s: +dur.toFixed(2),
    camera: { selected: settings.camera, actual: actual },
    video_settings: {
      resolution: settings.resolution, fps: settings.fps,
      bitrate_mbps: settings.bitrateMbps, audio: settings.audio, mime,
    },
    sensors: {
      requested_rate_hz: settings.sensorRateHz,
      received_samples: segSamples.length,
      units: {
        t: 'ms since segment start (wall clock)',
        ax_ay_az: 'm/s^2, including gravity (DeviceMotion accelerationIncludingGravity)',
        ra_rb_rg: 'deg/s rotation rate (alpha=z, beta=x, gamma=y axes)',
        media_time: 's on the video element timeline, relative to this segment',
      },
    },
    samples: segSamples,
    frames: segFrames.map((f) => ({ t: f.t, media_time: f.media })),
    gps: segGps,
  }, null, 1);
}

function buildCsv(segFrames, segSamples, segGps) {
  const head = 't_ms,media_time_s,ax,ay,az,ra,rb,rg,lat,lon,speed_mps,heading_deg';
  const rows = [head];
  const FRAME_GAP = 150;   // ms — frame stamp attached to nearest sample
  const GPS_GAP = 2500;    // ms — fix attached to nearest sample
  for (const s of segSamples) {
    const fi = nearestIdx(segFrames, s.t, FRAME_GAP);
    const gi = nearestIdx(segGps, s.t, GPS_GAP);
    const fr = fi >= 0 ? segFrames[fi] : null;
    const gp = gi >= 0 ? segGps[gi] : null;
    const num = (x) => (x == null ? '' : String(x));
    rows.push([
      s.t, fr ? fr.media : '',
      num(s.ax), num(s.ay), num(s.az), num(s.ra), num(s.rb), num(s.rg),
      gp ? num(gp.lat) : '', gp ? num(gp.lon) : '', gp ? num(gp.spd) : '', gp ? num(gp.hdg) : '',
    ].join(','));
  }
  return rows.join('\n') + '\n';
}

async function saveSegment(base, blobParts, segFrames, segSamples, segGps, startedAt, dur, doneSeg) {
  // prefer the recorder's declared mime; fall back to the chosen candidate,
  // and only then to a generic container the Blob constructor accepts
  const mime = (recorder && recorder.mimeType) || lastMime || 'video/mp4';
  const ext = extFor(mime);
  const videoBlob = new Blob(blobParts, { type: mime });
  const uris = [];
  let wrote = 0;

  // video (skip empty segments — encoder produced nothing)
  if (videoBlob.size > 0) {
    const videoName = `${base}.${ext}`;
    const vUri = await writeNative(videoBlob, videoName, mime);
    if (vUri) uris.push(vUri);
    wrote += videoBlob.size;
    sessionSegs++;
  } else {
    toast('Empty segment skipped (encoder produced no data)');
  }

  // sensor logs
  const wantJson = settings.format !== 'csv';
  const wantCsv = settings.format !== 'json';
  if (wantJson) {
    const text = buildJson(base, `${base}.${ext}`, mime, segFrames, segSamples, segGps, startedAt, dur, doneSeg);
    const jUri = await writeNative(new Blob([text], { type: 'application/json' }), `${base}.json`, 'application/json');
    if (jUri) uris.push(jUri);
    wrote += text.length;
  }
  if (wantCsv) {
    const text = buildCsv(segFrames, segSamples, segGps);
    const cUri = await writeNative(new Blob([text], { type: 'text/csv' }), `${base}.csv`, 'text/csv');
    if (cUri) uris.push(cUri);
    wrote += text.length;
  }

  ledgerAdd({ ts: Date.now(), base, bytes: wrote, uris });
  sessionBytes += wrote;
  await runRetention();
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
function renderHud() {
  const on = recording && segmentOpen;
  const badge = $('recBadge');
  badge.classList.toggle('on', on);
  $('recLabel').textContent = on ? 'REC' : (recording ? '…' : 'STANDBY');
  $('btnRec').classList.toggle('on', recording);
  $('btnRec').setAttribute('aria-pressed', recording ? 'true' : 'false');

  const segElapsed = segmentOpen ? Math.max(0, (Date.now() - segWall0) / 1000) : 0;
  $('recClock').textContent = `${pad2(Math.floor(segElapsed / 60))}:${pad2(Math.floor(segElapsed % 60))}`;

  $('segInfo').textContent = recording
    ? (settings.segSeconds > 0 ? `seg ${segIndex} · ${settings.segSeconds}s` : 'single file')
    : 'seg —';

  $('resInfo').textContent = actual.w
    ? `${actual.w}×${actual.h}@${actual.fps} · ${settings.bitrateMbps} Mb/s`
    : '—';

  $('imuInfo').textContent = `IMU ${segmentOpen ? (rateWin.length || '—') : '—'} Hz`;

  const gp = $('gpsInfo');
  if (!settings.gps) { gp.textContent = 'GPS off'; }
  else if (lastFix) { gp.innerHTML = `GPS <b>${lastFix.lat},${lastFix.lon}</b> · ${lastFix.spd == null ? '—' : lastFix.spd + ' m/s'}`; }
  else { gp.textContent = gpsError ? 'GPS denied' : 'GPS —'; }

  $('spaceInfo').textContent =
    `GyroCam ${fmtGB(ledger.bytes)} · free ${freeBytes == null ? '—' : fmtGB(freeBytes)}`;

  const cap = Math.max(0.5, settings.maxGB) * 1e9;
  const fill = $('storeFill');
  const pct = Math.min(100, ledger.bytes / cap * 100);
  fill.style.width = pct.toFixed(1) + '%';
  fill.classList.toggle('warn', pct >= 75 && pct < 97);
  fill.classList.toggle('full', pct >= 97);
  fill.style.opacity = ledger.bytes > 0 ? '1' : '0.25';
  if (pct >= 97 && !capToastShown && recording) {
    capToastShown = true;
    toast('Storage cap reached — oldest segments are being deleted', 4000);
  }
}

/* ------------------------------ settings sheet ------------------------------ */
function syncInputs() {
  $('set-camera').value = settings.camera;
  $('set-resolution').value = settings.resolution;
  $('set-fps').value = String(settings.fps);
  $('set-bitrate').value = String(settings.bitrateMbps);
  $('v-bitrate').textContent = settings.bitrateMbps + ' Mb/s';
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
    case 'resolution':
    case 'fps':
      if (recording) toast('Applied when you stop recording');
      else if (stream) startCamera();
      break;
    case 'audio':
      if (recording) toast('Audio applies to the next recording');
      else if (stream) startCamera();
      break;
    case 'mirror':
      $('preview').classList.toggle('mirror', settings.camera === 'user' && settings.mirror);
      break;
    case 'sensorRateHz':
      sampleIntervalMs = 1000 / Math.max(5, settings.sensorRateHz);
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
      if (recording) toast('Bitrate applies to the next segment');
      break;
    default:
      break;
  }
}

function bindSettings() {
  const map = [
    ['set-camera', 'camera', 'value'],
    ['set-resolution', 'resolution', 'value'],
    ['set-fps', 'fps', 'int'],
    ['set-bitrate', 'bitrateMbps', 'int'],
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
    $(id).addEventListener('input', () => {
      const el = $(id);
      if (kind === 'checked') settings[key] = el.checked;
      else if (kind === 'int') settings[key] = parseInt(el.value, 10);
      else if (kind === 'float') settings[key] = parseFloat(el.value);
      else settings[key] = el.value;
      persistSettings();
      syncInputs();
      applySetting(key);
    });
  }
}

/* ------------------------------ sheet open/close ------------------------------ */
function openSheet() { $('sheet').hidden = false; $('sheetBackdrop').hidden = false; requestAnimationFrame(() => { $('sheet').classList.add('show'); $('sheetBackdrop').classList.add('show'); }); }
function closeSheet() {
  $('sheet').classList.remove('show');
  $('sheetBackdrop').classList.remove('show');
  setTimeout(() => { $('sheet').hidden = true; $('sheetBackdrop').hidden = true; }, 280);
}

/* ------------------------------ buttons ------------------------------ */
function bindButtons() {
  $('btnRec').addEventListener('click', () => { recording ? stopRecording() : startRecording(); });
  $('btnFlip').addEventListener('click', async () => {
    if (recording) { toast('Stop recording before switching cameras'); return; }
    settings.camera = settings.camera === 'user' ? 'environment' : 'user';
    persistSettings(); syncInputs(); applySetting('camera');
  });
  $('btnMic').addEventListener('click', () => {
    settings.audio = !settings.audio;
    persistSettings(); syncInputs(); applySetting('audio');
    toast(settings.audio ? 'Microphone on' : 'Microphone off');
  });
  $('btnSettings').addEventListener('click', openSheet);
  $('btnCloseSheet').addEventListener('click', closeSheet);
  $('sheetBackdrop').addEventListener('click', closeSheet);
  $('btnRetry').addEventListener('click', () => { hideErr(); startCamera(); });
}

/* ------------------------------ boot ------------------------------ */
window.addEventListener('pageshow', () => { renderHud(); });
document.addEventListener('visibilitychange', () => { if (!document.hidden) refreshStorage(); });

(function init() {
  $('hud').hidden = false;
  bindButtons();
  bindSettings();
  syncInputs();
  syncGps();
  refreshStorage();
  setInterval(refreshStorage, 15000);
  startCamera();
})();
