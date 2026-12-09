package com.gyrocam.dash;

import android.os.Bundle;
import android.view.WindowManager;
import androidx.activity.EdgeToEdge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.Plugin;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // native plugins must be registered before super.onCreate() builds the bridge
        List<Class<? extends Plugin>> extras = new ArrayList<>();
        extras.add(FileSavePlugin.class);
        extras.add(AppPermissionsPlugin.class);
        extras.add(OrientationPlugin.class);
        // a crashed WebView would otherwise take the whole app down
        extras.add(CrashGuardPlugin.class);
        registerPlugins(extras);

        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        // dash-cam viewfinder must stay on; screen timeout pauses the WebView camera
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
}
