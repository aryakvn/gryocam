package com.gyrocam.dash;

import android.app.Activity;
import android.content.pm.ActivityInfo;

import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * Orientation — locks the activity to portrait or landscape. The WebView
 * camera rotates its frames to match the display, so the lock decides
 * whether recorded video comes out vertical or horizontal.
 *
 *   lock({mode})   mode: 'portrait' | 'landscape' | 'auto'
 *
 * The sensor variants keep both rotations of the locked orientation (a phone
 * mounted upside down still gets upright video); 'auto' hands control back to
 * the system, including the user's rotation lock.
 */
@CapacitorPlugin(name = "Orientation")
public class OrientationPlugin extends Plugin {

    @PluginMethod
    public void lock(PluginCall call) {
        String mode = call.getString("mode", "auto");
        final int req;
        switch (mode) {
            case "portrait": req = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT; break;
            case "landscape": req = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE; break;
            case "auto": req = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED; break;
            default: call.reject("Unknown orientation mode: " + mode); return;
        }
        Activity a = getActivity();
        if (a == null) { call.reject("No activity"); return; }
        a.runOnUiThread(() -> {
            a.setRequestedOrientation(req);
            call.resolve();
        });
    }
}
