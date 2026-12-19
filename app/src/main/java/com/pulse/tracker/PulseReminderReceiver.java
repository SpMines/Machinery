package com.pulse.tracker;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;

public class PulseReminderReceiver extends BroadcastReceiver {

    public static final String ACTION_TRIGGER_ALARM = "com.pulse.tracker.ACTION_TRIGGER_ALARM";
    public static final String ACTION_STOP_ALARM = "com.pulse.tracker.ACTION_STOP_ALARM";
    public static final String EXTRA_ALARM_ID = "alarm_id";
    public static final String EXTRA_ALARM_TITLE = "alarm_title";
    public static final String EXTRA_ALARM_TIME = "alarm_time";
    public static final String EXTRA_ALARM_REPEAT = "alarm_repeat";

    private static final String ALARM_CHANNEL_ID = "pulse_alarm_ring_v2";
    private static final int ALARM_NOTIF_ID = 4042;
    private static final String KEY_SAVED_ALARMS = "saved_native_alarms";

    private static final Object RING_LOCK = new Object();
    private static MediaPlayer activePlayer = null;
    private static boolean isRinging = false;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();

        if (ACTION_STOP_ALARM.equals(action)) {
            stopRinging(context);
            return;
        }

        if (ACTION_TRIGGER_ALARM.equals(action)) {
            String id = intent.getStringExtra(EXTRA_ALARM_ID);
            String title = intent.getStringExtra(EXTRA_ALARM_TITLE);
            String timeStr = intent.getStringExtra(EXTRA_ALARM_TIME);
            String repeat = intent.getStringExtra(EXTRA_ALARM_REPEAT);

            if (title == null || title.trim().isEmpty()) title = "Pulse Reminder";
            if (timeStr == null) timeStr = "";

            startRinging(context, id, title, timeStr);

            if ("Daily".equalsIgnoreCase(repeat) && id != null && !id.isEmpty() && timeStr.contains(":")) {
                scheduleAlarm(context, id, title, timeStr, "Daily");
            } else if (id != null && !id.isEmpty()) {
                removeSavedAlarm(context, id);
            }
        }
    }

    public static void startRinging(Context context, String id, String title, String timeStr) {
        synchronized (RING_LOCK) {
            stopRingingInternal(context);
            isRinging = true;

            try {
                Uri alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                if (alarmUri == null) alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                if (alarmUri == null) alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);

                if (alarmUri != null) {
                    MediaPlayer mp = new MediaPlayer();
                    mp.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build());
                    mp.setDataSource(context.getApplicationContext(), alarmUri);
                    mp.setLooping(true);
                    mp.prepare();
                    mp.start();
                    activePlayer = mp;
                }
            } catch (Exception ignored) {}

            try {
                Vibrator vib = getVibrator(context);
                if (vib != null && vib.hasVibrator()) {
                    long[] pattern = new long[]{0, 600, 350, 600, 350};
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vib.vibrate(VibrationEffect.createWaveform(pattern, 0));
                    } else {
                        vib.vibrate(pattern, 0);
                    }
                }
            } catch (Exception ignored) {}

            showAlarmNotification(context, title, timeStr);
        }
    }

    public static void stopRinging(Context context) {
        synchronized (RING_LOCK) {
            stopRingingInternal(context);
        }
    }

    private static void stopRingingInternal(Context context) {
        isRinging = false;
        if (activePlayer != null) {
            try {
                if (activePlayer.isPlaying()) activePlayer.stop();
            } catch (Exception ignored) {}
            try {
                activePlayer.release();
            } catch (Exception ignored) {}
            activePlayer = null;
        }
        if (context != null) {
            try {
                Vibrator vib = getVibrator(context);
                if (vib != null) vib.cancel();
            } catch (Exception ignored) {}
            try {
                NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(ALARM_NOTIF_ID);
            } catch (Exception ignored) {}
        }
    }

    private static Vibrator getVibrator(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager vm = (VibratorManager) context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            return vm != null ? vm.getDefaultVibrator() : null;
        } else {
            return (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        }
    }

    private static void showAlarmNotification(Context context, String title, String timeStr) {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        ALARM_CHANNEL_ID,
                        "Pulse Alarms",
                        NotificationManager.IMPORTANCE_HIGH
                );
                ch.setDescription("Ringing reminder alarms");
                ch.enableVibration(true);
                ch.setVibrationPattern(new long[]{0, 600, 350, 600});
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }

            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);

            Intent openIntent = new Intent(context, MainActivity.class);
            openIntent.putExtra("alarm_ringing", true);
            openIntent.putExtra(EXTRA_ALARM_TITLE, title);
            openIntent.putExtra(EXTRA_ALARM_TIME, timeStr);
            PendingIntent openPi = PendingIntent.getActivity(context, 41, openIntent, piFlags);

            Intent stopIntent = new Intent(context, PulseReminderReceiver.class);
            stopIntent.setAction(ACTION_STOP_ALARM);
            PendingIntent stopPi = PendingIntent.getBroadcast(context, 42, stopIntent, piFlags);

            String displayTitle = timeStr.isEmpty() ? ("Alarm: " + title) : ("Alarm (" + timeStr + ")");
            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, ALARM_CHANNEL_ID)
                    .setContentTitle(displayTitle)
                    .setContentText(title)
                    .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setAutoCancel(false)
                    .setContentIntent(openPi)
                    .setFullScreenIntent(openPi, true)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Alarm", stopPi);

            nm.notify(ALARM_NOTIF_ID, builder.build());
        } catch (Exception ignored) {}
    }

    public static void scheduleAlarm(Context context, String id, String title, String timeHHmm, String repeatType) {
        if (context == null || id == null || timeHHmm == null || !timeHHmm.contains(":")) return;
        try {
            String[] parts = timeHHmm.trim().split(":");
            int hour = Integer.parseInt(parts[0]);
            int minute = Integer.parseInt(parts[1]);

            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, hour);
            cal.set(Calendar.MINUTE, minute);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);

            if (cal.getTimeInMillis() <= System.currentTimeMillis() + 1500L) {
                cal.add(Calendar.DAY_OF_YEAR, 1);
            }

            long triggerMs = cal.getTimeInMillis();
            saveAlarmRecord(context, id, title, timeHHmm, repeatType);

            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;

            int reqCode = Math.abs(id.hashCode());
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);

            Intent fireIntent = new Intent(context, PulseReminderReceiver.class);
            fireIntent.setAction(ACTION_TRIGGER_ALARM);
            fireIntent.putExtra(EXTRA_ALARM_ID, id);
            fireIntent.putExtra(EXTRA_ALARM_TITLE, title);
            fireIntent.putExtra(EXTRA_ALARM_TIME, timeHHmm);
            fireIntent.putExtra(EXTRA_ALARM_REPEAT, repeatType != null ? repeatType : "Once");
            PendingIntent firePi = PendingIntent.getBroadcast(context, reqCode, fireIntent, piFlags);

            Intent showIntent = new Intent(context, MainActivity.class);
            PendingIntent showPi = PendingIntent.getActivity(context, reqCode + 1, showIntent, piFlags);

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, firePi);
                } else {
                    AlarmManager.AlarmClockInfo info = new AlarmManager.AlarmClockInfo(triggerMs, showPi);
                    am.setAlarmClock(info, firePi);
                }
            } catch (SecurityException se) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, firePi);
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, triggerMs, firePi);
                }
            }
        } catch (Exception ignored) {}
    }

    public static void cancelAlarm(Context context, String id) {
        if (context == null || id == null) return;
        try {
            removeSavedAlarm(context, id);
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            int reqCode = Math.abs(id.hashCode());
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            Intent fireIntent = new Intent(context, PulseReminderReceiver.class);
            fireIntent.setAction(ACTION_TRIGGER_ALARM);
            PendingIntent firePi = PendingIntent.getBroadcast(context, reqCode, fireIntent, piFlags);
            am.cancel(firePi);
        } catch (Exception ignored) {}
    }

    private static void saveAlarmRecord(Context context, String id, String title, String timeHHmm, String repeatType) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(prefs.getString(KEY_SAVED_ALARMS, "[]"));
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !id.equals(o.optString("id"))) {
                    next.put(o);
                }
            }
            JSONObject item = new JSONObject();
            item.put("id", id);
            item.put("title", title != null ? title : "Reminder");
            item.put("time", timeHHmm);
            item.put("repeat", repeatType != null ? repeatType : "Once");
            next.put(item);
            prefs.edit().putString(KEY_SAVED_ALARMS, next.toString()).apply();
        } catch (Exception ignored) {}
    }

    private static void removeSavedAlarm(Context context, String id) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(prefs.getString(KEY_SAVED_ALARMS, "[]"));
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !id.equals(o.optString("id"))) {
                    next.put(o);
                }
            }
            prefs.edit().putString(KEY_SAVED_ALARMS, next.toString()).apply();
        } catch (Exception ignored) {}
    }

    public static void restoreAllAlarms(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(prefs.getString(KEY_SAVED_ALARMS, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) {
                    scheduleAlarm(
                            context,
                            o.optString("id"),
                            o.optString("title"),
                            o.optString("time"),
                            o.optString("repeat", "Once")
                    );
                }
            }
        } catch (Exception ignored) {}
    }
}
