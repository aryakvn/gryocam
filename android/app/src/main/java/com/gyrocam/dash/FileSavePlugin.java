package com.gyrocam.dash;

import android.Manifest;
import android.content.ContentValues;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.MediaStore;
import android.util.Base64;

import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.getcapacitor.JSArray;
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
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
 *   markDone({uri})                       (close the stream if still open, then publish
 *                                          pending rows / media-scan legacy files)
 *   delete({uri})                         -> {ok}
 *   deleteMany({uris})                    -> {deleted}  (loop retention, one call)
 *   storageStats()                        -> {availableBytes}
 *
 * Binary pipe: when the WebView supports ArrayBuffer web messages, a
 * `GyroCamPipe` object is injected into the page. Posting
 *   [u32 id][u32 uriLen][uri utf-8][payload bytes]
 * appends the payload to the open stream of `uri` and replies "id:ok" or
 * "id:err:<msg>". Raw bytes skip base64 and the JSON plugin bridge, which
 * copied every video chunk several times over in both heaps.
 */
@CapacitorPlugin(
        name = "FileSave",
        permissions = @Permission(alias = "storage",
                strings = { Manifest.permission.WRITE_EXTERNAL_STORAGE }))
public class FileSavePlugin extends Plugin {

    /** uri -> currently open output stream (single process lifetime);
     *  shared by plugin calls and the pipe's writer thread */
    private final Map<Uri, OutputStream> streams = new ConcurrentHashMap<>();
    /** uri -> legacy (API <= 28) backing file, needed for media scanning */
    private final Map<Uri, File> legacyFiles = new ConcurrentHashMap<>();

    /** pipe writes run off the UI thread, one at a time, in arrival order */
    private ExecutorService pipeWriter;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public void load() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                || !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)) {
            return;   // old WebView: the web layer falls back to base64 append()
        }
        try {
            Uri local = Uri.parse(getBridge().getLocalUrl());
            String origin = local.getScheme() + "://" + local.getAuthority();
            pipeWriter = Executors.newSingleThreadExecutor();
            WebViewCompat.addWebMessageListener(getBridge().getWebView(), "GyroCamPipe",
                    Collections.singleton(origin), this::onPipeMessage);
        } catch (RuntimeException e) {
            if (pipeWriter != null) { pipeWriter.shutdown(); pipeWriter = null; }
        }
    }

    @Override
    protected void handleOnDestroy() {
        if (pipeWriter != null) pipeWriter.shutdown();
        // the activity is going (Back, or rebuilt after a WebView crash) while the
        // process lives on: close files still being written so their descriptors
        // don't leak. Their MediaStore rows stay pending, as after an app crash.
        for (OutputStream os : streams.values()) {
            try { os.close(); } catch (IOException ignored) { }
        }
        streams.clear();
        legacyFiles.clear();
        super.handleOnDestroy();
    }

    private void onPipeMessage(android.webkit.WebView view, WebMessageCompat message, Uri sourceOrigin,
                               boolean isMainFrame, JavaScriptReplyProxy reply) {
        if (!isMainFrame || pipeWriter == null) return;
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
                || message.getType() != WebMessageCompat.TYPE_ARRAY_BUFFER) return;
        final byte[] buf = message.getArrayBuffer();
        try {
            pipeWriter.execute(() -> writePiped(buf, reply));
        } catch (java.util.concurrent.RejectedExecutionException ignored) { /* shutting down */ }
    }

    private void writePiped(byte[] buf, JavaScriptReplyProxy reply) {
        int id = -1;
        String result;
        try {
            ByteBuffer bb = ByteBuffer.wrap(buf);   // big-endian, as the JS side writes it
            id = bb.getInt();
            int uriLen = bb.getInt();
            if (uriLen < 0 || uriLen > bb.remaining()) throw new IOException("bad header");
            String uriStr = new String(buf, 8, uriLen, StandardCharsets.UTF_8);
            OutputStream os = streams.get(Uri.parse(uriStr));
            // same rule as append(): never reopen a stream we don't hold
            if (os == null) throw new IOException("no open stream for " + uriStr);
            int off = 8 + uriLen;
            if (buf.length > off) os.write(buf, off, buf.length - off);
            result = id + ":ok";
        } catch (IOException | RuntimeException e) {
            result = id + ":err:" + e;
        }
        final String msg = result;
        main.post(() -> {
            try { reply.postMessage(msg); } catch (RuntimeException ignored) { /* page gone */ }
        });
    }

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
            // closing here saves the web layer a separate append(close) round trip
            OutputStream open = streams.remove(uri);
            if (open != null) open.close();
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
            call.resolve();
        } catch (IOException | RuntimeException e) {
            call.reject("markDone: " + e);
        }
    }

    /* ------------------------------------------------------------------ */
    @PluginMethod
    public void delete(PluginCall call) {
        String uriStr = call.getString("uri");
        if (uriStr == null) { call.reject("uri is required"); return; }
        JSObject ret = new JSObject();
        ret.put("ok", deleteUri(Uri.parse(uriStr)));
        call.resolve(ret);
    }

    @PluginMethod
    public void deleteMany(PluginCall call) {
        JSArray uris = call.getArray("uris");
        int deleted = 0;
        if (uris != null) {
            for (int i = 0; i < uris.length(); i++) {
                String uriStr = uris.optString(i, null);
                if (uriStr != null && !uriStr.isEmpty() && deleteUri(Uri.parse(uriStr))) deleted++;
            }
        }
        JSObject ret = new JSObject();
        ret.put("deleted", deleted);
        call.resolve(ret);
    }

    private boolean deleteUri(Uri uri) {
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
        return ok;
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
