package com.endif.marginbridge;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Fired by AlarmManager after the idle grace period (works in Doze, where a
 * Handler would sleep). Only stops the service if it is really idle, so a
 * playback that started in the meantime is not cut off.
 */
public class IdleReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (!BridgeService.idleNow()) return;
            context.stopService(new Intent(context, BridgeService.class));
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(1);
        } catch (Exception ignored) {
        }
    }
}
