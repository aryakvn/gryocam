package com.gyrocam.dash

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Range
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.preference.PreferenceManager
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToLong

/** settings as they were when a segment started (what its JSON reports) */
private class Cfg(
    val front: Boolean, val resolution: String, val fps: Int, val bitrateMbps: Int, val audio: Boolean,
    val rateHz: Int, val format: String, val w: Int, val h: Int, val actualFps: Int,
)

/** one take: a run of segments sharing a base name */
private class Session(val base: String) {
    var segIndex = 0
    var segs = 0          // videos saved
    var bytes = 0L
    var open = 0          // segments not finished saving yet
    var stopped = false
    var capWarned = false
    var micWarned = false
}

/**
 * One segment. Its video and its logs each report back once (`parts`); the
 * log fields are only touched on the log thread.
 */
private class Segment(val sess: Session, val index: Int, val base: String, val startMs: Long, val cfg: Cfg) {
    var recording: Recording? = null
    var ended = false
    var parts = 2
    val uris = ArrayList<String>()
    var bytes = 0L
    var log: SegmentLog? = null
    var json: Store.Sink? = null
    var csv: Store.Sink? = null
    var logFailed = false
}

/**
 * GyroCam: CameraX records video with the hardware encoder straight to
 * storage; accelerometer, gyro, camera frame timestamps and GPS are logged on
 * a background thread (`log`) into the current segment's SegmentLog.
 */
class MainActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {

    var recording = false
        private set

    private val prefs by lazy { PreferenceManager.getDefaultSharedPreferences(this) }
    private val ledger by lazy { Ledger(getSharedPreferences("gyrocam", MODE_PRIVATE)) }
    private val versionName by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "" }
    private val main = Handler(Looper.getMainLooper())

    private lateinit var previewView: PreviewView
    private lateinit var hud: View
    private lateinit var recBadge: TextView
    private lateinit var recClock: TextView
    private lateinit var segInfo: TextView
    private lateinit var resInfo: TextView
    private lateinit var imuInfo: TextView
    private lateinit var gpsInfo: TextView
    private lateinit var spaceInfo: TextView
    private lateinit var storeFill: View
    private lateinit var btnRec: ImageButton
    private lateinit var btnMic: ImageButton
    private lateinit var btnOrient: ImageButton
    private lateinit var toastView: TextView
    private lateinit var errOverlay: View
    private lateinit var sheet: View
    private lateinit var onboard: View
    private lateinit var obAllow: Button
    private lateinit var obHint: TextView
    private lateinit var obRows: List<Pair<TextView, String>>

    // camera
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var realtimeFrames = false   // camera timestamps share the sensors' clock (elapsedRealtimeNanos)
    private var camDirty = false         // camera settings changed mid-take: rebind once it stops

    // recording (main thread)
    private var session: Session? = null
    private var seg: Segment? = null
    private var segDeadline = Long.MAX_VALUE
    private var freeBytes: Long? = null
    private var started = false
    private var badgeOn = false
    private var fillColor = 0
    private var motionHz = 0
    private var gpsOn = false
    private var gpsNote: String? = null

    // log thread
    private var activeLog: Segment? = null
    private val gyro = floatArrayOf(Float.NaN, Float.NaN, Float.NaN)
    private var imuCount = 0
    private var frameCount = 0
    @Volatile private var imuHz = 0
    @Volatile private var camFps = 0
    @Volatile private var lastFix: Fix? = null

    // onboarding
    private var asked = false
    private var blocked = false
    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onPermsResult() }
    private val backCb = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = closeSheet() }

    /* ------------------------------ lifecycle ------------------------------ */
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        // dash-cam viewfinder must stay on
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        PreferenceManager.setDefaultValues(this, R.xml.preferences, false)

        previewView = findViewById(R.id.preview)
        hud = findViewById(R.id.hud)
        recBadge = findViewById(R.id.recBadge)
        recClock = findViewById(R.id.recClock)
        segInfo = findViewById(R.id.segInfo)
        resInfo = findViewById(R.id.resInfo)
        imuInfo = findViewById(R.id.imuInfo)
        gpsInfo = findViewById(R.id.gpsInfo)
        spaceInfo = findViewById(R.id.spaceInfo)
        storeFill = findViewById(R.id.storeFill)
        btnRec = findViewById(R.id.btnRec)
        btnMic = findViewById(R.id.btnMic)
        btnOrient = findViewById(R.id.btnOrient)
        toastView = findViewById(R.id.toast)
        errOverlay = findViewById(R.id.errOverlay)
        sheet = findViewById(R.id.sheet)
        onboard = findViewById(R.id.onboard)
        obAllow = findViewById(R.id.obAllow)
        obHint = findViewById(R.id.obHint)
        obRows = listOf(
            findViewById<TextView>(R.id.obCamera) to Manifest.permission.CAMERA,
            findViewById<TextView>(R.id.obMic) to Manifest.permission.RECORD_AUDIO,
            findViewById<TextView>(R.id.obLocation) to Manifest.permission.ACCESS_FINE_LOCATION,
            findViewById<TextView>(R.id.obStorage) to Manifest.permission.WRITE_EXTERNAL_STORAGE,
        )
        storeFill.pivotX = 0f
        insetPad(hud, 12)
        insetPad(findViewById(R.id.obBody), 24)
        insetPad(sheet, 0)

        bindButtons()
        onBackPressedDispatcher.addCallback(this, backCb)
        prefs.registerOnSharedPreferenceChangeListener(this)
        applyOrientation()
        syncInputs()
        log.post(rates)
        log.post(flusher)

        if (requiredGranted() && (prefs.getBoolean("onboarded", false) || allGranted())) leaveOnboarding()
        else showOnboarding()
    }

    override fun onStart() {
        super.onStart()
        started = true
        main.post(ticker)
        main.post(storageTick)
        syncGps()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
    }

    override fun onResume() {
        super.onResume()
        // back from Android's settings page: pick up what the user changed there
        if (onboard.visibility == View.VISIBLE) renderOnboarding()
    }

    override fun onStop() {
        // Android closes the camera in the background: end the take cleanly first
        stopRecording()
        started = false
        main.removeCallbacks(ticker)
        main.removeCallbacks(storageTick)
        syncGps()
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        super.onStop()
    }

    override fun onDestroy() {
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        log.removeCallbacks(rates)
        log.removeCallbacks(flusher)
        super.onDestroy()
    }

    private fun insetPad(v: View, baseDp: Int) {
        val base = (baseDp * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(v) { view, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(base + b.left, base + b.top, base + b.right, base + b.bottom)
            insets
        }
    }

    /* ------------------------------ settings ------------------------------ */
    private fun str(k: String, d: String) = prefs.getString(k, d) ?: d
    private fun int(k: String, d: Int) = prefs.getInt(k, d)
    private fun bool(k: String, d: Boolean) = prefs.getBoolean(k, d)
    private val front get() = str("camera", "environment") == "user"
    private val segSeconds get() = str("segSeconds", "60").toInt()
    private fun maxBytes() = (str("maxGB", "8").toDoubleOrNull() ?: 8.0).coerceAtLeast(0.5) * 1e9

    override fun onSharedPreferenceChanged(p: SharedPreferences, key: String?) {
        syncInputs()
        applySetting(key ?: return)
    }

    private fun nextSegOr(what: String) =
        if (segSeconds > 0) "$what applies from the next segment" else "$what applies to the next recording"

    private fun applySetting(key: String) {
        when (key) {
            // vetoed while recording by the settings sheet and the flip button
            "camera" -> if (!recording) startCamera()
            "orientation" -> {
                applyOrientation()
                toast(when (str("orientation", "auto")) {
                    "portrait" -> "Vertical video"; "landscape" -> "Horizontal video"; else -> "Orientation follows the device"
                })
            }
            // the camera can't rebind under a running recorder: do it once the take ends
            "resolution", "fps", "bitrateMbps" ->
                if (recording) { camDirty = true; toast("Camera change applies when you stop recording") }
                else if (provider != null) startCamera()
            "audio" -> {
                val on = bool("audio", false)
                if (on && !granted(Manifest.permission.RECORD_AUDIO)) permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                toast(if (recording) nextSegOr("Microphone change") else if (on) "Microphone on" else "Microphone off")
            }
            "mirror" -> applyMirror()
            "sensorRateHz" -> if (recording) toast(nextSegOr("Sensor rate"))
            "format" -> if (recording) toast(nextSegOr("Log format"))
            "segSeconds" -> seg?.let { segDeadline = deadline(it.startMs) }
            "keepSegs", "maxGB" -> { runRetention(); renderHud() }
            "gps" -> syncGps()
        }
    }

    private fun syncInputs() {
        btnOrient.setImageResource(when (str("orientation", "auto")) {
            "portrait" -> R.drawable.ic_portrait
            "landscape" -> R.drawable.ic_landscape
            else -> R.drawable.ic_auto_rotate
        })
        val mic = bool("audio", false)
        btnMic.imageTintList = ColorStateList.valueOf(if (mic) getColor(R.color.accent) else 0xff525c69.toInt())
        btnMic.contentDescription = if (mic) "Microphone on" else "Microphone off"
    }

    private fun applyOrientation() {
        // the camera follows the screen, so the lock decides vertical or horizontal video;
        // the sensor variants still allow both ways up (an upside-down mount records upright)
        requestedOrientation = when (str("orientation", "auto")) {
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // shortcut: un-mirrors by scaling the view; unverified on SurfaceView (performance mode) previews
    private fun applyMirror() {
        previewView.scaleX = if (front && !bool("mirror", true)) -1f else 1f
    }

    /* ------------------------------ buttons ------------------------------ */
    private fun bindButtons() {
        btnRec.setOnClickListener { if (recording) stopRecording() else startRecording() }
        findViewById<View>(R.id.btnFlip).setOnClickListener {
            if (recording) toast("Stop recording before switching cameras")
            else prefs.edit().putString("camera", if (front) "environment" else "user").apply()
        }
        btnOrient.setOnClickListener {
            if (recording) { toast("Stop recording before changing orientation"); return@setOnClickListener }
            val o = str("orientation", "auto")
            val portraitNow = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            // from Auto, switch away from whatever the screen shows now
            val toLandscape = if (o == "auto") portraitNow else o == "portrait"
            prefs.edit().putString("orientation", if (toLandscape) "landscape" else "portrait").apply()
        }
        btnMic.setOnClickListener { prefs.edit().putBoolean("audio", !bool("audio", false)).apply() }
        findViewById<View>(R.id.btnSettings).setOnClickListener { openSheet() }
        findViewById<View>(R.id.btnCloseSheet).setOnClickListener { closeSheet() }
        sheet.setOnClickListener { closeSheet() }
        findViewById<View>(R.id.btnRetry).setOnClickListener {
            hideErr()
            if (granted(Manifest.permission.CAMERA)) startCamera() else permLauncher.launch(missing())
        }
        obAllow.setOnClickListener {
            when {
                requiredGranted() -> { prefs.edit().putBoolean("onboarded", true).apply(); leaveOnboarding() }
                blocked -> openAppSettings()
                else -> permLauncher.launch(missing())
            }
        }
    }

    private fun openSheet() {
        if (supportFragmentManager.findFragmentById(R.id.settingsContainer) == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settingsContainer, SettingsFragment()).commitNow()
        }
        sheet.animate().cancel()
        sheet.alpha = 0f
        sheet.visibility = View.VISIBLE
        sheet.animate().alpha(1f).setDuration(200)
        backCb.isEnabled = true
    }

    private fun closeSheet() {
        backCb.isEnabled = false
        sheet.animate().alpha(0f).setDuration(200).withEndAction { sheet.visibility = View.GONE }
    }

    /* ------------------------------ toast / errors ------------------------------ */
    private val hideToast = Runnable {
        toastView.animate().alpha(0f).setDuration(300).withEndAction { toastView.visibility = View.GONE }
    }

    fun toast(msg: String, ms: Long = 2600) {
        toastView.text = msg
        toastView.animate().cancel()
        toastView.visibility = View.VISIBLE
        toastView.animate().alpha(1f).setDuration(150)
        main.removeCallbacks(hideToast)
        main.postDelayed(hideToast, ms)
    }

    private fun showErr(title: String, hint: String?) {
        findViewById<TextView>(R.id.errMsg).text = title
        findViewById<TextView>(R.id.errHint).text = hint ?: "Check that the camera is not used by another app, then retry."
        errOverlay.visibility = View.VISIBLE
    }

    private fun hideErr() { errOverlay.visibility = View.GONE }

    /* ------------------------------ permissions & onboarding ------------------------------ */
    private val legacyStorage = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
    private val required = listOfNotNull(Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE.takeIf { legacyStorage })
    private val wanted = required + listOf(
        Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
    private fun requiredGranted() = required.all(::granted)
    private fun allGranted() = wanted.all(::granted)
    private fun missing() = wanted.filterNot(::granted).toTypedArray()

    private fun openAppSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } catch (e: RuntimeException) { /* no settings app */ }
    }

    private fun showOnboarding() {
        onboard.visibility = View.VISIBLE
        renderOnboarding()
    }

    private fun renderOnboarding() {
        for ((v, p) in obRows) {
            if (p == Manifest.permission.WRITE_EXTERNAL_STORAGE && !legacyStorage) continue
            v.visibility = View.VISIBLE
            val label = v.tag as? String ?: v.text.toString().also { v.tag = it }
            v.text = label + when {
                granted(p) -> "\n✓ Allowed"
                asked -> "\n✗ Not allowed"
                else -> ""
            }
        }
        val (button, hint) = when {
            requiredGranted() -> "Continue" to
                (if (asked && !allGranted()) "You can still record. Allow the rest later from Android Settings → Apps → GyroCam." else null)
            blocked -> "Open settings" to "Android won’t ask again. Allow Camera under Permissions, then come back here."
            else -> (if (asked) "Try again" else "Allow access") to (if (asked) "GyroCam can’t record without the camera." else null)
        }
        obAllow.text = button
        obHint.text = hint
        obHint.visibility = if (hint == null) View.GONE else View.VISIBLE
    }

    private fun onPermsResult() {
        if (onboard.visibility == View.VISIBLE) {
            asked = true
            // not granted and no rationale after a request: Android won't show the dialog again
            blocked = required.any { !granted(it) && !shouldShowRequestPermissionRationale(it) }
            renderOnboarding()
            if (allGranted()) {
                prefs.edit().putBoolean("onboarded", true).apply()
                main.postDelayed({ leaveOnboarding() }, 700)   // let the check marks land
            }
            return
        }
        // Retry, or the microphone switch
        if (!granted(Manifest.permission.CAMERA)) {
            openAppSettings()
            showErr("Camera permission needed", "Allow Camera (and Microphone, Location) under Permissions, then come back and tap Retry.")
            return
        }
        if (camera == null) startCamera()
        syncGps()
    }

    private fun leaveOnboarding() {
        if (hud.visibility == View.VISIBLE) return
        onboard.animate().alpha(0f).setDuration(300).withEndAction { onboard.visibility = View.GONE }
        hud.visibility = View.VISIBLE
        syncGps()
        startCamera()
    }

    /* ------------------------------ camera ------------------------------ */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        // the activity isn't recreated on rotation: tell the camera which way is up.
        // A running recording keeps its rotation; the next segment picks this up
        override fun onDisplayChanged(displayId: Int) {
            val r = rotation()
            preview?.targetRotation = r
            videoCapture?.targetRotation = r
        }
    }

    @Suppress("DEPRECATION")
    private fun rotation() = windowManager.defaultDisplay.rotation

    // every captured frame's sensor timestamp; the preview always streams, so this also measures the real fps
    private val frameClock = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            log.post { frameCount++; activeLog?.log?.frame(ts) }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        val p = provider
        if (p == null) {
            val f = ProcessCameraProvider.getInstance(this)
            f.addListener({
                provider = try { f.get() } catch (e: Exception) { showErr("Camera unavailable", e.message); return@addListener }
                startCamera()
            }, ContextCompat.getMainExecutor(this))
            return
        }
        if (!granted(Manifest.permission.CAMERA)) {
            showErr("Camera permission needed", "Tap Retry to allow the camera.")
            return
        }
        val res = str("resolution", "1080p")
        val fps = str("fps", "30").toInt()
        val q = QUALITY[res] ?: Quality.FHD
        camera?.cameraInfo?.cameraState?.removeObservers(this)

        fun bind(fpsRange: Range<Int>?): Camera {
            p.unbindAll()
            videoCapture = null
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q)))
                .setTargetVideoEncodingBitRate(int("bitrateMbps", 12) * 1_000_000)
                .build()
            val pb = Preview.Builder().setTargetRotation(rotation())
            Camera2Interop.Extender(pb).setSessionCaptureCallback(frameClock)
            val vb = VideoCapture.Builder(recorder).setTargetRotation(rotation())
            if (fpsRange != null) vb.setTargetFrameRate(fpsRange)
            val pv = pb.build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val vc = vb.build()
            val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            val cam = p.bindToLifecycle(this, selector, pv, vc)
            preview = pv
            videoCapture = vc
            return cam
        }

        val cam = try {
            try { bind(Range(fps, fps)) } catch (e: Exception) {
                toast("$fps fps isn’t available here — using the camera’s default rate")
                bind(null)
            }
        } catch (e: Exception) {
            camera = null
            showErr("Camera unavailable", e.message)
            return
        }
        camera = cam
        realtimeFrames = Camera2CameraInfo.from(cam.cameraInfo)
            .getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        cam.cameraInfo.cameraState.observe(this) { st ->
            val err = st.error ?: return@observe
            if (err.type != CameraState.ErrorType.CRITICAL) return@observe   // CameraX retries the others
            stopRecording()
            showErr("Camera unavailable", "The camera stopped (error ${err.code}). Retry to restart it.")
        }
        applyMirror()
        hideErr()
        val got = actualSize()
        if (got != null && min(got.first, got.second) != SHORT_SIDE[res]) {
            toast("Camera delivered ${got.first}×${got.second} — device limit reached")
        }
        renderHud()
    }

    /** the video frame size, upright as recorded */
    private fun actualSize(): Pair<Int, Int>? {
        val info = videoCapture?.resolutionInfo ?: return null
        val c = info.cropRect
        return if (info.rotationDegrees % 180 == 0) c.width() to c.height() else c.height() to c.width()
    }

    /* ------------------------------ motion sensors ------------------------------ */
    private val motion = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (e.sensor.type == Sensor.TYPE_GYROSCOPE) { System.arraycopy(e.values, 0, gyro, 0, 3); return }
            if (activeLog?.log?.sample(e.timestamp, e.values[0], e.values[1], e.values[2], gyro) == true) imuCount++
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    // registered only while a take runs: listening keeps the sensors powered (0 = off)
    private fun setMotion(hz: Int) {
        if (hz == motionHz) return
        val sm = getSystemService(SensorManager::class.java)
        sm.unregisterListener(motion)
        motionHz = hz
        if (hz == 0) { log.post { gyro.fill(Float.NaN) }; return }
        val us = 1_000_000 / hz
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(motion, it, us, log) }
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(motion, it, us, log) }
    }

    private val rates = object : Runnable {
        override fun run() {
            imuHz = imuCount; camFps = frameCount
            imuCount = 0; frameCount = 0
            log.postDelayed(this, 1000)
        }
    }

    private val flusher = object : Runnable {
        override fun run() {
            activeLog?.let { s ->
                try { s.log?.flush(SystemClock.elapsedRealtimeNanos()) } catch (e: IOException) { logFailed(s, e) }
            }
            log.postDelayed(this, 2000)
        }
    }

    /* ------------------------------ GPS ------------------------------ */
    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(l: Location) {   // on the log thread
            val f = Fix(
                l.elapsedRealtimeNanos, round(l.latitude, 6), round(l.longitude, 6),
                if (l.hasSpeed()) round(l.speed.toDouble(), 2) else null,
                if (l.hasBearing()) l.bearing.roundToLong() else null,
                if (l.hasAccuracy()) l.accuracy.roundToLong() else null,
            )
            lastFix = f
            activeLog?.log?.fix(f)
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) { lastFix = null }
        // must exist on API < 30, where these aren't default methods yet
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    @SuppressLint("MissingPermission")   // checked just before
    private fun syncGps() {
        val lm = getSystemService(LocationManager::class.java)
        val want = bool("gps", true) && started && hud.visibility == View.VISIBLE
        if (want && !gpsOn) {
            gpsNote = null
            if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) { gpsNote = "GPS denied"; return }
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, gpsListener, logThread.looper)
                gpsOn = true
            } catch (e: Exception) { gpsNote = "GPS unavailable" }
        } else if (!want && gpsOn) {
            lm.removeUpdates(gpsListener)
            gpsOn = false
            lastFix = null
        }
        renderHud()
    }

    /* ------------------------------ recording ------------------------------ */
    private fun deadline(startMs: Long) = if (segSeconds > 0) startMs + segSeconds * 1000L else Long.MAX_VALUE

    private fun startRecording() {
        if (recording) return
        if (videoCapture == null) { toast("Camera not ready yet"); return }
        recording = true
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        session = Session(stamp + if (front) "_F" else "_R")
        beginSegment()
        if (recording) toast("Recording — files go to Movies/GyroCam")
    }

    @SuppressLint("MissingPermission")   // audio is only enabled once RECORD_AUDIO is granted
    private fun beginSegment() {
        val sess = session ?: return
        val vc = videoCapture ?: run { toast("Camera lost — recording stopped"); stopRecording(); return }
        val idx = sess.segIndex + 1
        val base = "${sess.base}_seg${pad2(idx.toLong())}"
        val size = actualSize()
        val wantMic = bool("audio", false)
        val cfg = Cfg(
            front, str("resolution", "1080p"), str("fps", "30").toInt(), int("bitrateMbps", 12),
            wantMic && granted(Manifest.permission.RECORD_AUDIO), int("sensorRateHz", 50).coerceAtLeast(5),
            str("format", "both"), size?.first ?: 0, size?.second ?: 0, camFps,
        )
        if (wantMic && !cfg.audio && !sess.micWarned) {
            sess.micWarned = true
            toast("Microphone permission denied — recording without audio")
        }
        val s = Segment(sess, idx, base, SystemClock.elapsedRealtime(), cfg)
        // after stop(), the Recorder queues this until the previous segment is finalised
        s.recording = try {
            Store.prepareVideo(this, vc.output, "$base.mp4")
                .apply { if (cfg.audio) withAudioEnabled() }
                .start(ContextCompat.getMainExecutor(this)) { onVideoEvent(s, it) }
        } catch (e: Exception) {
            toast("Recorder failed to start: ${e.message}")
            stopRecording()
            return
        }
        sess.segIndex = idx
        sess.open++
        seg = s
        segDeadline = deadline(s.startMs)
        setMotion(cfg.rateHz)
        openLog(s)
        renderHud()
    }

    private fun openLog(s: Segment) {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val frameT0 = if (realtimeFrames) t0 else System.nanoTime()
        val head = jsonHead(s)
        val ctx = applicationContext
        log.post {
            try {
                if (s.cfg.format != "csv") s.json = Store.create(ctx, "${s.base}.json", "application/json")
                if (s.cfg.format != "json") s.csv = Store.create(ctx, "${s.base}.csv", "text/csv")
                s.log = SegmentLog(s.json, s.csv, head, s.cfg.rateHz, t0, frameT0)
            } catch (e: Exception) { logFailed(s, e) }
            activeLog = s
        }
    }

    private fun jsonHead(s: Segment): String {
        val c = s.cfg
        val facing = if (c.front) "user" else "environment"
        return JSONObject()
            .put("format", "gyrocam-sensors").put("version", 1)
            .put("app", "GyroCam $versionName")
            .put("session", s.sess.base).put("segment", s.index)
            .put("video_file", "${s.base}.mp4")
            .put("started_at", Instant.now().toString())
            .put("camera", JSONObject().put("selected", facing)
                .put("actual", JSONObject().put("w", c.w).put("h", c.h).put("fps", c.actualFps).put("facing", facing)))
            .put("video_settings", JSONObject().put("resolution", c.resolution).put("fps", c.fps)
                .put("bitrate_mbps", c.bitrateMbps).put("audio", c.audio).put("mime", "video/mp4"))
            .toString()
    }

    /** log thread: a log write failed — say so once, stop logging this segment, drop its partial files */
    private fun logFailed(s: Segment, e: Exception) {
        if (s.logFailed) return
        s.logFailed = true
        s.log = null
        val doomed = listOfNotNull(s.json, s.csv).map {
            try { it.close() } catch (e2: IOException) { /* deleting it anyway */ }
            it.uri.toString()
        }
        s.json = null
        s.csv = null
        Store.delete(applicationContext, doomed)
        main.post { toast("Sensor log write failed — ${e.message}", 4200) }
    }

    private fun endSegment(s: Segment) {
        if (s.ended) return
        s.ended = true
        s.recording?.stop()
        val dur = (SystemClock.elapsedRealtime() - s.startMs) / 1000.0
        val ctx = applicationContext
        log.post {
            if (activeLog === s) activeLog = null
            val saved = ArrayList<Pair<String, Long>>()
            s.log?.let { l ->
                try {
                    l.finish(dur)
                    for (k in listOfNotNull(s.json, s.csv)) {
                        Store.publish(ctx, k)
                        saved += k.uri.toString() to k.bytes
                    }
                } catch (e: Exception) { saved.clear(); logFailed(s, e) }
            }
            main.post { partDone(s, saved, video = false) }
        }
    }

    private fun onVideoEvent(s: Segment, e: VideoRecordEvent) {
        when (e) {
            is VideoRecordEvent.Start -> log.post { s.log?.started = true }
            is VideoRecordEvent.Finalize -> {
                val uri = e.outputResults.outputUri
                val noData = e.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA
                val parts = ArrayList<Pair<String, Long>>()
                when {
                    noData -> {
                        toast("Empty segment skipped (encoder produced no data)")
                        if (uri != Uri.EMPTY) io.execute { Store.delete(applicationContext, listOf(uri.toString())) }
                    }
                    uri == Uri.EMPTY -> toast("Video write failed — this segment is lost (error ${e.error})", 4200)
                    // any other error may still leave a playable file: keep it rather than lose footage
                    else -> { Store.scan(this, uri); parts += uri.toString() to e.recordingStats.numBytesRecorded }
                }
                partDone(s, parts, video = parts.isNotEmpty())
                // we didn't stop this one: the recorder or camera gave up under a running take
                if (seg === s) {
                    toast(if (e.error == VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE) "Storage full — recording stopped"
                        else "Recorder stopped (error ${e.error}) — recording ended", 4200)
                    stopRecording()
                }
            }
        }
    }

    private fun partDone(s: Segment, parts: List<Pair<String, Long>>, video: Boolean) {
        for ((u, b) in parts) { s.uris += u; s.bytes += b }
        if (video) s.sess.segs++
        if (--s.parts > 0) return
        // whatever made it to disk goes into the ledger, so retention can reach it
        if (s.uris.isNotEmpty()) ledger.add(s.base, s.bytes, s.uris)
        s.sess.bytes += s.bytes
        runRetention()
        s.sess.open--
        if (s.sess.stopped && s.sess.open == 0) finishStopUi(s.sess)
        renderHud()
    }

    private fun cycleSegment() {
        seg?.let(::endSegment)
        seg = null
        beginSegment()
    }

    private fun stopRecording() {
        if (!recording) return
        recording = false
        seg?.let(::endSegment)
        seg = null
        setMotion(0)
        session?.let { it.stopped = true; if (it.open == 0) finishStopUi(it) }
        renderHud()
    }

    private fun finishStopUi(sess: Session) {
        if (recording) return   // a new take started meanwhile
        if (sess === session) {
            toast(if (sess.segs > 0) "Saved ${sess.segs} segment${if (sess.segs == 1) "" else "s"} · ${mb(sess.bytes)} in Movies/GyroCam"
                else "Nothing saved — segments were empty or saving failed", 3600)
        }
        if (camDirty) { camDirty = false; startCamera() }
    }

    private fun runRetention() {
        val doomed = ledger.prune(maxBytes().toLong(), int("keepSegs", 12).coerceAtLeast(1))
        if (doomed.isNotEmpty()) { val ctx = applicationContext; io.execute { Store.delete(ctx, doomed) } }
    }

    /* ------------------------------ HUD ------------------------------ */
    private val ticker = object : Runnable {
        override fun run() {
            if (recording && seg != null && SystemClock.elapsedRealtime() >= segDeadline) cycleSegment()
            renderHud()
            main.postDelayed(this, 250)
        }
    }

    private val storageTick = object : Runnable {
        override fun run() {
            io.execute { val f = Store.freeBytes(); main.post { freeBytes = f } }
            main.postDelayed(this, 15000)
        }
    }

    // setText relayouts even for the same text: only write changes
    private fun TextView.set(s: String) { if (text.toString() != s) text = s }

    private fun renderHud() {
        val s = seg
        val on = recording && s != null
        recBadge.set(if (on) "REC" else if (recording) "…" else "STANDBY")
        if (on != badgeOn) {
            badgeOn = on
            val c = if (on) getColor(R.color.danger) else 0xff7a828e.toInt()
            recBadge.setTextColor(if (on) c else getColor(R.color.text))
            recBadge.compoundDrawablesRelative[0]?.setTint(c)
        }
        btnRec.isActivated = recording
        val el = if (s != null) (SystemClock.elapsedRealtime() - s.startMs) / 1000 else 0
        recClock.set("${pad2(el / 60)}:${pad2(el % 60)}")
        segInfo.set(when {
            !recording -> "seg —"
            segSeconds > 0 -> "seg ${session?.segIndex} · ${segSeconds}s"
            else -> "single file"
        })
        val size = actualSize()
        resInfo.set(if (size == null) "—"
            else "${size.first}×${size.second}@${camFps.takeIf { it > 0 } ?: "—"} · ${s?.cfg?.bitrateMbps ?: int("bitrateMbps", 12)} Mb/s")
        imuInfo.set("IMU ${if (on && imuHz > 0) imuHz else "—"} Hz")
        // a fix older than 20 s is lost signal, not a position
        val fix = lastFix?.takeIf { SystemClock.elapsedRealtimeNanos() - it.atNs < 20_000_000_000L }
        gpsInfo.set(when {
            !bool("gps", true) -> "GPS off"
            fix != null -> "GPS ${fix.lat},${fix.lon} · ${fix.spd?.let { "$it m/s" } ?: "—"}"
            else -> gpsNote ?: "GPS —"
        })
        spaceInfo.set("GyroCam ${gb(ledger.bytes)} · free ${freeBytes?.let(::gb) ?: "—"}")

        val pct = min(100.0, ledger.bytes / maxBytes() * 100)
        storeFill.scaleX = (pct / 100).toFloat()
        storeFill.alpha = if (ledger.bytes > 0) 1f else 0.25f
        val color = getColor(if (pct >= 97) R.color.danger else if (pct >= 75) R.color.amber else R.color.accent)
        if (color != fillColor) { fillColor = color; storeFill.setBackgroundColor(color) }
        val sess = session
        if (pct >= 97 && recording && sess != null && !sess.capWarned) {
            sess.capWarned = true
            toast("Storage cap reached — oldest segments are being deleted", 4000)
        }
    }

    companion object {
        // process-wide: work posted while the activity goes away (final saves) still runs
        private val logThread = HandlerThread("gyrocam-log").apply { start() }
        private val log = Handler(logThread.looper)
        private val io = Executors.newSingleThreadExecutor()

        private val QUALITY = mapOf("2160p" to Quality.UHD, "1080p" to Quality.FHD, "720p" to Quality.HD, "480p" to Quality.SD)
        private val SHORT_SIDE = mapOf("2160p" to 2160, "1080p" to 1080, "720p" to 720, "480p" to 480)

        // Locale-free formatting: String.format would print Persian/Arabic digits on such phones
        private fun pad2(n: Long) = n.toString().padStart(2, '0')
        private fun gb(b: Long) = "${(b / 1e8).roundToLong() / 10.0} GB"
        private fun mb(b: Long) = "${(b / 1e5).roundToLong() / 10.0} MB"
        private fun round(x: Double, d: Int): Double { val m = Math.pow(10.0, d.toDouble()); return (x * m).roundToLong() / m }
    }
}
