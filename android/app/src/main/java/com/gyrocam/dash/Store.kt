package com.gyrocam.dash

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.PendingRecording
import androidx.camera.video.Recorder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Public storage: videos go to Movies/GyroCam, sensor logs to Documents/GyroCam.
 * API 29+ goes through MediaStore (rows stay IS_PENDING until published);
 * Android 8/9 write straight to the public directories and media-scan them.
 */
object Store {
    private const val DIR = "GyroCam"
    private val legacy get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

    /** an open output file that counts the bytes written to it */
    class Sink(val uri: Uri, out: OutputStream, val file: File?) : FilterOutputStream(out) {
        var bytes = 0L
            private set
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); bytes += len }
        override fun write(b: Int) { out.write(b); bytes++ }
    }

    /** a new log file in Documents/GyroCam */
    fun create(ctx: Context, name: String, mime: String): Sink {
        if (legacy) {
            val f = legacyFile(Environment.DIRECTORY_DOCUMENTS, name)
            return Sink(Uri.fromFile(f), FileOutputStream(f), f)
        }
        val cr = ctx.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/$DIR")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v)
            ?: throw IOException("MediaStore insert failed for $name")
        val out = try { cr.openOutputStream(uri, "w") } catch (e: Exception) { null }
        if (out == null) {
            cr.delete(uri, null, null)
            throw IOException("openOutputStream failed for $name")
        }
        return Sink(uri, out, null)
    }

    /** closes the file and makes it visible to other apps */
    fun publish(ctx: Context, s: Sink) {
        s.close()
        if (s.file != null) scan(ctx, s.uri)
        else ctx.contentResolver.update(s.uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    }

    /** a recording into Movies/GyroCam; on API 29+ CameraX also handles IS_PENDING */
    fun prepareVideo(ctx: Context, recorder: Recorder, name: String): PendingRecording =
        if (legacy) recorder.prepareRecording(ctx, FileOutputOptions.Builder(legacyFile(Environment.DIRECTORY_MOVIES, name)).build())
        else recorder.prepareRecording(ctx, MediaStoreOutputOptions.Builder(ctx.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$DIR")
            })
            .build())

    /** media-scan a legacy file:// output; MediaStore rows need nothing */
    fun scan(ctx: Context, uri: Uri) {
        if (uri.scheme == "file") MediaScannerConnection.scanFile(ctx, arrayOf(uri.path), null, null)
    }

    /** loop retention; files already gone (or no longer ours) count as deleted */
    fun delete(ctx: Context, uris: List<String>) {
        for (u in uris) {
            val uri = Uri.parse(u)
            try {
                if (uri.scheme == "file") {
                    // the scan drops the stale MediaStore row, so the gallery shows no broken item
                    if (File(uri.path!!).delete()) scan(ctx, uri)
                } else {
                    ctx.contentResolver.delete(uri, null, null)
                }
            } catch (e: RuntimeException) { /* already gone */ }
        }
    }

    fun freeBytes(): Long? =
        try { StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes } catch (e: RuntimeException) { null }

    private fun legacyFile(dirType: String, name: String): File {
        val root = File(Environment.getExternalStoragePublicDirectory(dirType), DIR)
        if (!root.exists() && !root.mkdirs()) throw IOException("cannot create $root")
        return File(root, name)
    }
}

/** Saved segments, oldest first ({ts, base, bytes, uris}), so loop retention can delete them. */
class Ledger(private val prefs: SharedPreferences) {
    private val entries = try { JSONArray(prefs.getString(KEY, null) ?: "[]") } catch (e: Exception) { JSONArray() }
    var bytes = (0 until entries.length()).sumOf { entries.optJSONObject(it)?.optLong("bytes") ?: 0L }
        private set

    fun add(base: String, bytes: Long, uris: List<String>) {
        entries.put(JSONObject().put("ts", System.currentTimeMillis()).put("base", base).put("bytes", bytes).put("uris", JSONArray(uris)))
        this.bytes += bytes
        save()
    }

    /** drops the oldest entries over either cap; returns their files for deletion */
    fun prune(maxBytes: Long, keep: Int): List<String> {
        val doomed = ArrayList<String>()
        val before = entries.length()
        while (entries.length() > keep || (bytes > maxBytes && entries.length() > 1)) {
            val e = entries.optJSONObject(0)
            entries.remove(0)
            if (e == null) continue
            bytes -= e.optLong("bytes")
            val u = e.optJSONArray("uris") ?: continue
            for (i in 0 until u.length()) u.optString(i).takeIf { it.isNotEmpty() }?.let(doomed::add)
        }
        if (entries.length() != before) save()
        return doomed
    }

    private fun save() = prefs.edit().putString(KEY, entries.toString()).apply()

    private companion object { const val KEY = "ledger.v1" }
}
