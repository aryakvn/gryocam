package com.gyrocam.dash;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.SystemClock;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebView;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.WebViewListener;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.util.List;

/**
 * CrashGuard — keeps a WebView crash from taking the app down, and tells the
 * web layer how the previous run ended so it can react (switch video format).
 *
 * Capacitor's WebViewClient leaves onRenderProcessGone unhandled, and Android
 * then kills the whole app. Here the activity is rebuilt instead: that
 * destroys the dead WebView and loads the app in a new one.
 *
 *   arm({format})   a take is recording in this video format ('webm' | 'mp4');
 *                   written to disk at once, so a crash a moment later still finds it
 *   disarm()        the take stopped cleanly
 *   lastExit()   -> {format?, cause?}: the format armed when the previous run
 *                   ended (absent if no take was running) and why it ended:
 *                   'renderer-crash' | 'renderer-killed' (WebView renderer, this process),
 *                   'crash' | 'native-crash' (the app process; API 30+ only), or
 *                   absent (a normal exit, or unknown). Clears the armed format.
 */
@CapacitorPlugin(name = "CrashGuard")
public class CrashGuardPlugin extends Plugin {

    private static final String PREFS = "gyrocam.crashguard";

    /** renderer death in this process; the activity was rebuilt after it */
    private static volatile String rendererGone = null;
    /** elapsedRealtime of the last rebuild, to stop a crash-on-load loop */
    private static long rebuiltAt = 0;
    /** the previous process's exit is looked up once, by the first lastExit() */
    private static boolean processChecked = false;

    @Override
    public void load() {
        getBridge().addWebViewListener(new WebViewListener() {
            @Override
            public boolean onRenderProcessGone(WebView webView, RenderProcessGoneDetail detail) {
                long now = SystemClock.elapsedRealtime();
                // died again during the rebuilt app's startup: rebuilding would loop
                if (rebuiltAt != 0 && now - rebuiltAt < 5000) return false;
                rebuiltAt = now;
                rendererGone = detail.didCrash() ? "renderer-crash" : "renderer-killed";
                // this WebView can't be used again; recreate() destroys it
                // (Capacitor does in onDetachedFromWindow) and starts a new one
                Activity a = getActivity();
                if (a != null && !a.isFinishing()) a.recreate();
                return true;
            }
        });
    }

    private SharedPreferences prefs() {
        return getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @PluginMethod
    public void arm(PluginCall call) {
        String format = call.getString("format");
        if (format == null) { call.reject("format is required"); return; }
        // commit, not apply: apply() writes to disk later, after a crash would have hit
        prefs().edit().putString("format", format).putLong("at", System.currentTimeMillis()).commit();
        call.resolve();
    }

    @PluginMethod
    public void disarm(PluginCall call) {
        prefs().edit().clear().commit();
        call.resolve();
    }

    @PluginMethod
    public void lastExit(PluginCall call) {
        SharedPreferences p = prefs();
        String format = p.getString("format", null);
        String cause = rendererGone;
        if (cause == null && !processChecked) cause = previousProcessCrash(p.getLong("at", 0));
        rendererGone = null;
        processChecked = true;
        p.edit().clear().commit();

        JSObject ret = new JSObject();
        ret.put("format", format);
        ret.put("cause", cause);
        call.resolve(ret);
    }

    /** 'crash' / 'native-crash' if this app's previous process died that way after `since`, else null */
    private String previousProcessCrash(long since) {
        if (since == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        try {
            ActivityManager am = (ActivityManager) getContext().getSystemService(Context.ACTIVITY_SERVICE);
            String pkg = getContext().getPackageName();
            List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(pkg, 0, 8);
            for (ApplicationExitInfo e : exits) {   // newest first
                if (!pkg.equals(e.getProcessName())) continue;   // only the main process
                // older than the take: its own exit wasn't recorded (e.g. the phone died)
                if (e.getTimestamp() < since) return null;
                if (e.getReason() == ApplicationExitInfo.REASON_CRASH) return "crash";
                if (e.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE) return "native-crash";
                return null;
            }
        } catch (RuntimeException ignored) { /* no exit info */ }
        return null;
    }
}
