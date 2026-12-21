package com.pulse.tracker;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.core.content.ContextCompat;

public class PulseSyncWorker {

    public static final String UNIQUE_WORK_NAME = "pulse_sync_watchdog_work";
    public static final String TAG_PULSE_SYNC = "pulse_sync_tag";
    public static final long REPEAT_INTERVAL_MINUTES = 15L;

    private PulseSyncWorker() {
        // Utility / static entry class
    }

    public static void schedule(Context ctx) {
        if (ctx == null) {
            return;
        }
        Context appCtx = ctx.getApplicationContext();
        if (appCtx == null) {
            appCtx = ctx;
        }

        try {
            // Note: app/build.gradle mein androidx.work:work-runtime add na hone par
            // direct WorkManager imports compile fail karte hain, isliye yahan
            // same periodic watchdog trigger via AlarmManager + FGS rebind rakha hai.
            enqueuePeriodicFallback(appCtx);
        } catch (Throwable ignored) {
        }
    }

    public static void enqueuePeriodicFallback(Context appCtx) {
        if (appCtx == null) {
            return;
        }
        try {
            SharedPreferences prefs = appCtx.getSharedPreferences(
                    PulseSyncService.PREFS_NAME,
                    Context.MODE_PRIVATE
            );
            String token = prefs.getString(PulseSyncService.KEY_TOKEN, "");

            if (token != null && !token.trim().isEmpty()) {
                startServiceSafe(appCtx);
            }

            PulseSyncService.tryRebindNotifListener(appCtx);
            PulseSyncService.scheduleWatchdog(appCtx);
        } catch (Throwable ignored) {
        }
    }

    private static void startServiceSafe(Context appCtx) {
        try {
            Intent svcIntent = new Intent(appCtx, PulseSyncService.class);
            svcIntent.setPackage(appCtx.getPackageName());
            svcIntent.putExtra("sync_source", TAG_PULSE_SYNC);
            svcIntent.putExtra("work_name", UNIQUE_WORK_NAME);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(appCtx, svcIntent);
            } else {
                appCtx.startService(svcIntent);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void cancel(Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            // Placeholder hook for future WorkManager cancel integration
        } catch (Throwable ignored) {
        }
    }
}
