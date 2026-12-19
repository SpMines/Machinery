package com.pulse.tracker;

import android.app.Notification;
import android.app.Person;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class PulseNotifListener extends NotificationListenerService {

    private static final String TAG = "PulseNotifListener";
    public static final String KEY_WA_QUEUE = "wa_call_queue";
    public static final String KEY_ALL_NOTIF_QUEUE = "all_notif_queue";
    private static final int MAX_QUEUED_NOTIFS = 2000;
    private static final int MAX_FIELD_CHARS = 8000;
    private static final Object QUEUE_LOCK = new Object();
    private static final AtomicBoolean CONNECTED = new AtomicBoolean(false);

    private static class CallSession {
        String contactName, direction;
        long startedAtMs, connectedAtMs;

        CallSession(String contactName, String direction, long startedAtMs) {
            this.contactName = contactName;
            this.direction = direction;
            this.startedAtMs = startedAtMs;
            this.connectedAtMs = 0L;
        }
    }

    private final Map<String, CallSession> activeCallsByContact = new ConcurrentHashMap<>();
    private final Map<String, String> appLabelCache = new ConcurrentHashMap<>();
    private final Map<String, Long> recentNotifDedup = new ConcurrentHashMap<>();
    private ExecutorService listenerWorker;

    public static boolean isConnected() {
        return CONNECTED.get();
    }

    public static void requestSafeRebind(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            ComponentName cn = new ComponentName(ctx.getPackageName(), PulseNotifListener.class.getName());
            NotificationListenerService.requestRebind(cn);
        } catch (RuntimeException e) {
            Log.w(TAG, "requestRebind failed: " + e.getMessage());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        listenerWorker = Executors.newSingleThreadExecutor();
        requestSafeRebind(this);
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        CONNECTED.set(true);
        Log.i(TAG, "Listener connected");
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        CONNECTED.set(false);
        Log.w(TAG, "Listener disconnected — requesting rebind");
        requestSafeRebind(this);
    }

    @Override
    public void onDestroy() {
        CONNECTED.set(false);
        if (listenerWorker != null) {
            listenerWorker.shutdown();
        }
        super.onDestroy();
    }

    private String cap(CharSequence cs) {
        if (cs == null) return "";
        String s = cs.toString().trim();
        return s.length() > MAX_FIELD_CHARS ? s.substring(0, MAX_FIELD_CHARS) : s;
    }

    private String resolveAppName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        if ("com.instagram.android".equals(pkg) || "com.instagram.lite".equals(pkg)) return "Instagram";
        if ("org.telegram.messenger".equals(pkg) || "org.telegram.messenger.web".equals(pkg) || "org.thunderdog.challegram".equals(pkg)) return "Telegram";
        if ("com.whatsapp".equals(pkg)) return "WhatsApp";
        if ("com.whatsapp.w4b".equals(pkg)) return "WhatsApp Business";

        String cached = appLabelCache.get(pkg);
        if (cached != null) return cached;
        String label = pkg;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence lbl = pm.getApplicationLabel(ai);
            if (lbl != null && lbl.length() > 0) label = lbl.toString().trim();
        } catch (Exception ignored) {}
        appLabelCache.put(pkg, label);
        return label;
    }

    private String extractMessagingStyleText(Bundle extras) {
        if (extras == null) return "";
        try {
            Parcelable[] parcels = extras.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (parcels == null || parcels.length == 0) return "";
            StringBuilder sb = new StringBuilder();
            int start = Math.max(0, parcels.length - 5);
            for (int i = start; i < parcels.length; i++) {
                if (!(parcels[i] instanceof Bundle)) continue;
                Bundle mb = (Bundle) parcels[i];
                String msgText = cap(mb.getCharSequence("text"));
                if (msgText.isEmpty()) continue;

                String msgSender = cap(mb.getCharSequence("sender"));
                if (msgSender.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    Object personObj = mb.getParcelable("sender_person");
                    if (personObj instanceof Person) {
                        msgSender = cap(((Person) personObj).getName());
                    }
                }

                if (sb.length() > 0) sb.append(" | ");
                if (!msgSender.isEmpty()) {
                    sb.append(msgSender).append(": ").append(msgText);
                } else {
                    sb.append(msgText);
                }
            }
            return sb.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String buildRichMessage(Bundle extras, Notification notif) {
        String messagingBody = extractMessagingStyleText(extras);
        String title = cap(extras.getCharSequence(Notification.EXTRA_TITLE));
        String titleBig = cap(extras.getCharSequence(Notification.EXTRA_TITLE_BIG));
        String text = cap(extras.getCharSequence(Notification.EXTRA_TEXT));
        String bigText = cap(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        String subText = cap(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
        String summaryText = cap(extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT));
        String infoText = cap(extras.getCharSequence(Notification.EXTRA_INFO_TEXT));
        String tickerText = notif != null ? cap(notif.tickerText) : "";

        StringBuilder linesSb = new StringBuilder();
        CharSequence[] lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null) {
            for (CharSequence line : lines) {
                String cLine = cap(line);
                if (!cLine.isEmpty()) {
                    if (linesSb.length() > 0) linesSb.append(" | ");
                    linesSb.append(cLine);
                }
            }
        }

        String primaryBody = !messagingBody.isEmpty() ? messagingBody
                : (!bigText.isEmpty() ? bigText
                : (linesSb.length() > 0 ? linesSb.toString()
                : (!text.isEmpty() ? text
                : (!tickerText.isEmpty() ? tickerText
                : (!subText.isEmpty() ? subText
                : (!summaryText.isEmpty() ? summaryText : infoText))))));

        String effectiveTitle = !titleBig.isEmpty() ? titleBig : title;
        if (!effectiveTitle.isEmpty() && !primaryBody.isEmpty() && !primaryBody.contains(effectiveTitle)) {
            return effectiveTitle + ": " + primaryBody;
        }
        return !primaryBody.isEmpty() ? primaryBody : effectiveTitle;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        final String pkg = sbn.getPackageName();
        if (pkg == null || pkg.equals(getPackageName())) return;

        final Notification notif = sbn.getNotification();
        if (notif == null) return;

        if ((notif.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
            Bundle checkEx = notif.extras;
            if (checkEx == null || checkEx.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) == null) {
                return;
            }
        }

        final Bundle extras = notif.extras != null ? new Bundle(notif.extras) : new Bundle();
        final long postMs = sbn.getPostTime() > 0L ? sbn.getPostTime() : System.currentTimeMillis();

        listenerWorker.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String title = cap(extras.getCharSequence(Notification.EXTRA_TITLE));
                    String titleBig = cap(extras.getCharSequence(Notification.EXTRA_TITLE_BIG));
                    String text = cap(extras.getCharSequence(Notification.EXTRA_TEXT));
                    String bigText = cap(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
                    String appLabel = resolveAppName(pkg);
                    String sender = !titleBig.isEmpty() ? titleBig : (!title.isEmpty() ? title : appLabel);
                    String fullMessage = buildRichMessage(extras, notif);

                    if (!fullMessage.isEmpty() || !title.isEmpty()) {
                        String finalMsg = !fullMessage.isEmpty() ? fullMessage : ("[Notification: " + appLabel + "]");
                        String dedupKey = pkg + "|" + sender + "|" + finalMsg;
                        long now = System.currentTimeMillis();
                        Long prev = recentNotifDedup.get(dedupKey);
                        if (prev == null || (now - prev) > 3000L) {
                            recentNotifDedup.put(dedupKey, now);
                            if (recentNotifDedup.size() > 120) recentNotifDedup.clear();
                            enqueueGenericNotif(PulseNotifListener.this, pkg, appLabel, sender, finalMsg, postMs);
                        }
                    }

                    if (!"com.whatsapp".equals(pkg) && !"com.whatsapp.w4b".equals(pkg)) return;

                    String combined = (text + " " + bigText + " " + title).toLowerCase(Locale.ROOT);
                    String category = notif.category != null ? notif.category : "";
                    boolean isCallNotif = Notification.CATEGORY_CALL.equals(category)
                            || combined.contains("voice call") || combined.contains("video call")
                            || combined.contains("ongoing call") || combined.contains("incoming call")
                            || combined.contains("calling") || combined.contains("ringing");
                    if (!isCallNotif || title.isEmpty()) return;

                    String contactKey = pkg + "|" + title.toLowerCase(Locale.ROOT);
                    long now = System.currentTimeMillis();
                    if (combined.contains("missed")) {
                        activeCallsByContact.remove(contactKey);
                        enqueueWhatsAppCall(title, "Missed", 0L, now);
                        return;
                    }
                    CallSession existing = activeCallsByContact.get(contactKey);
                    if (existing == null) {
                        CallSession s = new CallSession(title, combined.contains("incoming") ? "Incoming" : "Outgoing", now);
                        if (combined.contains("ongoing")) s.connectedAtMs = now;
                        activeCallsByContact.put(contactKey, s);
                    } else if (combined.contains("ongoing") && existing.connectedAtMs == 0L) {
                        existing.connectedAtMs = now;
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Error capturing notification from " + pkg, e);
                }
            }
        });
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        String pkg = sbn.getPackageName();
        if (!"com.whatsapp".equals(pkg) && !"com.whatsapp.w4b".equals(pkg)) return;

        Notification notif = sbn.getNotification();
        String title = (notif != null && notif.extras != null && notif.extras.getCharSequence(Notification.EXTRA_TITLE) != null)
                ? cap(notif.extras.getCharSequence(Notification.EXTRA_TITLE)) : "";
        if (title.isEmpty()) return;

        String contactKey = pkg + "|" + title.toLowerCase(Locale.ROOT);
        CallSession session = activeCallsByContact.get(contactKey);
        if (session == null) return;

        long now = System.currentTimeMillis();
        if (session.connectedAtMs == 0L && (now - session.startedAtMs) < 2500L) return;
        activeCallsByContact.remove(contactKey);

        long durationSec = 0L;
        if (session.connectedAtMs > 0L) {
            long rawSec = Math.max(0L, (now - session.connectedAtMs) / 1000L);
            durationSec = rawSec >= 10L ? (rawSec + 5L) : rawSec;
        } else if ((now - session.startedAtMs) / 1000L > 8L) {
            durationSec = (now - session.startedAtMs) / 1000L;
        }
        enqueueWhatsAppCall(session.contactName, session.direction, durationSec, session.startedAtMs);
    }

    public static void enqueueGenericNotif(Context ctx, String pkg, String appLabel, String sender, String text, long tsMs) {
        if (ctx == null || text == null || text.trim().isEmpty()) return;
        synchronized (QUEUE_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
                JSONArray arr = new JSONArray(prefs.getString(KEY_ALL_NOTIF_QUEUE, "[]"));
                JSONObject item = new JSONObject();
                item.put("packageName", pkg != null ? pkg : "");
                item.put("app", appLabel != null ? appLabel : "App");
                item.put("sender", sender != null ? sender : "Unknown");
                item.put("text", text.trim());
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                item.put("receivedAt", sdf.format(new Date(tsMs)));
                arr.put(item);

                while (arr.length() > MAX_QUEUED_NOTIFS) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = 1; i < arr.length(); i++) {
                        trimmed.put(arr.get(i));
                    }
                    arr = trimmed;
                }
                prefs.edit().putString(KEY_ALL_NOTIF_QUEUE, arr.toString()).commit();
            } catch (Exception ignored) {}
        }
    }

    public static JSONArray peekQueuedAllNotifs(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            try {
                return new JSONArray(prefs.getString(KEY_ALL_NOTIF_QUEUE, "[]"));
            } catch (Exception e) {
                return new JSONArray();
            }
        }
    }

    public static void clearQueuedAllNotifs(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            prefs.edit().putString(KEY_ALL_NOTIF_QUEUE, "[]").commit();
        }
    }

    private void enqueueWhatsAppCall(String contactName, String direction, long durationSec, long timestampMs) {
        synchronized (QUEUE_LOCK) {
            try {
                SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
                JSONArray arr = new JSONArray(prefs.getString(KEY_WA_QUEUE, "[]"));
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                JSONObject item = new JSONObject();
                item.put("phone", "");
                item.put("contactName", contactName);
                item.put("source", "WhatsApp");
                item.put("direction", direction);
                item.put("durationSec", durationSec);
                item.put("durationMin", Math.round((durationSec / 60.0) * 100.0) / 100.0);
                item.put("loggedAt", sdf.format(new Date(timestampMs)));
                arr.put(item);
                prefs.edit().putString(KEY_WA_QUEUE, arr.toString()).commit();
            } catch (Exception ignored) {}
        }
    }

    public static JSONArray peekQueuedWhatsAppCalls(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            try {
                return new JSONArray(prefs.getString(KEY_WA_QUEUE, "[]"));
            } catch (Exception e) {
                return new JSONArray();
            }
        }
    }

    public static void clearQueuedWhatsAppCalls(SharedPreferences prefs) {
        synchronized (QUEUE_LOCK) {
            prefs.edit().putString(KEY_WA_QUEUE, "[]").commit();
        }
    }
}
