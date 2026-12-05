package com.endif.marginbridge;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;

/**
 * Invisible entry point for marginbridge://start and marginbridge://control.
 * The plugin uses the control URI to press the same service actions as the
 * notification buttons, which works even when the loopback HTTP server is
 * asleep. Finishes immediately, so no UI is shown.
 */
public class WakeActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String action = BridgeService.ACTION_START;
        Uri data = getIntent() == null ? null : getIntent().getData();
        if (data != null && "control".equals(data.getHost())) {
            String a = data.getQueryParameter("action");
            if ("pause".equals(a)) action = BridgeService.ACTION_PAUSE;
            else if ("resume".equals(a)) action = BridgeService.ACTION_RESUME;
            else if ("stop".equals(a)) action = BridgeService.ACTION_STOP;
            else if ("next".equals(a)) action = BridgeService.ACTION_NEXT;
            else if ("prev".equals(a)) action = BridgeService.ACTION_PREV;
        }
        Intent i = new Intent(this, BridgeService.class).setAction(action);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
        finish();
    }
}
