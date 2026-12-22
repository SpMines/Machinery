package com.pulse.tracker;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public class SentMessageStore extends SQLiteOpenHelper {

    private static final String DB_NAME = "pulse_sent_messages.db";
    private static final int DB_VERSION = 1;
    private static final String TABLE_SENT = "sent_messages";
    private static final int MAX_ROWS = 1500;

    private static volatile SentMessageStore instance;
    private static final Object DB_LOCK = new Object();

    public static class SentMessage {
        public final String eventId;
        public final String app;
        public final String recipient;
        public final String text;
        public final String sentAt;
        public final long sentAtMs;
        public final long queuedAt;
        public final int retryCount;
        public final long lastRetryAt;

        public SentMessage(
                String eventId,
                String app,
                String recipient,
                String text,
                String sentAt,
                long sentAtMs,
                long queuedAt,
                int retryCount,
                long lastRetryAt
        ) {
            this.eventId = eventId != null ? eventId : "";
            this.app = app != null ? app : "App";
            this.recipient = recipient != null ? recipient : "Unknown";
            this.text = text != null ? text : "";
            this.sentAt = sentAt != null ? sentAt : formatTs(sentAtMs);
            this.sentAtMs = sentAtMs;
            this.queuedAt = queuedAt;
            this.retryCount = retryCount;
            this.lastRetryAt = lastRetryAt;
        }
    }

    private SentMessageStore(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
        setWriteAheadLoggingEnabled(true);
    }

    public static SentMessageStore getInstance(Context context) {
        if (instance == null) {
            synchronized (SentMessageStore.class) {
                if (instance == null) {
                    instance = new SentMessageStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        try {
            db.enableWriteAheadLogging();
        } catch (Throwable ignored) {}
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
                "CREATE TABLE IF NOT EXISTS " + TABLE_SENT + " (" +
                        "event_id TEXT PRIMARY KEY, " +
                        "app TEXT NOT NULL, " +
                        "recipient TEXT NOT NULL, " +
                        "text TEXT NOT NULL, " +
                        "sent_at TEXT NOT NULL, " +
                        "sent_at_ms INTEGER NOT NULL, " +
                        "queued_at INTEGER NOT NULL, " +
                        "retry_count INTEGER NOT NULL DEFAULT 0, " +
                        "last_retry_at INTEGER NOT NULL DEFAULT 0" +
                        ")"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sent_queued ON " + TABLE_SENT + " (queued_at ASC)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        db.execSQL("DROP TABLE IF EXISTS " + TABLE_SENT);
        onCreate(db);
    }

    public static String formatTs(long ms) {
        long ts = ms > 0 ? ms : System.currentTimeMillis();
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date(ts));
    }

    public String insertMessage(String app, String recipient, String text, long sentAtMs) {
        if (TextUtils.isEmpty(text)) return "";
        String eventId = UUID.randomUUID().toString();
        long ts = sentAtMs > 0 ? sentAtMs : System.currentTimeMillis();
        long now = System.currentTimeMillis();
        String cleanApp = !TextUtils.isEmpty(app) ? app.trim() : "App";
        String cleanRec = !TextUtils.isEmpty(recipient) ? recipient.trim() : "Unknown";
        String cleanTxt = text.trim();

        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = getWritableDatabase();
                ContentValues cv = new ContentValues();
                cv.put("event_id", eventId);
                cv.put("app", cleanApp);
                cv.put("recipient", cleanRec);
                cv.put("text", cleanTxt);
                cv.put("sent_at", formatTs(ts));
                cv.put("sent_at_ms", ts);
                cv.put("queued_at", now);
                cv.put("retry_count", 0);
                cv.put("last_retry_at", 0L);
                db.insertWithOnConflict(TABLE_SENT, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                pruneIfOversizedLocked(db);
            } catch (Throwable ignored) {}
        }
        return eventId;
    }

    public List<SentMessage> getOldest(int limit) {
        List<SentMessage> list = new ArrayList<>();
        int cap = Math.max(1, Math.min(limit, 200));
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getReadableDatabase();
                c = db.query(
                        TABLE_SENT,
                        null,
                        null,
                        null,
                        null,
                        null,
                        "queued_at ASC",
                        String.valueOf(cap)
                );
                if (c != null) {
                    int iId = c.getColumnIndexOrThrow("event_id");
                    int iApp = c.getColumnIndexOrThrow("app");
                    int iRec = c.getColumnIndexOrThrow("recipient");
                    int iTxt = c.getColumnIndexOrThrow("text");
                    int iAt = c.getColumnIndexOrThrow("sent_at");
                    int iAtMs = c.getColumnIndexOrThrow("sent_at_ms");
                    int iQ = c.getColumnIndexOrThrow("queued_at");
                    int iRet = c.getColumnIndexOrThrow("retry_count");
                    int iLast = c.getColumnIndexOrThrow("last_retry_at");
                    while (c.moveToNext()) {
                        list.add(new SentMessage(
                                c.getString(iId),
                                c.getString(iApp),
                                c.getString(iRec),
                                c.getString(iTxt),
                                c.getString(iAt),
                                c.getLong(iAtMs),
                                c.getLong(iQ),
                                c.getInt(iRet),
                                c.getLong(iLast)
                        ));
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return list;
    }

    public int deleteByIds(List<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) return 0;
        int deleted = 0;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = getWritableDatabase();
                db.beginTransaction();
                try {
                    for (String id : eventIds) {
                        if (!TextUtils.isEmpty(id)) {
                            deleted += db.delete(TABLE_SENT, "event_id = ?", new String[]{id});
                        }
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            } catch (Throwable ignored) {}
        }
        return deleted;
    }

    public void incrementRetry(List<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) return;
        long now = System.currentTimeMillis();
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = getWritableDatabase();
                db.beginTransaction();
                try {
                    for (String id : eventIds) {
                        if (!TextUtils.isEmpty(id)) {
                            db.execSQL(
                                    "UPDATE " + TABLE_SENT +
                                            " SET retry_count = retry_count + 1, last_retry_at = ? WHERE event_id = ?",
                                    new Object[]{now, id}
                            );
                        }
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            } catch (Throwable ignored) {}
        }
    }

    public int getCount() {
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getReadableDatabase();
                c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_SENT, null);
                if (c != null && c.moveToFirst()) return c.getInt(0);
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return 0;
    }

    public JSONArray toPayloadJsonArray(List<SentMessage> messages) {
        JSONArray arr = new JSONArray();
        if (messages == null) return arr;
        for (SentMessage m : messages) {
            try {
                JSONObject o = new JSONObject();
                o.put("eventId", m.eventId);
                o.put("app", m.app);
                o.put("recipient", m.recipient);
                o.put("text", m.text);
                o.put("sentAt", m.sentAt);
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    public void migrateLegacySharedPrefs(Context ctx) {
        if (ctx == null) return;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            String raw = prefs.getString(PulseAccessibilityService.KEY_SENT_MSG_QUEUE, "[]");
            if (TextUtils.isEmpty(raw) || "[]".equals(raw)) return;
            JSONArray arr = new JSONArray(raw);
            if (arr.length() == 0) return;

            synchronized (DB_LOCK) {
                SQLiteDatabase db = getWritableDatabase();
                db.beginTransaction();
                try {
                    long now = System.currentTimeMillis();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String txt = o.optString("text", "").trim();
                        if (txt.isEmpty()) continue;
                        String eid = o.optString("eventId", "").trim();
                        if (eid.isEmpty()) eid = UUID.randomUUID().toString();
                        String at = o.optString("sentAt", formatTs(now));
                        ContentValues cv = new ContentValues();
                        cv.put("event_id", eid);
                        cv.put("app", o.optString("app", "App"));
                        cv.put("recipient", o.optString("recipient", "Unknown"));
                        cv.put("text", txt);
                        cv.put("sent_at", at);
                        cv.put("sent_at_ms", now);
                        cv.put("queued_at", now);
                        cv.put("retry_count", 0);
                        cv.put("last_retry_at", 0L);
                        db.insertWithOnConflict(TABLE_SENT, null, cv, SQLiteDatabase.CONFLICT_IGNORE);
                    }
                    pruneIfOversizedLocked(db);
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void removeConfirmedFromSharedPrefs(Context ctx, List<String> confirmedIds) {
        if (ctx == null || confirmedIds == null || confirmedIds.isEmpty()) return;
        try {
            SharedPreferences prefs = ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(prefs.getString(PulseAccessibilityService.KEY_SENT_MSG_QUEUE, "[]"));
            JSONArray remaining = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String eid = o.optString("eventId", "");
                if (eid.isEmpty() || !confirmedIds.contains(eid)) {
                    remaining.put(o);
                }
            }
            prefs.edit().putString(PulseAccessibilityService.KEY_SENT_MSG_QUEUE, remaining.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private void pruneIfOversizedLocked(SQLiteDatabase db) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_SENT, null);
            if (c != null && c.moveToFirst()) {
                int count = c.getInt(0);
                if (count > MAX_ROWS) {
                    int excess = count - MAX_ROWS;
                    db.execSQL(
                            "DELETE FROM " + TABLE_SENT + " WHERE event_id IN (" +
                                    "SELECT event_id FROM " + TABLE_SENT + " ORDER BY queued_at ASC LIMIT " + excess + ")"
                    );
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try { c.close(); } catch (Throwable ignored) {}
            }
        }
    }
}
