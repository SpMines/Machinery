package com.pulse.tracker;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.util.concurrent.TimeUnit;

public class PulseSyncWorker extends Worker {

    private static final String UNIQUE_WORK_NAME = "pulse_sync_watchdog_work";

    public PulseSyncWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    public static void schedule(Context ctx) {
        if (ctx == null) return;
        try {
            Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();

            PeriodicWorkRequest req = new PeriodicWorkRequest.Builder(
                    PulseSyncWorker.class,
                    15,
                    TimeUnit.MINUTES
            )
                    .setConstraints(constraints)
                    .build();

            WorkManager.getInstance(ctx.getApplicationContext())
                    .enqueueUniquePeriodicWork(
                            UNIQUE_WORK_NAME,
                            ExistingPeriodicWorkPolicy.KEEP,
                            req
                    );
        } catch (Throwable ignored) {}
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            String token = prefs.getString(PulseSyncService.KEY_TOKEN, "");
            if (token != null && !token.isEmpty()) {
                Intent svcIntent = new Intent(ctx, PulseSyncService.class);
                svcIntent.setPackage(ctx.getPackageName());
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(ctx, svcIntent);
                } else {
                    ctx.startService(svcIntent);
                }
            }
            PulseSyncService.tryRebindNotifListener(ctx);
            PulseSyncService.scheduleWatchdog(ctx);
            return Result.success();
        } catch (Throwable ignored) {
            return Result.retry();
        }
    }
}
