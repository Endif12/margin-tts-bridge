package com.endif.marginbridge;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;

/**
 * Invisible entry point for marginbridge://start. Starts the bridge service
 * and finishes immediately, so the reader can wake the app without showing UI.
 */
public class WakeActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent i = new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
        finish();
    }
}
