package com.gyrocam.dash;

import android.Manifest;
import android.content.ContentValues;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;
import android.util.Base64;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * FileSave — small native plugin that lets the web layer save large files
 * to public media storage in chunks (the Capacitor Filesystem plugin has a
 * string-based API that is impractical for multi-hundred-MB videos).
 *
 * Routing (decided by MIME type, so MediaStore never rejects a mismatch):
 *   video/*          -> MediaStore Video collection  -> Movies/<subDir>
 *   anything else     -> MediaStore Files collection  -> Documents/<subDir>
 *
 * Lifecycle used by the web layer:
 *   insert({name, mime, subDir})          -> {uri}   (row created, stream opened)
 *   append({uri, b64, close})             (base64 chunks, 'close' finishes the file)
 *   markDone({uri})                       (publish pending rows / media-scan legacy files)
 *   delete({uri})                         -> {ok}    (loop retention)
 *   storageStats()                        -> {availableBytes}
 */
@CapacitorPlugin(
        name = "FileSave",
        permissions = @Permission(alias = "storage",
                strings = { Manifest.permission.WRITE_EXTERNAL_STORAGE }))
public class FileSavePlugin extends Plugin {

    /** uri -> currently open output stream (single process lifetime) */
    private final Map<Uri, OutputStream> streams = new HashMap<>();
    /** uri -> legacy (API <= 28) backing file, needed for media scanning */
    private final Map<Uri, File> legacyFiles = new HashMap<>();

    /* ------------------------------------------------------------------ */
    @PluginMethod
    public void insert(PluginCall call) {
        // Android 8/9 write straight to the public dirs, which needs the
        // runtime storage grant; API 29+ goes through MediaStore and needs none
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && getPermissionState("storage") != PermissionState.GRANTED) {
            requestPermissionForAlias("storage", call, "storagePermCallback");
            return;
        }
        doInsert(call);
    }

    @PermissionCallback
    private void storagePermCallback(PluginCall call) {
        if (getPermissionState("storage") == PermissionState.GRANTED) {
            doInsert(call);
        } else {
            call.reject("Storage permission denied: videos cannot be saved on this Android version without it");
        }
    }

    private void doInsert(PluginCall call) {
        String name = call.getString("name");
        String mime = call.getString("mime");
        String subDir = call.getString("subDir");
        if (name == null || name.isEmpty()) { call.reject("name is required"); return; }
        if (mime == null || mime.isEmpty()) mime = "application/octet-stream";
        if (subDir == null) subDir = "GyroCam";

        try {
            Uri uri;
            OutputStream os;
            File legacyFile = null;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                boolean isVideo = mime.startsWith("video/");
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        (isVideo ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_DOCUMENTS)
                                + "/" + subDir);
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);

                Uri collection = isVideo
                        ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        : MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                uri = getContext().getContentResolver().insert(collection, v);
                if (uri == null && isVideo) {
                    // fall back for devices without a primary volume handle
                    uri = getContext().getContentResolver().insert(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
                }
                if (uri == null) { call.reject("MediaStore insert failed for " + name); return; }

                os = getContext().getContentResolver().openOutputStream(uri, "w");
                if (os == null) {
                    getContext().getContentResolver().delete(uri, null, null);
                    call.reject("openOutputStream failed for " + name);
                    return;
                }
            } else {
                // Android 8/9: direct file path under the public dir
                File root = new File(Environment.getExternalStoragePublicDirectory(
                        mime.startsWith("video/") ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_DOCUMENTS),
                        subDir);
                if (!root.exists() && !root.mkdirs()) {
                    call.reject("cannot create " + root);
                    return;
                }
                legacyFile = new File(root, name);
                os = new FileOutputStream(legacyFile);
                uri = Uri.fromFile(legacyFile);
            }

            streams.put(uri, os);
            if (legacyFile != null) legacyFiles.put(uri, legacyFile);

            JSObject ret = new JSObject();
            ret.put("uri", uri.toString());
            call.resolve(ret);
        } catch (IOException | RuntimeException e) {
            call.reject("insert: " + e);
        }
    }

    /* ------------------------------------------------------------------ */
    @PluginMethod
    public void append(PluginCall call) {
        String uriStr = call.getString("uri");
        String b64 = call.getString("b64");
        Boolean close = call.getBoolean("close", false);
        if (uriStr == null) { call.reject("uri is required"); return; }
        if (b64 == null) b64 = "";

        Uri uri = Uri.parse(uriStr);
        try {
            OutputStream os = streams.get(uri);
            if (os == null) {
                // stream unknown to this process (e.g. restart) — reject rather
                // than silently reopening: "wa" mode on a finished file would
                // append to media the user already sees, corrupting it.
                call.reject("no open stream for " + uriStr);
                return;
            }
            if (!b64.isEmpty()) {
                byte[] buf = Base64.decode(b64, Base64.NO_WRAP);
                if (buf.length > 0) os.write(buf);
            }
            if (close) {
                os.close();
                streams.remove(uri);
            }
            call.resolve();
        } catch (IOException | RuntimeException e) {
            call.reject("append: " + e);
        }
    }

    /* ------------------------------------------------------------------ */
    @PluginMethod
    public void markDone(PluginCall call) {
        String uriStr = call.getString("uri");
        if (uriStr == null) { call.reject("uri is required"); return; }
        Uri uri = Uri.parse(uriStr);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContext().getContentResolver().update(uri, v, null, null);
            } else {
                File f = legacyFiles.remove(uri);
                if (f != null && f.exists()) {
                    MediaScannerConnection.scanFile(getContext(),
                            new String[]{f.getAbsolutePath()}, null, null);
                }
            }
            streams.remove(uri);
            call.resolve();
        } catch (RuntimeException e) {
            call.reject("markDone: " + e);
        }
    }

    /* ------------------------------------------------------------------ */
    @PluginMethod
    public void delete(PluginCall call) {
        String uriStr = call.getString("uri");
        if (uriStr == null) { call.reject("uri is required"); return; }
        Uri uri = Uri.parse(uriStr);
        // close any stream still open (e.g. cleanup after a failed mid-write
        // append) so the fd doesn't leak and the file can really go away
        OutputStream open = streams.remove(uri);
        if (open != null) {
            try { open.close(); } catch (IOException ignored) { }
        }
        boolean ok;
        if ("file".equals(uri.getScheme())) {
            File f = new File(uri.getPath());
            ok = f.delete();
            if (ok) {
                // drop the stale MediaStore row so the gallery shows no broken item
                MediaScannerConnection.scanFile(getContext(),
                        new String[]{f.getAbsolutePath()}, null, null);
            }
        } else {
            try {
                ok = getContext().getContentResolver().delete(uri, null, null) > 0;
            } catch (SecurityException | IllegalArgumentException e) {
                ok = false; // not ours anymore (e.g. user removed it) — treat as gone
            }
        }
        legacyFiles.remove(uri);
        JSObject ret = new JSObject();
        ret.put("ok", ok);
        call.resolve(ret);
    }

    /* ------------------------------------------------------------------ */
    @PluginMethod
    public void storageStats(PluginCall call) {
        long available = -1;
        try {
            StatFs stat = new StatFs(Environment.getExternalStorageDirectory().getAbsolutePath());
            available = stat.getAvailableBytes();
        } catch (RuntimeException e) { /* leave as -1 */ }
        JSObject ret = new JSObject();
        // null (not -1): the HUD prints "free —" instead of "free -1.0 GB"
        // when the stat is unavailable
        ret.put("availableBytes", available >= 0 ? available : null);
        call.resolve(ret);
    }
}
