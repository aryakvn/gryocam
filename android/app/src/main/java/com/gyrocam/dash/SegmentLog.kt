package com.gyrocam.dash

import java.io.OutputStream
import java.io.Writer
import kotlin.math.abs
import kotlin.math.roundToLong

/** One GPS fix; `atNs` is on the elapsedRealtimeNanos clock. */
class Fix(val atNs: Long, val lat: Double?, val lon: Double?, val spd: Double?, val hdg: Long?, val acc: Long?)

/**
 * One segment's sensor log (format `gyrocam-sensors`, version 1; see README),
 * streamed to its JSON and CSV outputs while recording. Not thread-safe: the
 * app only touches it on its log thread.
 *
 * Clocks: `t0Ns` is the segment start on the elapsedRealtimeNanos clock
 * (SensorEvent and Location timestamps); `frameT0Ns` is the same instant on
 * the camera's timestamp clock, which is either that one or CLOCK_MONOTONIC.
 */
class SegmentLog(
    json: OutputStream?, csv: OutputStream?,
    head: String,                 // the JSON fields known at segment start, as one object
    private val rateHz: Int,
    private val t0Ns: Long,
    private val frameT0Ns: Long,
) {
    private val json: Writer? = json?.bufferedWriter()
    private val csv: Writer? = csv?.bufferedWriter()

    // flat rows (NaN = null): samples [t, ax, ay, az, ra, rb, rg], frames [t, media_time]
    private val samples = Rows(7)
    private val frames = Rows(2)
    private val fixes = ArrayList<Fix>()
    private val fixT = ArrayList<Long>()
    private var logged = 0
    private var fi = 0          // CSV join cursors: samples come in time order, so they only move forward
    private var gi = 0
    private var lastSampleT = Double.NEGATIVE_INFINITY
    private var firstFrameNs = -1L

    /** set once the video has started: earlier frames are not in the file */
    var started = false

    init {
        this.json?.write(head.dropLast(1) + ",\n\"samples\":[")
        this.csv?.write(CSV_HEAD + "\n")
    }

    /** accelerometer (m/s², incl. gravity) + latest gyro (rad/s); false if dropped by the rate limit */
    fun sample(atNs: Long, ax: Float, ay: Float, az: Float, gyro: FloatArray): Boolean {
        val t = ms(atNs - t0Ns).toDouble()
        if (t - lastSampleT < 1000.0 / rateHz - 2) return false
        lastSampleT = t
        val o = samples.add()
        val a = samples.a
        a[o] = t
        a[o + 1] = ax.toDouble(); a[o + 2] = ay.toDouble(); a[o + 3] = az.toDouble()
        // alpha/beta/gamma = rotation about z/x/y, as in the web DeviceMotion API this format came from
        a[o + 4] = Math.toDegrees(gyro[2].toDouble())
        a[o + 5] = Math.toDegrees(gyro[0].toDouble())
        a[o + 6] = Math.toDegrees(gyro[1].toDouble())
        return true
    }

    /** a camera frame's SENSOR_TIMESTAMP */
    fun frame(atNs: Long) {
        if (!started) return
        if (firstFrameNs < 0) firstFrameNs = atNs
        val o = frames.add()
        frames.a[o] = ms(atNs - frameT0Ns).toDouble()
        frames.a[o + 1] = (atNs - firstFrameNs) / 1e9
    }

    fun fix(f: Fix) {
        fixes.add(f)
        fixT.add(ms(f.atNs - t0Ns))
    }

    /** writes the samples that are LOG_LAG old (all: every one), with the nearest frame and fix joined on in the CSV */
    fun flush(nowNs: Long, all: Boolean = false) {
        val cut = if (all) Double.POSITIVE_INFINITY else (ms(nowNs - t0Ns) - LOG_LAG).toDouble()
        val a = samples.a
        val f = frames.a
        val nF = frames.n
        var i = samples.r
        while (i < samples.n && a[i * 7] <= cut) {
            val o = i * 7
            val t = a[o]
            val ax = r3(a[o + 1]); val ay = r3(a[o + 2]); val az = r3(a[o + 3])
            val ra = r3(a[o + 4]); val rb = r3(a[o + 5]); val rg = r3(a[o + 6])
            json?.apply {
                write(if (logged > 0) ",\n" else "\n")
                write("{\"t\":${t.toLong()},\"ax\":${nul(ax)},\"ay\":${nul(ay)},\"az\":${nul(az)}," +
                    "\"ra\":${nul(ra)},\"rb\":${nul(rb)},\"rg\":${nul(rg)}}")
            }
            logged++
            csv?.apply {
                while (fi + 1 < nF && abs(f[(fi + 1) * 2] - t) < abs(f[fi * 2] - t)) fi++
                while (gi + 1 < fixes.size && abs(fixT[gi + 1] - t) < abs(fixT[gi] - t)) gi++
                val fm = if (nF > 0 && abs(f[fi * 2] - t) <= FRAME_GAP) r3(f[fi * 2 + 1]) else ""
                val g = if (fixes.isNotEmpty() && abs(fixT[gi] - t) <= GPS_GAP) fixes[gi] else null
                write("${t.toLong()},$fm,$ax,$ay,$az,$ra,$rb,$rg,")
                write(if (g == null) ",,,\n" else "${cn(g.lat)},${cn(g.lon)},${cn(g.spd)},${cn(g.hdg)}\n")
            }
            i++
        }
        samples.r = i
        samples.compact()
    }

    /** writes everything left and the JSON tail, then flushes; the caller closes the streams */
    fun finish(durationS: Double) {
        flush(0, all = true)
        json?.apply {
            write("\n],\n\"frames\":[")
            for (k in 0 until frames.n) {
                write(if (k > 0) ",\n" else "\n")
                write("{\"t\":${frames.a[k * 2].toLong()},\"media_time\":${nul(r3(frames.a[k * 2 + 1]))}}")
            }
            write("\n],\n\"gps\":[")
            fixes.forEachIndexed { k, g ->
                write(if (k > 0) ",\n" else "\n")
                write("{\"t\":${fixT[k]},\"lat\":${jn(g.lat)},\"lon\":${jn(g.lon)},\"spd\":${jn(g.spd)}," +
                    "\"hdg\":${g.hdg ?: "null"},\"acc\":${g.acc ?: "null"}}")
            }
            write("\n],\n\"sensors\":{\"requested_rate_hz\":$rateHz,\"received_samples\":$logged,\"units\":{" +
                "\"t\":\"ms since segment start (sensor and camera timestamps)\"," +
                "\"ax_ay_az\":\"m/s^2, including gravity (Android accelerometer)\"," +
                "\"ra_rb_rg\":\"deg/s rotation rate (alpha=z, beta=x, gamma=y axes)\"," +
                "\"media_time\":\"s on the video timeline, from the first recorded frame\"}}," +
                "\"duration_s\":${(durationS * 100).roundToLong() / 100.0}}\n")
            flush()
        }
        csv?.flush()
    }

    /** growable flat DoubleArray, `stride` numbers per row; `r` = rows already written out */
    private class Rows(val stride: Int) {
        var a = DoubleArray(stride * 1024)
        var n = 0
        var r = 0
        fun add(): Int {
            if ((n + 1) * stride > a.size) a = a.copyOf(a.size * 2)
            return n++ * stride
        }
        // drop written rows once they are at least half the buffer (amortised O(1))
        fun compact() {
            if (r * 2 < n) return
            System.arraycopy(a, r * stride, a, 0, (n - r) * stride)
            n -= r
            r = 0
        }
    }

    companion object {
        const val CSV_HEAD = "t_ms,media_time_s,ax,ay,az,ra,rb,rg,lat,lon,speed_mps,heading_deg"
        private const val FRAME_GAP = 150.0   // ms: frame stamp joined to the nearest sample
        private const val GPS_GAP = 2500.0    // ms: fix joined to the nearest sample
        // a sample is written once it is this old: its nearest frame and fix have arrived by then
        private const val LOG_LAG = 3000L

        private fun ms(ns: Long) = Math.floorDiv(ns + 500_000, 1_000_000)
        private fun nul(s: String) = s.ifEmpty { "null" }
        private fun cn(x: Any?) = x?.toString() ?: ""
        private fun jn(x: Double?) = x?.toString() ?: "null"

        /** 3-decimal text, "" for NaN/Infinity */
        fun r3(v: Double): String {
            if (!v.isFinite()) return ""
            val r = (v * 1000).roundToLong()
            return if (r % 1000 == 0L) (r / 1000).toString() else (r / 1000.0).toString()
        }
    }
}
