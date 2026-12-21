package com.pulse.tracker;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PulseAccessibilityService extends AccessibilityService {

    public static final String KEY_SENT_MSG_QUEUE = "sent_msg_queue";
    public static final String KEY_ACTIVITY_QUEUE = "activity_timeline_queue";

    private static final Object SENT_LOCK = new Object();
    private static final Object ACT_LOCK = new Object();
    private static final int MAX_QUEUE_SIZE = 300;
    private static final int MAX_DEDUP_CACHE = 250;
    private static final int MAX_SCAN_NODES = 160;
    private static final long SCREEN_SCAN_DEBOUNCE_MS = 700L;
    private static final long ACTIVITY_COOLDOWN_MS = 3_000L;
    private static final long INBOX_MARKER_COOLDOWN_MS = 45_000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();
    private final LinkedHashSet<String> recentDedup = new LinkedHashSet<>();

    private volatile String activePackage = "";
    private volatile String activeChatPartner = "Unknown";
    private volatile String lastDraftText = "";
    private volatile long lastDraftTs = 0L;
    private volatile String lastActivitySig = "";
    private volatile long lastActivityTs = 0L;
    private volatile long lastUnreadableMarkerTs = 0L;
    private volatile String lastInboxMarkerSig = "";
    private volatile long lastInboxMarkerTs = 0L;

    public static boolean isAccessibilityEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            int enabled = Settings.Secure.getInt(
                    ctx.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0
            );
            if (enabled != 1) return false;

            String settingValue = Settings.Secure.getString(
                    ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            );
            if (TextUtils.isEmpty(settingValue)) return false;

            ComponentName expected = new ComponentName(ctx, PulseAccessibilityService.class);
            String flatFull = expected.flattenToString();
            String flatShort = expected.flattenToShortString();

            TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
            splitter.setString(settingValue);
            while (splitter.hasNext()) {
                String component = splitter.next();
                if (component.equalsIgnoreCase(flatFull) || component.equalsIgnoreCase(flatShort)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static class NodeSnap {
        final String text;
        final String cls;
        final int left;
        final int right;
        final int top;
        final int bottom;

        NodeSnap(String text, String cls, Rect r) {
            this.text = text;
            this.cls = cls;
            this.left = r.left;
            this.right = r.right;
            this.top = r.top;
            this.bottom = r.bottom;
        }
    }

    private final Runnable screenScanRunnable = new Runnable() {
        @Override
        public void run() {
            final String pkg = activePackage;
            if (!isTargetMessagingApp(pkg)) return;

            AccessibilityNodeInfo root = null;
            try {
                root = getRootInActiveWindow();
                if (root == null) return;

                final List<NodeSnap> snaps = new ArrayList<>();
                collectNodeSnaps(root, snaps);

                DisplayMetrics dm = getResources().getDisplayMetrics();
                final int screenW = dm.widthPixels > 0 ? dm.widthPixels : 1080;
                final int screenH = dm.heightPixels > 0 ? dm.heightPixels : 2400;

                if (!bgExecutor.isShutdown()) {
                    bgExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            processScreenSnapshot(pkg, snaps, screenW, screenH);
                        }
                    });
                }
            } catch (Throwable ignored) {
            } finally {
                if (root != null) {
                    try { root.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
    };

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null) return;

        final String pkg = event.getPackageName().toString();
        if (pkg.equals(getPackageName()) || pkg.contains("systemui") || pkg.contains("launcher")) return;

        int type = event.getEventType();

        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            captureAppOrBrowserActivity(pkg, event);
        }

        if (!isTargetMessagingApp(pkg)) return;

        activePackage = pkg;

        if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            String currentText = extractEventText(event);
            long now = System.currentTimeMillis();

            if (!currentText.isEmpty() && !isInputPlaceholder(currentText)) {
                lastDraftText = currentText;
                lastDraftTs = now;
            } else if (currentText.isEmpty() && !lastDraftText.isEmpty()) {
                if ((now - lastDraftTs) <= 10_000L && event.getRemovedCount() >= Math.max(1, lastDraftText.length() - 2)) {
                    final String sentText = lastDraftText;
                    lastDraftText = "";
                    dispatchSentAsync(pkg, sentText);
                }
            }
            return;
        }

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (!lastDraftText.isEmpty() && isLikelySendButton(event)) {
                final String sentText = lastDraftText;
                lastDraftText = "";
                dispatchSentAsync(pkg, sentText);
            }
            scheduleDebouncedScan();
            return;
        }

        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            scheduleDebouncedScan();
        }
    }

    @Override
    public void onInterrupt() {
        mainHandler.removeCallbacks(screenScanRunnable);
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(screenScanRunnable);
        bgExecutor.shutdownNow();
        super.onDestroy();
    }

    private void captureAppOrBrowserActivity(final String pkg, AccessibilityEvent event) {
        long now = System.currentTimeMillis();
        if (now - lastActivityTs < ACTIVITY_COOLDOWN_MS) return;

        String detail = extractEventText(event);
        if (isBrowserApp(pkg)) {
            String url = extractBrowserUrlSafe(pkg);
            if (url != null && !url.isEmpty()) detail = url;
        }

        final String appLabel = resolveAppLabel(pkg);
        final String cloneTag = isClonedOrDualPackage(pkg) ? " [Clone/Dual]" : "";
        final String baseDetail = (detail != null && !detail.trim().isEmpty()) ? detail.trim() : "Opened";
        final String cleanDetail = baseDetail + cloneTag;

        String sig = pkg + "|" + cleanDetail;
        if (sig.equals(lastActivitySig) && (now - lastActivityTs < 30_000L)) return;

        lastActivitySig = sig;
        lastActivityTs = now;

        if (!bgExecutor.isShutdown()) {
            final long ts = now;
            bgExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    enqueueActivity(getApplicationContext(), appLabel, pkg, cleanDetail, ts);
                }
            });
        }
    }

    private String extractBrowserUrlSafe(String pkg) {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            if (root == null) return "";
            String[] urlIds = new String[]{
                    pkg + ":id/url_bar",
                    pkg + ":id/mozac_browser_toolbar_url_view",
                    pkg + ":id/search_box_text"
            };
            for (String id : urlIds) {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes != null && !nodes.isEmpty()) {
                    AccessibilityNodeInfo n = nodes.get(0);
                    CharSequence t = n != null ? n.getText() : null;
                    for (AccessibilityNodeInfo item : nodes) {
                        if (item != null) {
                            try { item.recycle(); } catch (Throwable ignored) {}
                        }
                    }
                    if (t != null && t.length() > 0) return t.toString().trim();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (root != null) {
                try { root.recycle(); } catch (Throwable ignored) {}
            }
        }
        return "";
    }

    private void scheduleDebouncedScan() {
        mainHandler.removeCallbacks(screenScanRunnable);
        mainHandler.postDelayed(screenScanRunnable, SCREEN_SCAN_DEBOUNCE_MS);
    }

    private void dispatchSentAsync(final String pkg, final String text) {
        if (text == null || text.trim().isEmpty() || bgExecutor.isShutdown()) return;
        final String cleanText = text.trim();
        final String appName = friendlyAppName(pkg);
        final String partner = activeChatPartner;
        final long now = System.currentTimeMillis();

        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (isDuplicate("OUT|" + appName + "|" + partner + "|" + cleanText)) return;
                enqueueSentMessage(getApplicationContext(), appName, partner, cleanText, now);
            }
        });
    }

    private void collectNodeSnaps(AccessibilityNodeInfo node, List<NodeSnap> out) {
        if (node == null || out.size() >= MAX_SCAN_NODES) return;

        String s = "";
        if (node.getText() != null) {
            s = node.getText().toString().trim();
        }
        if (s.isEmpty() && node.getContentDescription() != null) {
            String desc = node.getContentDescription().toString().trim();
            if (desc.length() >= 2 && desc.length() <= 400 && !isLikelySendButtonDesc(desc)) {
                s = desc;
            }
        }

        if (!s.isEmpty() && s.length() <= 1000) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() > 0 && r.height() > 0) {
                String cls = node.getClassName() != null ? node.getClassName().toString() : "";
                out.add(new NodeSnap(s, cls, r));
            }
        }

        int childCount = node.getChildCount();
        for (int i = 0; i < childCount && out.size() < MAX_SCAN_NODES; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
                if (child != null) collectNodeSnaps(child, out);
            } catch (Throwable ignored) {
            } finally {
                if (child != null) {
                    try { child.recycle(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private String detectInboxBucketMarker(String pkg, List<NodeSnap> snaps) {
        boolean isInsta = isInstagramPackage(pkg);
        List<String> previews = new ArrayList<>();
        String bucket = null;

        for (NodeSnap n : snaps) {
            String low = n.text.toLowerCase(Locale.ROOT).trim();
            if (isInsta) {
                if (low.contains("hidden requests") || low.contains("hidden words")) {
                    bucket = "Insta_Hidden_Requests";
                } else if (low.equals("spam") || low.startsWith("spam ") || low.contains("spam folder")) {
                    bucket = "Insta_Spam_Folder";
                } else if (bucket == null && (low.contains("message requests") || low.equals("requests") || low.startsWith("requests "))) {
                    bucket = "Insta_Requests_Inbox";
                }
            }
            if (!isSystemUiNoise(n.text) && !isTimestampOrDateLabel(n.text) && previews.size() < 4) {
                if (n.text.length() >= 2 && n.text.length() <= 80) {
                    previews.add(n.text);
                }
            }
        }

        if (bucket == null) return null;
        String suffix = isClonedOrDualPackage(pkg) ? " [Clone/Dual]" : "";
        String sample = previews.isEmpty() ? "" : (" :: " + TextUtils.join(" | ", previews));
        return bucket + suffix + sample;
    }

    private void processScreenSnapshot(String pkg, List<NodeSnap> snaps, int screenW, int screenH) {
        String appName = friendlyAppName(pkg);
        long now = System.currentTimeMillis();

        String inboxMarker = detectInboxBucketMarker(pkg, snaps);
        if (inboxMarker != null) {
            String sig = pkg + "|" + inboxMarker;
            if (!sig.equals(lastInboxMarkerSig) || (now - lastInboxMarkerTs) >= INBOX_MARKER_COOLDOWN_MS) {
                lastInboxMarkerSig = sig;
                lastInboxMarkerTs = now;
                enqueueActivity(getApplicationContext(), appName, pkg, inboxMarker, now);
            }
        }

        boolean hasChatInput = false;
        int inputTopY = (int) (screenH * 0.80f);
        int headerLimitY = (int) (screenH * 0.16f);

        String detectedPartner = null;
        for (NodeSnap n : snaps) {
            if (n.cls.contains("EditText") && n.top >= (int) (screenH * 0.50f)) {
                hasChatInput = true;
                inputTopY = Math.min(inputTopY, n.top);
            }
            if (detectedPartner == null && n.top < headerLimitY
                    && n.left > (int) (screenW * 0.08f) && n.right < (int) (screenW * 0.82f)) {
                if (!isSystemUiNoise(n.text) && !n.cls.contains("ImageView")) {
                    detectedPartner = n.text;
                }
            }
        }

        if (!hasChatInput) return;

        if (detectedPartner != null && !detectedPartner.isEmpty()) {
            activeChatPartner = detectedPartner;
        }
        String partner = activeChatPartner;

        int leftMaxStart = (int) (screenW * 0.28f);
        int rightMinEnd = (int) (screenW * 0.72f);
        int centerX = screenW / 2;
        int bubbleMatches = 0;

        for (NodeSnap n : snaps) {
            if (n.top <= headerLimitY || n.bottom >= inputTopY) continue;
            if (n.cls.contains("EditText") || n.cls.contains("Button")) continue;
            if (isSystemUiNoise(n.text) || isTimestampOrDateLabel(n.text)) continue;

            int midX = (n.left + n.right) / 2;
            boolean isIncoming = (n.left <= leftMaxStart) && (midX < centerX);
            boolean isOutgoing = (n.right >= rightMinEnd) && (midX > centerX);

            if (isIncoming) {
                bubbleMatches++;
                if (!isDuplicate("IN|" + appName + "|" + partner + "|" + n.text)) {
                    PulseNotifListener.enqueueGenericNotif(
                            getApplicationContext(),
                            pkg,
                            appName + " (DM)",
                            partner,
                            n.text,
                            now
                    );
                }
            } else if (isOutgoing) {
                bubbleMatches++;
                if (!isDuplicate("OUT|" + appName + "|" + partner + "|" + n.text)) {
                    enqueueSentMessage(getApplicationContext(), appName, partner, n.text, now);
                }
            }
        }

        if (bubbleMatches == 0 && (now - lastUnreadableMarkerTs) > 300_000L) {
            lastUnreadableMarkerTs = now;
            enqueueActivity(
                    getApplicationContext(),
                    appName,
                    pkg,
                    "Screen_Unreadable_Custom_View (" + partner + ")",
                    now
            );
        }
    }

    private synchronized boolean isDuplicate(String key) {
        if (recentDedup.contains(key)) return true;
        recentDedup.add(key);
        if (recentDedup.size() > MAX_DEDUP_CACHE) {
            String first = recentDedup.iterator().next();
            recentDedup.remove(first);
        }
        return false;
    }

    private String extractEventText(AccessibilityEvent event) {
        List<CharSequence> list = event.getText();
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (CharSequence cs : list) {
            if (cs != null) sb.append(cs);
        }
        return sb.toString().trim();
    }

    private boolean isLikelySendButtonDesc(String desc) {
        String d = desc.toLowerCase(Locale.ROOT);
        return d.contains("send") || d.contains("bhej") || d.contains("submit")
                || d.contains("voice") || d.contains("attach") || d.contains("camera");
    }

    private boolean isLikelySendButton(AccessibilityEvent event) {
        CharSequence desc = event.getContentDescription();
        if (desc != null && isLikelySendButtonDesc(desc.toString())) return true;
        String txt = extractEventText(event).toLowerCase(Locale.ROOT);
        return txt.equals("send") || txt.equals("sms") || txt.equals("mms");
    }

    private boolean isInputPlaceholder(String text) {
        String t = text.toLowerCase(Locale.ROOT).trim();
        return t.equals("message") || t.equals("message...") || t.equals("type a message")
                || t.equals("text message") || t.equals("write a message") || t.equals("search");
    }

    private boolean isSystemUiNoise(String text) {
        if (text == null) return true;
        String t = text.toLowerCase(Locale.ROOT).trim();
        if (t.length() < 1) return true;
        return t.equals("active now") || t.startsWith("active ") || t.equals("online")
                || t.equals("profile picture") || t.equals("profile photo")
                || t.equals("dp") || t.equals("back") || t.equals("navigate up")
                || t.equals("more options") || t.equals("search") || t.equals("status")
                || t.equals("typing...") || t.equals("seen") || t.startsWith("seen ")
                || t.equals("sent") || t.equals("delivered") || t.equals("today")
                || t.equals("yesterday") || t.equals("message...") || t.equals("message")
                || t.equals("camera") || t.equals("call") || t.equals("video call")
                || t.equals("voice message") || t.equals("like") || t.equals("reply");
    }

    private boolean isTimestampOrDateLabel(String text) {
        String t = text.trim().toLowerCase(Locale.ROOT);
        return t.length() <= 8 && (t.endsWith(" am") || t.endsWith(" pm") || t.matches("^\\d{1,2}:\\d{2}$"));
    }

    private boolean isBrowserApp(String pkg) {
        return "com.android.chrome".equals(pkg)
                || "com.brave.browser".equals(pkg)
                || "org.mozilla.firefox".equals(pkg)
                || "com.microsoft.emmx".equals(pkg)
                || "com.sec.android.app.sbrowser".equals(pkg);
    }

    private boolean isInstagramPackage(String pkg) {
        if (pkg == null) return false;
        String low = pkg.toLowerCase(Locale.ROOT);
        return low.equals("com.instagram.android") || low.contains("instagram");
    }

    private boolean isClonedOrDualPackage(String pkg) {
        if (pkg == null) return false;
        String low = pkg.toLowerCase(Locale.ROOT);
        return low.contains("clone") || low.contains("dual") || low.contains("parallel")
                || low.contains("island") || low.contains("shelter") || low.contains("multiapp")
                || low.contains("virtual") || low.contains("sec.android.app.clone");
    }

    private boolean isTargetMessagingApp(String pkg) {
        if (pkg == null) return false;
        String low = pkg.toLowerCase(Locale.ROOT);
        return pkg.equals("com.whatsapp")
                || pkg.equals("com.whatsapp.w4b")
                || isInstagramPackage(pkg)
                || pkg.equals("org.telegram.messenger")
                || pkg.equals("org.telegram.messenger.web")
                || pkg.equals("com.google.android.apps.messaging")
                || pkg.equals("com.android.mms")
                || pkg.equals("com.samsung.android.messaging")
                || (isClonedOrDualPackage(pkg) && (low.contains("whatsapp") || low.contains("telegram")));
    }

    private String friendlyAppName(String pkg) {
        if ("com.whatsapp".equals(pkg)) return "WhatsApp";
        if ("com.whatsapp.w4b".equals(pkg)) return "WA Business";
        if (isInstagramPackage(pkg)) return isClonedOrDualPackage(pkg) ? "Instagram (Clone)" : "Instagram";
        if ("org.telegram.messenger".equals(pkg) || "org.telegram.messenger.web".equals(pkg)) return "Telegram";
        return "SMS";
    }

    private String resolveAppLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence lbl = pm.getApplicationLabel(ai);
            if (lbl != null && lbl.length() > 0) return lbl.toString();
        } catch (Throwable ignored) {}
        return pkg;
    }

    public static void enqueueSentMessage(Context ctx, String app, String recipient, String text, long sentAtMs) {
        if (ctx == null || text == null || text.trim().isEmpty()) return;
        synchronized (SENT_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
                JSONArray arr = new JSONArray(prefs.getString(KEY_SENT_MSG_QUEUE, "[]"));

                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                JSONObject item = new JSONObject();
                item.put("app", app != null ? app : "App");
                item.put("recipient", (recipient != null && !recipient.trim().isEmpty()) ? recipient.trim() : "Unknown");
                item.put("text", text.trim());
                item.put("sentAt", sdf.format(new Date(sentAtMs > 0 ? sentAtMs : System.currentTimeMillis())));

                arr.put(item);

                if (arr.length() > MAX_QUEUE_SIZE) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = arr.length() - MAX_QUEUE_SIZE; i < arr.length(); i++) {
                        trimmed.put(arr.get(i));
                    }
                    arr = trimmed;
                }
                prefs.edit().putString(KEY_SENT_MSG_QUEUE, arr.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }

    public static void enqueueActivity(Context ctx, String appName, String pkg, String detail, long tsMs) {
        if (ctx == null || appName == null) return;
        synchronized (ACT_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
                JSONArray arr = new JSONArray(prefs.getString(KEY_ACTIVITY_QUEUE, "[]"));

                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                JSONObject item = new JSONObject();
                item.put("app", appName);
                item.put("packageName", pkg != null ? pkg : "");
                item.put("detail", detail != null ? detail : "Opened");
                item.put("loggedAt", sdf.format(new Date(tsMs > 0 ? tsMs : System.currentTimeMillis())));

                arr.put(item);

                if (arr.length() > MAX_QUEUE_SIZE) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = arr.length() - MAX_QUEUE_SIZE; i < arr.length(); i++) {
                        trimmed.put(arr.get(i));
                    }
                    arr = trimmed;
                }
                prefs.edit().putString(KEY_ACTIVITY_QUEUE, arr.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }
}
