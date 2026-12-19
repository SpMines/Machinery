package com.pulse.tracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import androidx.core.content.ContextCompat;

public class PulseAlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
        String token = prefs.getString(PulseSyncService.KEY_TOKEN, "");
        if (token != null && !token.isEmpty()) {
            try {
                Intent svc = new Intent(context, PulseSyncService.class);
                ContextCompat.startForegroundService(context, svc);
            } catch (Exception ignored) {}
            PulseSyncService.scheduleWatchdog(context);
        }
    }
}
