package com.gyrocam.dash;

import android.Manifest;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.util.ArrayList;
import java.util.List;

/**
 * AppPermissions — asks for every runtime permission the app needs in one
 * batch at startup. Android can't grant dangerous permissions at install
 * time, and overlapping requests (WebView getUserMedia + Geolocation plugin
 * + FileSave storage) get cancelled by the OS: a dialog never shows or comes
 * back denied, and only an app restart recovers. One sequential request
 * before the camera/GPS start avoids that.
 *
 *   check()         -> {camera, microphone, location[, storage]}  (no dialog)
 *   requestAll()    -> same shape, after asking for whatever is missing
 *                      ('granted' | 'prompt' | 'prompt-with-rationale' | 'denied' = permanently denied)
 *   openSettings()  opens this app's system settings page (permanently denied grants)
 */
@CapacitorPlugin(
        name = "AppPermissions",
        permissions = {
                @Permission(alias = "camera", strings = { Manifest.permission.CAMERA }),
                @Permission(alias = "microphone", strings = { Manifest.permission.RECORD_AUDIO }),
                @Permission(alias = "location", strings = {
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION }),
                // WRITE_EXTERNAL_STORAGE is only declared up to API 28 (see FileSavePlugin)
                @Permission(alias = "storage", strings = { Manifest.permission.WRITE_EXTERNAL_STORAGE })
        })
public class AppPermissionsPlugin extends Plugin {

    private String[] aliases() {
        List<String> a = new ArrayList<>();
        a.add("camera");
        a.add("microphone");
        a.add("location");
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) a.add("storage");
        return a.toArray(new String[0]);
    }

    @PluginMethod
    public void check(PluginCall call) {
        call.resolve(states());
    }

    @PluginMethod
    public void requestAll(PluginCall call) {
        List<String> missing = new ArrayList<>();
        for (String alias : aliases()) {
            if (getPermissionState(alias) != PermissionState.GRANTED) missing.add(alias);
        }
        if (missing.isEmpty()) {
            call.resolve(states());
            return;
        }
        requestPermissionForAliases(missing.toArray(new String[0]), call, "requestAllCallback");
    }

    @PermissionCallback
    private void requestAllCallback(PluginCall call) {
        call.resolve(states());
    }

    @PluginMethod
    public void openSettings(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getContext().getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Could not open app settings", e);
        }
    }

    private JSObject states() {
        JSObject out = new JSObject();
        for (String alias : aliases()) {
            PermissionState s = getPermissionState(alias);
            out.put(alias, s == null ? "denied" : s.toString());
        }
        return out;
    }
}
