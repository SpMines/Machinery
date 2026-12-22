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
import java.util.Set;
import java.util.UUID;

public class SentMessageStore extends SQLiteOpenHelper {

    private static final String DB_NAME = "pulse_sent_messages.db";
    private static final int DB_VERSION = 2;

    private static final String TABLE_SENT = "sent_messages";
    private static final String TABLE_SEEN_BUBBLES = "seen_bubbles";
    private static final String TABLE_MSG_VAULT = "msg_vault";
    private static final String TABLE_DELETED = "deleted_messages";
    private static final String TABLE_SMS_SNAP = "sms_snapshot";

    private static final int MAX_SENT_ROWS = 1500;
    private static final int MAX_DELETED_ROWS = 1500;
    private static final int MAX_VAULT_ROWS = 5000;
    private static final int MAX_SEEN_BUBBLES = 8000;
    private static final long SEVEN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L;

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

    public static class VaultMessage {
        public final long id;
        public final String app;
        public final String direction;
        public final String contact;
        public final String phone;
        public final String text;
        public final String originalTime;
        public final long originalMs;
        public final String notifKey;

        public VaultMessage(
                long id,
                String app,
                String direction,
                String contact,
                String phone,
                String text,
                String originalTime,
                long originalMs,
                String notifKey
        ) {
            this.id = id;
            this.app = app != null ? app : "App";
            this.direction = direction != null ? direction : "IN";
            this.contact = contact != null ? contact : "Unknown";
            this.phone = phone != null ? phone : "";
            this.text = text != null ? text : "";
            this.originalTime = originalTime != null ? originalTime : formatTs(originalMs);
            this.originalMs = originalMs;
            this.notifKey = notifKey != null ? notifKey : "";
        }
    }

    public static class DeletedMessage {
        public final String eventId;
        public final String app;
        public final String direction;
        public final String contact;
        public final String phone;
        public final String originalMessage;
        public final String originalTime;
        public final String deletedAt;
        public final String deletedBy;
        public final String sourceEvent;
        public final long queuedAt;
        public final int retryCount;

        public DeletedMessage(
                String eventId,
                String app,
                String direction,
                String contact,
                String phone,
                String originalMessage,
                String originalTime,
                String deletedAt,
                String deletedBy,
                String sourceEvent,
                long queuedAt,
                int retryCount
        ) {
            this.eventId = eventId != null ? eventId : "";
            this.app = app != null ? app : "App";
            this.direction = direction != null ? direction : "IN";
            this.contact = contact != null ? contact : "Unknown";
            this.phone = phone != null ? phone : "";
            this.originalMessage = originalMessage != null ? originalMessage : "";
            this.originalTime = originalTime != null ? originalTime : "";
            this.deletedAt = deletedAt != null ? deletedAt : "";
            this.deletedBy = deletedBy != null ? deletedBy : "Unknown";
            this.sourceEvent = sourceEvent != null ? sourceEvent : "";
            this.queuedAt = queuedAt;
            this.retryCount = retryCount;
        }
    }

    public static class SmsSnapshot {
        public final String smsId;
        public final String direction;
        public final String contact;
        public final String phone;
        public final String body;
        public final String originalTime;
        public final long originalMs;

        public SmsSnapshot(
                String smsId,
                String direction,
                String contact,
                String phone,
                String body,
                String originalTime,
                long originalMs
        ) {
            this.smsId = smsId != null ? smsId : "";
            this.direction = direction != null ? direction : "IN";
            this.contact = contact != null ? contact : "Unknown";
            this.phone = phone != null ? phone : "";
            this.body = body != null ? body : "";
            this.originalTime = originalTime != null ? originalTime : formatTs(originalMs);
            this.originalMs = originalMs;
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
        createTablesIfNeeded(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Non-destructive upgrade: preserve unsent outgoing messages while adding v2 tables
        createTablesIfNeeded(db);
    }

    private void createTablesIfNeeded(SQLiteDatabase db) {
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

        db.execSQL(
                "CREATE TABLE IF NOT EXISTS " + TABLE_SEEN_BUBBLES + " (" +
                        "bubble_key TEXT PRIMARY KEY, " +
                        "app TEXT NOT NULL, " +
                        "partner TEXT NOT NULL, " +
                        "direction TEXT NOT NULL, " +
                        "first_seen_ms INTEGER NOT NULL" +
                        ")"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_seen_ts ON " + TABLE_SEEN_BUBBLES + " (first_seen_ms ASC)");

        db.execSQL(
                "CREATE TABLE IF NOT EXISTS " + TABLE_MSG_VAULT + " (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "app TEXT NOT NULL, " +
                        "direction TEXT NOT NULL, " +
                        "contact TEXT NOT NULL, " +
                        "phone TEXT NOT NULL DEFAULT '', " +
                        "text TEXT NOT NULL, " +
                        "original_time TEXT NOT NULL, " +
                        "original_ms INTEGER NOT NULL, " +
                        "notif_key TEXT NOT NULL DEFAULT '', " +
                        "is_deleted INTEGER NOT NULL DEFAULT 0" +
                        ")"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vault_lookup ON " + TABLE_MSG_VAULT + " (app, contact, is_deleted, original_ms DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vault_nkey ON " + TABLE_MSG_VAULT + " (notif_key, original_ms DESC)");

        db.execSQL(
                "CREATE TABLE IF NOT EXISTS " + TABLE_DELETED + " (" +
                        "event_id TEXT PRIMARY KEY, " +
                        "dedup_sig TEXT NOT NULL, " +
                        "app TEXT NOT NULL, " +
                        "direction TEXT NOT NULL, " +
                        "contact TEXT NOT NULL, " +
                        "phone TEXT NOT NULL DEFAULT '', " +
                        "original_message TEXT NOT NULL, " +
                        "original_time TEXT NOT NULL, " +
                        "deleted_at TEXT NOT NULL, " +
                        "deleted_by TEXT NOT NULL, " +
                        "source_event TEXT NOT NULL, " +
                        "queued_at INTEGER NOT NULL, " +
                        "retry_count INTEGER NOT NULL DEFAULT 0" +
                        ")"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_del_queued ON " + TABLE_DELETED + " (queued_at ASC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_del_dedup ON " + TABLE_DELETED + " (dedup_sig)");

        db.execSQL(
                "CREATE TABLE IF NOT EXISTS " + TABLE_SMS_SNAP + " (" +
                        "sms_id TEXT PRIMARY KEY, " +
                        "direction TEXT NOT NULL, " +
                        "contact TEXT NOT NULL, " +
                        "phone TEXT NOT NULL DEFAULT '', " +
                        "body TEXT NOT NULL, " +
                        "original_time TEXT NOT NULL, " +
                        "original_ms INTEGER NOT NULL" +
                        ")"
        );
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sms_ms ON " + TABLE_SMS_SNAP + " (original_ms DESC)");
    }

    public static String formatTs(long ms) {
        long ts = ms > 0 ? ms : System.currentTimeMillis();
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date(ts));
    }

    private static String normAppKey(String app) {
        if (app == null) return "app";
        String a = app.replaceAll("(?i)\\s*\\((dm|inbox|quick reply|clone|in|out)\\)\\s*", " ")
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
        if (a.contains("wa business") || a.contains("whatsapp business") || a.contains("w4b")) return "wa business";
        if (a.contains("whatsapp")) return "whatsapp";
        if (a.contains("instagram")) return "instagram";
        if (a.contains("telegram")) return "telegram";
        if (a.contains("sms")) return "sms";
        return a.isEmpty() ? "app" : a;
    }

    private static String normKeyPart(String s) {
        if (s == null) return "";
        return s.replace('\u202F', ' ')
                .replace('\u00A0', ' ')
                .replace('\u2009', ' ')
                .replace("\u200B", "")
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    private static String buildBubbleKey(String app, String partner, String direction, String text) {
        String p = normKeyPart(partner);
        // Ignore unstable "unknown" partner in hash so a message captured as Unknown isn't re-logged when partner resolves later
        String safePartner = ("unknown".equals(p) || p.isEmpty()) ? "*" : p;
        return normAppKey(app) + "|" + normKeyPart(direction) + "|" + safePartner + "|" + normKeyPart(text);
    }

    /* ========================================================================
     * 1. PERSISTENT SEEN-BUBBLE CACHE (Prevents old scrolled chats re-logging)
     * ====================================================================== */
    public boolean hasSeenBubble(String app, String partner, String direction, String text) {
        if (TextUtils.isEmpty(text)) return true;
        String exactKey = buildBubbleKey(app, partner, direction, text);
        String wildcardKey = normAppKey(app) + "|" + normKeyPart(direction) + "|*|" + normKeyPart(text);
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getReadableDatabase();
                c = db.rawQuery(
                        "SELECT 1 FROM " + TABLE_SEEN_BUBBLES + " WHERE bubble_key = ? OR bubble_key = ? LIMIT 1",
                        new String[]{exactKey, wildcardKey}
                );
                return c != null && c.moveToFirst();
            } catch (Throwable ignored) {
                return false;
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    public void markBubbleSeen(String app, String partner, String direction, String text, long tsMs) {
        if (TextUtils.isEmpty(text)) return;
        long ts = tsMs > 0 ? tsMs : System.currentTimeMillis();
        String exactKey = buildBubbleKey(app, partner, direction, text);
        String wildcardKey = normAppKey(app) + "|" + normKeyPart(direction) + "|*|" + normKeyPart(text);

        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = getWritableDatabase();
                ContentValues cv1 = new ContentValues();
                cv1.put("bubble_key", exactKey);
                cv1.put("app", normAppKey(app));
                cv1.put("partner", normKeyPart(partner));
                cv1.put("direction", normKeyPart(direction));
                cv1.put("first_seen_ms", ts);
                db.insertWithOnConflict(TABLE_SEEN_BUBBLES, null, cv1, SQLiteDatabase.CONFLICT_IGNORE);

                if (!wildcardKey.equals(exactKey)) {
                    ContentValues cv2 = new ContentValues();
                    cv2.put("bubble_key", wildcardKey);
                    cv2.put("app", normAppKey(app));
                    cv2.put("partner", "*");
                    cv2.put("direction", normKeyPart(direction));
                    cv2.put("first_seen_ms", ts);
                    db.insertWithOnConflict(TABLE_SEEN_BUBBLES, null, cv2, SQLiteDatabase.CONFLICT_IGNORE);
                }
                pruneSeenBubblesLocked(db);
            } catch (Throwable ignored) {}
        }
    }

    private void pruneSeenBubblesLocked(SQLiteDatabase db) {
        Cursor c = null;
        try {
            long cutoff = System.currentTimeMillis() - SEVEN_DAYS_MS;
            db.delete(TABLE_SEEN_BUBBLES, "first_seen_ms < ?", new String[]{String.valueOf(cutoff)});
            c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_SEEN_BUBBLES, null);
            if (c != null && c.moveToFirst()) {
                int cnt = c.getInt(0);
                if (cnt > MAX_SEEN_BUBBLES) {
                    int excess = cnt - MAX_SEEN_BUBBLES;
                    db.execSQL(
                            "DELETE FROM " + TABLE_SEEN_BUBBLES + " WHERE bubble_key IN (" +
                                    "SELECT bubble_key FROM " + TABLE_SEEN_BUBBLES + " ORDER BY first_seen_ms ASC LIMIT " + excess + ")"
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

    /* ========================================================================
     * 2. MESSAGE VAULT (Stores every IN/OUT message for Deleted Msg recovery)
     * ====================================================================== */
    public void recordVaultMessage(
            String app,
            String direction,
            String contact,
            String phone,
            String text,
            long originalMs,
            String notifKey
    ) {
        if (TextUtils.isEmpty(text)) return;
        String cleanApp = !TextUtils.isEmpty(app) ? app.trim() : "App";
        String cleanDir = !TextUtils.isEmpty(direction) ? direction.trim().toUpperCase(Locale.ROOT) : "IN";
        String cleanContact = !TextUtils.isEmpty(contact) ? contact.trim() : "Unknown";
        String cleanPhone = phone != null ? phone.trim() : "";
        String cleanText = text.trim();
        long ts = originalMs > 0 ? originalMs : System.currentTimeMillis();
        String nKey = notifKey != null ? notifKey : "";

        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getWritableDatabase();
                // Avoid duplicate consecutive vault rows within 60s
                c = db.rawQuery(
                        "SELECT id FROM " + TABLE_MSG_VAULT +
                                " WHERE lower(app) = ? AND direction = ? AND lower(contact) = ? AND text = ? AND abs(original_ms - ?) < 60000 LIMIT 1",
                        new String[]{cleanApp.toLowerCase(Locale.ROOT), cleanDir, cleanContact.toLowerCase(Locale.ROOT), cleanText, String.valueOf(ts)}
                );
                if (c != null && c.moveToFirst()) return;

                ContentValues cv = new ContentValues();
                cv.put("app", cleanApp);
                cv.put("direction", cleanDir);
                cv.put("contact", cleanContact);
                cv.put("phone", cleanPhone);
                cv.put("text", cleanText);
                cv.put("original_time", formatTs(ts));
                cv.put("original_ms", ts);
                cv.put("notif_key", nKey);
                cv.put("is_deleted", 0);
                db.insert(TABLE_MSG_VAULT, null, cv);
                pruneVaultLocked(db);
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    public VaultMessage findLatestActiveForContact(String app, String contact, String notifKey) {
        String appNorm = normAppKey(app);
        String cNorm = normKeyPart(contact);
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getReadableDatabase();
                // 1. Exact notif_key match first
                if (!TextUtils.isEmpty(notifKey)) {
                    c = db.rawQuery(
                            "SELECT id, app, direction, contact, phone, text, original_time, original_ms, notif_key FROM " + TABLE_MSG_VAULT +
                                    " WHERE notif_key = ? AND is_deleted = 0 ORDER BY original_ms DESC LIMIT 1",
                            new String[]{notifKey}
                    );
                    if (c != null && c.moveToFirst()) {
                        return cursorToVault(c);
                    }
                    if (c != null) { c.close(); c = null; }
                }

                // 2. Contact + app match (supports "Group · Sender" partial match)
                if (!TextUtils.isEmpty(cNorm) && !"unknown".equals(cNorm)) {
                    c = db.rawQuery(
                            "SELECT id, app, direction, contact, phone, text, original_time, original_ms, notif_key FROM " + TABLE_MSG_VAULT +
                                    " WHERE lower(app) LIKE ? AND (lower(contact) = ? OR lower(contact) LIKE ?) AND is_deleted = 0 ORDER BY original_ms DESC LIMIT 1",
                            new String[]{"%" + appNorm + "%", cNorm, "%" + cNorm + "%"}
                    );
                    if (c != null && c.moveToFirst()) {
                        return cursorToVault(c);
                    }
                    if (c != null) { c.close(); c = null; }
                }

                // 3. Recent fallback within same app in last 30 mins
                long recentCutoff = System.currentTimeMillis() - (30L * 60L * 1000L);
                c = db.rawQuery(
                        "SELECT id, app, direction, contact, phone, text, original_time, original_ms, notif_key FROM " + TABLE_MSG_VAULT +
                                " WHERE lower(app) LIKE ? AND is_deleted = 0 AND original_ms >= ? ORDER BY original_ms DESC LIMIT 1",
                        new String[]{"%" + appNorm + "%", String.valueOf(recentCutoff)}
                );
                if (c != null && c.moveToFirst()) {
                    return cursorToVault(c);
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    public List<VaultMessage> findRecentActiveForChat(String app, String contact, int limit) {
        List<VaultMessage> list = new ArrayList<>();
        String appNorm = normAppKey(app);
        String cNorm = normKeyPart(contact);
        if (TextUtils.isEmpty(cNorm) || "unknown".equals(cNorm)) return list;
        int cap = Math.max(1, Math.min(limit, 50));

        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getReadableDatabase();
                c = db.rawQuery(
                        "SELECT id, app, direction, contact, phone, text, original_time, original_ms, notif_key FROM " + TABLE_MSG_VAULT +
                                " WHERE lower(app) LIKE ? AND (lower(contact) = ? OR lower(contact) LIKE ?) AND is_deleted = 0 ORDER BY original_ms DESC LIMIT " + cap,
                        new String[]{"%" + appNorm + "%", cNorm, "%" + cNorm + "%"}
                );
                if (c != null) {
                    while (c.moveToNext()) {
                        list.add(cursorToVault(c));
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

    public VaultMessage findActiveByText(String app, String contact, String text) {
        if (TextUtils.isEmpty(text)) return null;
        String appNorm = normAppKey(app);
        String cNorm = normKeyPart(contact);
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getReadableDatabase();
                if (!TextUtils.isEmpty(cNorm) && !"unknown".equals(cNorm)) {
                    c = db.rawQuery(
                            "SELECT id, app, direction, contact, phone, text, original_time, original_ms, notif_key FROM " + TABLE_MSG_VAULT +
                                    " WHERE lower(app) LIKE ? AND (lower(contact) = ? OR lower(contact) LIKE ?) AND text = ? AND is_deleted = 0 ORDER BY original_ms DESC LIMIT 1",
                            new String[]{"%" + appNorm + "%", cNorm, "%" + cNorm + "%", text.trim()}
                    );
                } else {
                    c = db.rawQuery(
                            "SELECT id, app, direction, contact, phone, text, original_time, original_ms, notif_key FROM " + TABLE_MSG_VAULT +
                                    " WHERE lower(app) LIKE ? AND text = ? AND is_deleted = 0 ORDER BY original_ms DESC LIMIT 1",
                            new String[]{"%" + appNorm + "%", text.trim()}
                    );
                }
                if (c != null && c.moveToFirst()) return cursorToVault(c);
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    public void markVaultDeleted(long vaultId) {
        if (vaultId <= 0) return;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = getWritableDatabase();
                ContentValues cv = new ContentValues();
                cv.put("is_deleted", 1);
                db.update(TABLE_MSG_VAULT, cv, "id = ?", new String[]{String.valueOf(vaultId)});
            } catch (Throwable ignored) {}
        }
    }

    private VaultMessage cursorToVault(Cursor c) {
        return new VaultMessage(
                c.getLong(0),
                c.getString(1),
                c.getString(2),
                c.getString(3),
                c.getString(4),
                c.getString(5),
                c.getString(6),
                c.getLong(7),
                c.getString(8)
        );
    }

    private void pruneVaultLocked(SQLiteDatabase db) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_MSG_VAULT, null);
            if (c != null && c.moveToFirst()) {
                int cnt = c.getInt(0);
                if (cnt > MAX_VAULT_ROWS) {
                    int excess = cnt - MAX_VAULT_ROWS;
                    db.execSQL(
                            "DELETE FROM " + TABLE_MSG_VAULT + " WHERE id IN (" +
                                    "SELECT id FROM " + TABLE_MSG_VAULT + " ORDER BY original_ms ASC LIMIT " + excess + ")"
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

    /* ========================================================================
     * 3. DELETED MESSAGES DURABLE QUEUE (For Deleted_Messages sheet + tab)
     * ====================================================================== */
    public String insertDeletedMessage(
            String app,
            String direction,
            String contact,
            String phone,
            String originalMessage,
            String originalTime,
            long deletedAtMs,
            String deletedBy,
            String sourceEvent
    ) {
        if (TextUtils.isEmpty(originalMessage)) return "";
        String cleanApp = !TextUtils.isEmpty(app) ? app.trim() : "App";
        String cleanDir = !TextUtils.isEmpty(direction) ? direction.trim().toUpperCase(Locale.ROOT) : "IN";
        String cleanContact = !TextUtils.isEmpty(contact) ? contact.trim() : "Unknown";
        String cleanPhone = phone != null ? phone.trim() : "";
        String cleanOrigMsg = originalMessage.trim();
        long delMs = deletedAtMs > 0 ? deletedAtMs : System.currentTimeMillis();
        String cleanOrigTime = !TextUtils.isEmpty(originalTime) ? originalTime.trim() : formatTs(delMs);
        String cleanDelAt = formatTs(delMs);
        String cleanDelBy = !TextUtils.isEmpty(deletedBy) ? deletedBy.trim() : "Unknown";
        String cleanSrc = !TextUtils.isEmpty(sourceEvent) ? sourceEvent.trim() : "Deleted";

        String dedupSig = normAppKey(cleanApp) + "|" + normKeyPart(cleanContact) + "|" + normKeyPart(cleanOrigMsg) + "|" + cleanOrigTime.substring(0, Math.min(16, cleanOrigTime.length()));
        String eventId = UUID.randomUUID().toString();

        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getWritableDatabase();
                c = db.rawQuery(
                        "SELECT event_id FROM " + TABLE_DELETED + " WHERE dedup_sig = ? LIMIT 1",
                        new String[]{dedupSig}
                );
                if (c != null && c.moveToFirst()) {
                    return c.getString(0);
                }

                ContentValues cv = new ContentValues();
                cv.put("event_id", eventId);
                cv.put("dedup_sig", dedupSig);
                cv.put("app", cleanApp);
                cv.put("direction", cleanDir);
                cv.put("contact", cleanContact);
                cv.put("phone", cleanPhone);
                cv.put("original_message", cleanOrigMsg);
                cv.put("original_time", cleanOrigTime);
                cv.put("deleted_at", cleanDelAt);
                cv.put("deleted_by", cleanDelBy);
                cv.put("source_event", cleanSrc);
                cv.put("queued_at", System.currentTimeMillis());
                cv.put("retry_count", 0);
                db.insertWithOnConflict(TABLE_DELETED, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
                pruneDeletedLocked(db);
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return eventId;
    }

    public List<DeletedMessage> getOldestDeleted(int limit) {
        List<DeletedMessage> list = new ArrayList<>();
        int cap = Math.max(1, Math.min(limit, 120));
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getReadableDatabase();
                c = db.query(
                        TABLE_DELETED,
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
                    int iDir = c.getColumnIndexOrThrow("direction");
                    int iCon = c.getColumnIndexOrThrow("contact");
                    int iPh = c.getColumnIndexOrThrow("phone");
                    int iMsg = c.getColumnIndexOrThrow("original_message");
                    int iOt = c.getColumnIndexOrThrow("original_time");
                    int iDa = c.getColumnIndexOrThrow("deleted_at");
                    int iDb = c.getColumnIndexOrThrow("deleted_by");
                    int iSe = c.getColumnIndexOrThrow("source_event");
                    int iQ = c.getColumnIndexOrThrow("queued_at");
                    int iRet = c.getColumnIndexOrThrow("retry_count");
                    while (c.moveToNext()) {
                        list.add(new DeletedMessage(
                                c.getString(iId),
                                c.getString(iApp),
                                c.getString(iDir),
                                c.getString(iCon),
                                c.getString(iPh),
                                c.getString(iMsg),
                                c.getString(iOt),
                                c.getString(iDa),
                                c.getString(iDb),
                                c.getString(iSe),
                                c.getLong(iQ),
                                c.getInt(iRet)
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

    public int deleteConfirmedDeletedByIds(List<String> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) return 0;
        int deleted = 0;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = getWritableDatabase();
                db.beginTransaction();
                try {
                    for (String id : eventIds) {
                        if (!TextUtils.isEmpty(id)) {
                            deleted += db.delete(TABLE_DELETED, "event_id = ?", new String[]{id});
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

    public int getDeletedCount() {
        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getReadableDatabase();
                c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_DELETED, null);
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

    public JSONArray deletedToPayloadJsonArray(List<DeletedMessage> messages) {
        JSONArray arr = new JSONArray();
        if (messages == null) return arr;
        for (DeletedMessage m : messages) {
            try {
                JSONObject o = new JSONObject();
                o.put("eventId", m.eventId);
                o.put("app", m.app);
                o.put("direction", m.direction);
                o.put("contact", m.contact);
                o.put("phone", m.phone);
                o.put("originalMessage", m.originalMessage);
                o.put("originalTime", m.originalTime);
                o.put("deletedAt", m.deletedAt);
                o.put("deletedBy", m.deletedBy);
                o.put("sourceEvent", m.sourceEvent);
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    private void pruneDeletedLocked(SQLiteDatabase db) {
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_DELETED, null);
            if (c != null && c.moveToFirst()) {
                int count = c.getInt(0);
                if (count > MAX_DELETED_ROWS) {
                    int excess = count - MAX_DELETED_ROWS;
                    db.execSQL(
                            "DELETE FROM " + TABLE_DELETED + " WHERE event_id IN (" +
                                    "SELECT event_id FROM " + TABLE_DELETED + " ORDER BY queued_at ASC LIMIT " + excess + ")"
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

    /* ========================================================================
     * 4. SMS SNAPSHOT DIFF (Detects deleted Inbox & Sent SMS automatically)
     * ====================================================================== */
    public void upsertSmsSnapshot(
            String smsId,
            String direction,
            String contact,
            String phone,
            String body,
            long originalMs
    ) {
        if (TextUtils.isEmpty(smsId) || TextUtils.isEmpty(body)) return;
        synchronized (DB_LOCK) {
            try {
                SQLiteDatabase db = getWritableDatabase();
                ContentValues cv = new ContentValues();
                cv.put("sms_id", smsId);
                cv.put("direction", !TextUtils.isEmpty(direction) ? direction : "IN");
                cv.put("contact", !TextUtils.isEmpty(contact) ? contact : "Unknown");
                cv.put("phone", phone != null ? phone : "");
                cv.put("body", body.trim());
                cv.put("original_time", formatTs(originalMs));
                cv.put("original_ms", originalMs);
                db.insertWithOnConflict(TABLE_SMS_SNAP, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            } catch (Throwable ignored) {}
        }
    }

    public List<SmsSnapshot> findAndRemoveMissingSms(Set<String> presentSmsIds, long minDateMs) {
        List<SmsSnapshot> missing = new ArrayList<>();
        if (presentSmsIds == null) return missing;

        synchronized (DB_LOCK) {
            Cursor c = null;
            try {
                SQLiteDatabase db = getWritableDatabase();
                // Prune snapshots older than window first so old expiry doesn't trigger false deletes
                db.delete(TABLE_SMS_SNAP, "original_ms < ?", new String[]{String.valueOf(minDateMs)});

                c = db.rawQuery(
                        "SELECT sms_id, direction, contact, phone, body, original_time, original_ms FROM " + TABLE_SMS_SNAP,
                        null
                );
                List<String> idsToDrop = new ArrayList<>();
                if (c != null) {
                    while (c.moveToNext()) {
                        String sid = c.getString(0);
                        if (!presentSmsIds.contains(sid)) {
                            missing.add(new SmsSnapshot(
                                    sid,
                                    c.getString(1),
                                    c.getString(2),
                                    c.getString(3),
                                    c.getString(4),
                                    c.getString(5),
                                    c.getLong(6)
                            ));
                            idsToDrop.add(sid);
                        }
                    }
                }
                if (!idsToDrop.isEmpty()) {
                    db.beginTransaction();
                    try {
                        for (String sid : idsToDrop) {
                            db.delete(TABLE_SMS_SNAP, "sms_id = ?", new String[]{sid});
                        }
                        db.setTransactionSuccessful();
                    } finally {
                        db.endTransaction();
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try { c.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return missing;
    }

    /* ========================================================================
     * 5. OUTGOING SENT MESSAGES QUEUE (100% Backward-Compatible)
     * ====================================================================== */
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

        // Also record in Vault & Seen-Bubble cache so re-opening chat won't re-log & deletion recovers original text
        markBubbleSeen(cleanApp, cleanRec, "OUT", cleanTxt, ts);
        recordVaultMessage(cleanApp, "OUT", cleanRec, "", cleanTxt, ts, "");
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
                if (count > MAX_SENT_ROWS) {
                    int excess = count - MAX_SENT_ROWS;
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
