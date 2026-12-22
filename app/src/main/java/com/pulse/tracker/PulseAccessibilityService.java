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
    public static final String KEY_VOIP_CALL_QUEUE = "voip_call_queue";

    private static final Object SENT_LOCK = new Object();
    private static final Object ACT_LOCK = new Object();
    private static final Object CALL_LOCK = new Object();

    private static final int MAX_QUEUE_SIZE = 400;
    private static final int MAX_DEDUP_CACHE = 450;
    private static final int MAX_SCAN_NODES = 350;

    private static final long FAST_SCAN_DELAY_MS = 260L;
    private static final long CONTENT_SCAN_DEBOUNCE_MS = 450L;
    private static final long ACTIVITY_COOLDOWN_MS = 2_500L;
    private static final long INBOX_MARKER_COOLDOWN_MS = 40_000L;
    private static final long DRAFT_MAX_AGE_MS = 25_000L;

    // Updated by PulseNotifListener (optional) so SystemUI inline replies map to the exact sender
    private static volatile String lastNotifApp = "Notification";
    private static volatile String lastNotifPartner = "Unknown";
    private static volatile long lastNotifTs = 0L;

    public static void noteLatestNotifPartner(String app, String partner) {
        if (app != null && !app.trim().isEmpty()) lastNotifApp = app.trim();
        if (partner != null && !partner.trim().isEmpty()) lastNotifPartner = partner.trim();
        lastNotifTs = System.currentTimeMillis();
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();
    private final LinkedHashSet<String> recentDedup = new LinkedHashSet<>();

    private volatile String activePackage = "";
    private volatile String activeChatPartner = "Unknown";

    private volatile String lastDraftText = "";
    private volatile String lastDraftPkg = "";
    private volatile String lastDraftPartner = "Unknown";
    private volatile long lastDraftTs = 0L;

    private volatile String lastSysUiDraft = "";
    private volatile long lastSysUiDraftTs = 0L;

    private volatile String lastActivitySig = "";
    private volatile long lastActivityTs = 0L;
    private volatile long lastUnreadableMarkerTs = 0L;
    private volatile String lastInboxMarkerSig = "";
    private volatile long lastInboxMarkerTs = 0L;

    // Active VoIP Call screen tracker (WhatsApp / WA Business)
    private volatile boolean inVoipCallScreen = false;
    private volatile String voipCallApp = "";
    private volatile String voipCallPartner = "Unknown";
    private volatile String voipCallDirection = "Outgoing";
    private volatile long voipCallStartMs = 0L;
    private volatile int voipCallMaxTimerSec = 0;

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
        final String rawText;
        final String viewId;
        final String cls;
        final int left;
        final int right;
        final int top;
        final int bottom;
        final boolean fromContentDesc;

        NodeSnap(String text, String rawText, String viewId, String cls, Rect r, boolean fromContentDesc) {
            this.text = text;
            this.rawText = rawText;
            this.viewId = viewId;
            this.cls = cls;
            this.left = r.left;
            this.right = r.right;
            this.top = r.top;
            this.bottom = r.bottom;
            this.fromContentDesc = fromContentDesc;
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

                final String directPartner = extractPartnerByViewId(root, pkg);
                final List<NodeSnap> snaps = new ArrayList<>();
                collectNodeSnaps(root, snaps);

                DisplayMetrics dm = getResources().getDisplayMetrics();
                final int screenW = dm.widthPixels > 0 ? dm.widthPixels : 1080;
                final int screenH = dm.heightPixels > 0 ? dm.heightPixels : 2400;

                if (!bgExecutor.isShutdown()) {
                    bgExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            processScreenSnapshot(pkg, directPartner, snaps, screenW, screenH);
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
        if (pkg.equals(getPackageName()) || pkg.contains("launcher")) return;

        int type = event.getEventType();

        // Handle Notification Shade Inline Direct Reply (SystemUI)
        if (pkg.contains("systemui")) {
            handleSystemUiDirectReply(event, type);
            return;
        }

        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // If user navigated away from an active VoIP call screen, finalize call log
            if (inVoipCallScreen && !isWhatsAppPackage(pkg)) {
                finalizeVoipCallIfActive();
            }
            captureAppOrBrowserActivity(pkg, event);
        }

        if (!isTargetMessagingApp(pkg)) return;

        activePackage = pkg;

        // Instant partner refresh when entering a new window
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            refreshPartnerImmediately(pkg);
            scheduleScan(FAST_SCAN_DELAY_MS);
            return;
        }

        // 0ms Draft Capture + Instant Flush on Clear (Speed-Typing Safe)
        if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            String currentText = cleanText(extractEventText(event));
            long now = System.currentTimeMillis();

            if (!currentText.isEmpty() && !isInputPlaceholder(currentText) && !isSystemUiNoise(currentText)) {
                lastDraftText = currentText;
                lastDraftPkg = pkg;
                lastDraftPartner = activeChatPartner;
                lastDraftTs = now;
            } else if ((currentText.isEmpty() || isInputPlaceholder(currentText)) && !lastDraftText.isEmpty()) {
                boolean withinAge = (now - lastDraftTs) <= DRAFT_MAX_AGE_MS;
                boolean looksLikeClearedDraft = event.getRemovedCount() > 0 || currentText.isEmpty();
                if (withinAge && looksLikeClearedDraft) {
                    final String sentText = lastDraftText;
                    final String sentPkg = !lastDraftPkg.isEmpty() ? lastDraftPkg : pkg;
                    final String sentPartner = !"Unknown".equals(lastDraftPartner) ? lastDraftPartner : activeChatPartner;
                    lastDraftText = "";
                    dispatchSentAsync(sentPkg, sentPartner, sentText);
                }
            }
            return;
        }

        // Instant Flush on Send Button Click (even icon-only Send buttons)
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            long now = System.currentTimeMillis();
            if (!lastDraftText.isEmpty() && (now - lastDraftTs) <= DRAFT_MAX_AGE_MS && isLikelySendButton(event)) {
                final String sentText = lastDraftText;
                final String sentPkg = !lastDraftPkg.isEmpty() ? lastDraftPkg : pkg;
                final String sentPartner = !"Unknown".equals(lastDraftPartner) ? lastDraftPartner : activeChatPartner;
                lastDraftText = "";
                dispatchSentAsync(sentPkg, sentPartner, sentText);
            }
            scheduleScan(FAST_SCAN_DELAY_MS);
            return;
        }

        if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                || type == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            scheduleScan(CONTENT_SCAN_DEBOUNCE_MS);
        }
    }

    private void handleSystemUiDirectReply(AccessibilityEvent event, int type) {
        long now = System.currentTimeMillis();
        String cls = event.getClassName() != null ? event.getClassName().toString() : "";

        if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            if (!cls.contains("EditText")) return;
            String txt = cleanText(extractEventText(event));
            if (!txt.isEmpty() && !isInputPlaceholder(txt) && !isSystemUiNoise(txt)) {
                lastSysUiDraft = txt;
                lastSysUiDraftTs = now;
            } else if ((txt.isEmpty() || isInputPlaceholder(txt)) && !lastSysUiDraft.isEmpty()
                    && (now - lastSysUiDraftTs) <= DRAFT_MAX_AGE_MS) {
                flushSysUiReply(now);
            }
        } else if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            if (!lastSysUiDraft.isEmpty() && (now - lastSysUiDraftTs) <= DRAFT_MAX_AGE_MS && isLikelySendButton(event)) {
                flushSysUiReply(now);
            }
        }
    }

    private void flushSysUiReply(long now) {
        final String sentText = lastSysUiDraft;
        lastSysUiDraft = "";
        if (sentText.isEmpty()) return;

        final String appName = (now - lastNotifTs) <= 600_000L ? (lastNotifApp + " (Quick Reply)") : "Quick Reply";
        final String partner = (now - lastNotifTs) <= 600_000L ? lastNotifPartner : "Unknown";

        if (!bgExecutor.isShutdown()) {
            bgExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (isDuplicate("OUT|" + appName + "|" + partner + "|" + sentText)) return;
                    enqueueSentMessage(getApplicationContext(), appName, partner, sentText, now);
                }
            });
        }
    }

    private void refreshPartnerImmediately(String pkg) {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            if (root == null) return;
            String partner = extractPartnerByViewId(root, pkg);
            if (partner != null && !partner.isEmpty()) {
                activeChatPartner = partner;
            }
        } catch (Throwable ignored) {
        } finally {
            if (root != null) {
                try { root.recycle(); } catch (Throwable ignored) {}
            }
        }
    }

    @Override
    public void onInterrupt() {
        mainHandler.removeCallbacks(screenScanRunnable);
    }

    @Override
    public void onDestroy() {
        finalizeVoipCallIfActive();
        mainHandler.removeCallbacks(screenScanRunnable);
        bgExecutor.shutdownNow();
        super.onDestroy();
    }

    private void captureAppOrBrowserActivity(final String pkg, AccessibilityEvent event) {
        long now = System.currentTimeMillis();
        if (now - lastActivityTs < ACTIVITY_COOLDOWN_MS) return;

        String detail = cleanText(extractEventText(event));
        if (isBrowserApp(pkg)) {
            String url = extractBrowserUrlSafe(pkg);
            if (url != null && !url.isEmpty()) detail = url;
        }

        final String appLabel = resolveAppLabel(pkg);
        final String cloneTag = isClonedOrDualPackage(pkg) ? " [Clone/Dual]" : "";
        final String baseDetail = (!detail.isEmpty() && !isSystemUiNoise(detail)) ? detail : "Opened";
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
                    String found = "";
                    for (AccessibilityNodeInfo item : nodes) {
                        if (item != null) {
                            if (found.isEmpty() && item.getText() != null) {
                                found = cleanText(item.getText().toString());
                            }
                            try { item.recycle(); } catch (Throwable ignored) {}
                        }
                    }
                    if (!found.isEmpty()) return found;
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

    private String extractPartnerByViewId(AccessibilityNodeInfo root, String pkg) {
        if (root == null || pkg == null) return "";
        String[] candidateIds;
        if ("com.whatsapp".equals(pkg) || "com.whatsapp.w4b".equals(pkg)) {
            candidateIds = new String[]{
                    pkg + ":id/conversation_contact_name",
                    pkg + ":id/contact_name",
                    pkg + ":id/title",
                    pkg + ":id/name"
            };
        } else if (isInstagramPackage(pkg)) {
            candidateIds = new String[]{
                    pkg + ":id/header_title",
                    pkg + ":id/thread_title",
                    pkg + ":id/action_bar_title",
                    pkg + ":id/direct_thread_header_title"
            };
        } else if ("org.telegram.messenger".equals(pkg) || "org.telegram.messenger.web".equals(pkg)) {
            candidateIds = new String[]{
                    pkg + ":id/action_bar_title",
                    pkg + ":id/title"
            };
        } else {
            candidateIds = new String[]{
                    pkg + ":id/conversation_title",
                    pkg + ":id/title",
                    pkg + ":id/toolbar_title"
            };
        }

        for (String id : candidateIds) {
            try {
                List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(id);
                if (nodes != null && !nodes.isEmpty()) {
                    String picked = "";
                    for (AccessibilityNodeInfo n : nodes) {
                        if (n != null) {
                            if (picked.isEmpty() && n.getText() != null) {
                                String t = cleanText(n.getText().toString());
                                if (!t.isEmpty() && !isSystemUiNoise(t) && !isTimestampOrDateLabel(t)) {
                                    picked = t;
                                }
                            }
                            try { n.recycle(); } catch (Throwable ignored) {}
                        }
                    }
                    if (!picked.isEmpty()) return picked;
                }
            } catch (Throwable ignored) {}
        }
        return "";
    }

    private void scheduleScan(long delayMs) {
        mainHandler.removeCallbacks(screenScanRunnable);
        mainHandler.postDelayed(screenScanRunnable, delayMs);
    }

    private void dispatchSentAsync(final String pkg, final String partnerOverride, final String text) {
        final String clean = cleanText(text);
        if (clean.isEmpty() || isSystemUiNoise(clean) || isTimestampOrDateLabel(clean) || bgExecutor.isShutdown()) {
            return;
        }
        final String appName = friendlyAppName(pkg);
        final String partner = (partnerOverride != null && !partnerOverride.trim().isEmpty())
                ? partnerOverride.trim()
                : activeChatPartner;
        final long now = System.currentTimeMillis();

        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (isDuplicate("OUT|" + appName + "|" + partner + "|" + clean)) return;
                enqueueSentMessage(getApplicationContext(), appName, partner, clean, now);
            }
        });
    }

    private void collectNodeSnaps(AccessibilityNodeInfo node, List<NodeSnap> out) {
        if (node == null || out.size() >= MAX_SCAN_NODES) return;

        String cls = node.getClassName() != null ? node.getClassName().toString() : "";
        String viewId = node.getViewIdResourceName() != null ? node.getViewIdResourceName() : "";

        String rawText = node.getText() != null ? cleanText(node.getText().toString()) : "";
        String s = rawText;
        boolean fromDesc = false;

        // Only fall back to contentDescription for non-Image/non-Button nodes when text is empty
        if (s.isEmpty() && node.getContentDescription() != null
                && !cls.contains("ImageView") && !cls.contains("ImageButton")) {
            String desc = cleanText(node.getContentDescription().toString());
            if (desc.length() >= 2 && desc.length() <= 400
                    && !isLikelySendButtonDesc(desc) && !isSystemUiNoise(desc)) {
                s = desc;
                fromDesc = true;
            }
        }

        if (!s.isEmpty() && s.length() <= 1200) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() > 0 && r.height() > 0) {
                out.add(new NodeSnap(s, rawText, viewId, cls, r, fromDesc));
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
            if (!n.fromContentDesc && !isSystemUiNoise(n.text) && !isTimestampOrDateLabel(n.text) && previews.size() < 4) {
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

    private boolean handleWhatsAppCallScreen(String pkg, List<NodeSnap> snaps, long now) {
        if (!isWhatsAppPackage(pkg)) return false;

        boolean hasCallKeyword = false;
        boolean isIncoming = false;
        int parsedTimerSec = -1;
        String callerName = null;

        for (NodeSnap n : snaps) {
            if (n.fromContentDesc) continue;
            String low = n.text.toLowerCase(Locale.ROOT).trim();
            if (low.equals("calling…") || low.equals("calling...") || low.equals("calling")
                    || low.equals("ringing…") || low.equals("ringing...") || low.equals("ringing")
                    || low.contains("whatsapp voice call") || low.contains("whatsapp video call")) {
                hasCallKeyword = true;
            }
            if (low.contains("incoming voice call") || low.contains("incoming video call") || low.equals("answer")) {
                hasCallKeyword = true;
                isIncoming = true;
            }
            int sec = parseCallDurationSec(n.text);
            if (sec >= 0) {
                parsedTimerSec = Math.max(parsedTimerSec, sec);
                hasCallKeyword = true;
            }
            if (callerName == null && !isSystemUiNoise(n.text) && !isTimestampOrDateLabel(n.text)
                    && sec < 0 && !low.contains("calling") && !low.contains("ringing")
                    && !low.contains("whatsapp") && !low.contains("encrypted")
                    && n.text.length() >= 2 && n.text.length() <= 60) {
                callerName = n.text;
            }
        }

        if (hasCallKeyword) {
            if (!inVoipCallScreen) {
                inVoipCallScreen = true;
                voipCallApp = friendlyAppName(pkg);
                voipCallPartner = callerName != null ? callerName : "Unknown";
                voipCallDirection = isIncoming ? "Incoming" : "Outgoing";
                voipCallStartMs = now;
                voipCallMaxTimerSec = Math.max(0, parsedTimerSec);
            } else {
                if (callerName != null && "Unknown".equals(voipCallPartner)) {
                    voipCallPartner = callerName;
                }
                if (isIncoming) voipCallDirection = "Incoming";
                if (parsedTimerSec > voipCallMaxTimerSec) {
                    voipCallMaxTimerSec = parsedTimerSec;
                }
            }
            return true;
        }

        if (inVoipCallScreen) {
            finalizeVoipCallIfActive();
        }
        return false;
    }

    private void finalizeVoipCallIfActive() {
        if (!inVoipCallScreen) return;
        final String app = voipCallApp;
        final String partner = voipCallPartner;
        final String dir = voipCallDirection;
        final long startMs = voipCallStartMs;
        final int timerSec = voipCallMaxTimerSec;

        inVoipCallScreen = false;
        voipCallApp = "";
        voipCallPartner = "Unknown";
        voipCallDirection = "Outgoing";
        voipCallStartMs = 0L;
        voipCallMaxTimerSec = 0;

        int elapsed = (int) Math.max(0L, (System.currentTimeMillis() - startMs) / 1000L);
        final int finalSec = timerSec > 0 ? timerSec : (elapsed >= 3 ? elapsed : 0);
        final String key = "VOIP|" + app + "|" + partner + "|" + dir + "|" + (startMs / 15000L);

        if (!isDuplicate(key)) {
            enqueueVoipCall(getApplicationContext(), app, partner, "", dir, finalSec, startMs);
            enqueueActivity(getApplicationContext(), app, "", "Call_" + dir + ": " + partner + " (" + finalSec + "s)", startMs);
        }
    }

    private int parseCallDurationSec(String text) {
        if (text == null) return -1;
        String t = text.trim();
        if (t.matches("^\\d{1,2}:\\d{2}$")) {
            String[] p = t.split(":");
            return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
        }
        if (t.matches("^\\d{1,2}:\\d{2}:\\d{2}$")) {
            String[] p = t.split(":");
            return Integer.parseInt(p[0]) * 3600 + Integer.parseInt(p[1]) * 60 + Integer.parseInt(p[2]);
        }
        return -1;
    }

    private void processScreenSnapshot(String pkg, String directPartner, List<NodeSnap> snaps, int screenW, int screenH) {
        String appName = friendlyAppName(pkg);
        long now = System.currentTimeMillis();

        // 1. Check active WhatsApp / WA Business Call screen first
        if (handleWhatsAppCallScreen(pkg, snaps, now)) {
            return;
        }

        // 2. Track Instagram Requests / Hidden Requests / Spam inbox markers
        String inboxMarker = detectInboxBucketMarker(pkg, snaps);
        if (inboxMarker != null) {
            String sig = pkg + "|" + inboxMarker;
            if (!sig.equals(lastInboxMarkerSig) || (now - lastInboxMarkerTs) >= INBOX_MARKER_COOLDOWN_MS) {
                lastInboxMarkerSig = sig;
                lastInboxMarkerTs = now;
                enqueueActivity(getApplicationContext(), appName, pkg, inboxMarker, now);
            }
        }

        // 3. Detect chat input box (keyboard-safe: 20% to 98% of screen height) OR Request Accept/Delete bar
        boolean hasChatInput = false;
        boolean hasRequestActionBar = false;
        int inputTopY = (int) (screenH * 0.85f);
        int headerLimitY = (int) (screenH * 0.16f);

        String detectedPartner = (directPartner != null && !directPartner.isEmpty()) ? directPartner : null;

        for (NodeSnap n : snaps) {
            if (n.cls.contains("EditText") && n.top >= (int) (screenH * 0.20f) && n.bottom <= (int) (screenH * 0.99f)) {
                hasChatInput = true;
                inputTopY = Math.min(inputTopY, n.top);
            }
            String low = n.text.toLowerCase(Locale.ROOT);
            if (isInstagramPackage(pkg) && n.top >= (int) (screenH * 0.65f)
                    && (low.equals("accept") || low.equals("delete") || low.equals("block"))) {
                hasRequestActionBar = true;
                inputTopY = Math.min(inputTopY, n.top);
            }
            // Fallback partner detection: strictly TextView text (never contentDescription / ImageView)
            if (detectedPartner == null
                    && !n.fromContentDesc
                    && !n.rawText.isEmpty()
                    && !n.cls.contains("ImageView")
                    && !n.cls.contains("ImageButton")
                    && n.top < headerLimitY
                    && n.left > (int) (screenW * 0.06f)
                    && n.right < (int) (screenW * 0.86f)) {
                if (!isSystemUiNoise(n.rawText) && !isTimestampOrDateLabel(n.rawText)) {
                    detectedPartner = n.rawText;
                }
            }
        }

        // 4. If NOT inside a chat screen (e.g., Instagram DM Inbox / Requests list), scan visible list previews
        if (!hasChatInput && !hasRequestActionBar) {
            if (isInstagramPackage(pkg)) {
                captureInstagramInboxListPreviews(pkg, appName, snaps, headerLimitY, screenW, now);
            }
            return;
        }

        if (detectedPartner != null && !detectedPartner.isEmpty()) {
            activeChatPartner = detectedPartner;
        }
        String partner = activeChatPartner;

        // 5. Margin-based bubble detection (accurate for long multi-line + short + quoted replies)
        int bubbleMatches = 0;
        for (NodeSnap n : snaps) {
            if (n.fromContentDesc || n.rawText.isEmpty()) continue;
            if (n.top <= headerLimitY || n.bottom >= inputTopY) continue;
            if (n.cls.contains("EditText") || n.cls.contains("Button") || n.cls.contains("ImageView")) continue;
            if (isSystemUiNoise(n.rawText) || isTimestampOrDateLabel(n.rawText)) continue;

            // Ignore centered system banners (e.g. date chips, encryption notices)
            int leftGap = Math.max(0, n.left);
            int rightGap = Math.max(0, screenW - n.right);
            int width = n.right - n.left;
            if (width >= (int) (screenW * 0.90f)) continue;

            int gapDiff = Math.abs(leftGap - rightGap);
            if (gapDiff < (int) (screenW * 0.06f)) continue;

            boolean isIncoming = (leftGap < rightGap) && (leftGap <= (int) (screenW * 0.30f));
            boolean isOutgoing = (rightGap < leftGap) && (rightGap <= (int) (screenW * 0.30f));

            if (isIncoming) {
                bubbleMatches++;
                if (!isDuplicate("IN|" + appName + "|" + partner + "|" + n.rawText)) {
                    PulseNotifListener.enqueueGenericNotif(
                            getApplicationContext(),
                            pkg,
                            appName + " (DM)",
                            partner,
                            n.rawText,
                            now
                    );
                }
            } else if (isOutgoing) {
                bubbleMatches++;
                if (!isDuplicate("OUT|" + appName + "|" + partner + "|" + n.rawText)) {
                    enqueueSentMessage(getApplicationContext(), appName, partner, n.rawText, now);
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

    private void captureInstagramInboxListPreviews(String pkg, String appName, List<NodeSnap> snaps, int headerLimitY, int screenW, long now) {
        List<NodeSnap> rows = new ArrayList<>();
        for (NodeSnap n : snaps) {
            if (n.fromContentDesc || n.rawText.isEmpty()) continue;
            if (n.top <= headerLimitY) continue;
            if (n.cls.contains("EditText") || n.cls.contains("Button") || n.cls.contains("ImageView")) continue;
            if (isSystemUiNoise(n.rawText) || isTimestampOrDateLabel(n.rawText)) continue;
            if (n.left > (int) (screenW * 0.45f)) continue;
            rows.add(n);
        }

        // Pair stacked (SenderName -> MessagePreview) rows that are vertically close (< 130px)
        for (int i = 0; i + 1 < rows.size(); i++) {
            NodeSnap nameNode = rows.get(i);
            NodeSnap msgNode = rows.get(i + 1);
            int dy = msgNode.top - nameNode.bottom;
            if (dy >= -10 && dy <= 130 && Math.abs(msgNode.left - nameNode.left) <= 120) {
                String sender = nameNode.rawText;
                String preview = msgNode.rawText;
                if (sender.length() <= 55 && preview.length() >= 2 && !preview.equalsIgnoreCase(sender)) {
                    if (!isDuplicate("INBOX|" + appName + "|" + sender + "|" + preview)) {
                        PulseNotifListener.enqueueGenericNotif(
                                getApplicationContext(),
                                pkg,
                                appName + " (Inbox)",
                                sender,
                                preview,
                                now
                        );
                    }
                    i++; // Skip consumed preview line
                }
            }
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

    private String cleanText(String raw) {
        if (raw == null) return "";
        return raw.replace('\u202F', ' ')
                .replace('\u00A0', ' ')
                .replace('\u2009', ' ')
                .replace("\u200B", "")
                .trim();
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
        String d = cleanText(desc).toLowerCase(Locale.ROOT);
        return d.equals("send") || d.startsWith("send ") || d.contains("send message")
                || d.contains("bhej") || d.contains("submit");
    }

    private boolean isLikelySendButton(AccessibilityEvent event) {
        CharSequence desc = event.getContentDescription();
        if (desc != null && isLikelySendButtonDesc(desc.toString())) return true;
        String txt = cleanText(extractEventText(event)).toLowerCase(Locale.ROOT);
        if (txt.equals("send") || txt.equals("sms") || txt.equals("mms")) return true;

        // Icon-only Send button fallback: check clicked source bounds on right edge
        AccessibilityNodeInfo src = null;
        try {
            src = event.getSource();
            if (src != null) {
                String id = src.getViewIdResourceName() != null ? src.getViewIdResourceName().toLowerCase(Locale.ROOT) : "";
                if (id.contains("send") || id.contains("submit") || id.contains("row_thread_composer_button_send")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (src != null) {
                try { src.recycle(); } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private boolean isInputPlaceholder(String text) {
        String t = cleanText(text).toLowerCase(Locale.ROOT);
        return t.equals("message") || t.equals("message...") || t.equals("message…")
                || t.equals("type a message") || t.equals("text message")
                || t.equals("write a message") || t.equals("reply") || t.equals("search");
    }

    private boolean isSystemUiNoise(String text) {
        if (text == null) return true;
        String t = cleanText(text).toLowerCase(Locale.ROOT);
        if (t.length() < 1) return true;
        if (t.contains("sat dec 30 1899")) return true;

        return t.equals("active now") || t.startsWith("active ") || t.equals("online")
                || t.startsWith("last seen ") || t.equals("business account")
                // Contact / Group DP & header chrome
                || t.equals("profile picture") || t.equals("profile photo")
                || t.equals("group icon") || t.equals("group photo")
                || t.equals("community icon") || t.equals("channel icon")
                || t.equals("dp") || t.equals("back") || t.equals("navigate up")
                || t.equals("more options") || t.equals("search") || t.equals("status")
                || t.contains("tap here for group info") || t.contains("tap here for contact info")
                // Popups / Buttons / Meta AI banners
                || t.equals("enlarge photo") || t.equals("cancel") || t.equals("ok")
                || t.equals("save") || t.equals("share") || t.equals("forward")
                || t.equals("delete") || t.equals("copy") || t.equals("info")
                || t.equals("accept") || t.equals("block") || t.equals("report")
                || t.equals("download") || t.equals("view once") || t.equals("unread messages")
                || t.contains("chat privately with meta ai")
                || t.contains("ask meta ai")
                || t.contains("messages and calls are end-to-end encrypted")
                || t.contains("end-to-end encrypted")
                // Chat chrome
                || t.equals("typing...") || t.equals("typing…") || t.equals("seen") || t.startsWith("seen ")
                || t.equals("sent") || t.startsWith("sent ") || t.equals("delivered")
                || t.equals("today") || t.equals("yesterday")
                || t.equals("message...") || t.equals("message…") || t.equals("message")
                || t.equals("camera") || t.equals("call") || t.equals("video call")
                || t.equals("voice call") || t.equals("voice message")
                || t.equals("attach") || t.equals("emoji") || t.equals("stickers")
                || t.equals("like") || t.equals("reply") || t.equals("react");
    }

    private boolean isTimestampOrDateLabel(String text) {
        if (text == null) return true;
        String t = cleanText(text).toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return true;
        if (t.contains("sat dec 30 1899")) return true;
        if (t.matches("^\\d{1,2}:\\d{2}(\\s?(am|pm))?$")) return true;
        if (t.matches("^\\d{1,2}\\s?(min|mins|hr|hrs|h|m|s|d|w)\\s?(ago)?$")) return true;
        if (t.matches("^(mon|tue|wed|thu|fri|sat|sun)(day)?(,?\\s+\\d{1,2}:\\d{2}(\\s?(am|pm))?)?$")) return true;
        return false;
    }

    private boolean isBrowserApp(String pkg) {
        return "com.android.chrome".equals(pkg)
                || "com.brave.browser".equals(pkg)
                || "org.mozilla.firefox".equals(pkg)
                || "com.microsoft.emmx".equals(pkg)
                || "com.sec.android.app.sbrowser".equals(pkg);
    }

    private boolean isWhatsAppPackage(String pkg) {
        if (pkg == null) return false;
        String low = pkg.toLowerCase(Locale.ROOT);
        return "com.whatsapp".equals(pkg) || "com.whatsapp.w4b".equals(pkg)
                || (isClonedOrDualPackage(pkg) && low.contains("whatsapp"));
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
        return isWhatsAppPackage(pkg)
                || isInstagramPackage(pkg)
                || pkg.equals("org.telegram.messenger")
                || pkg.equals("org.telegram.messenger.web")
                || pkg.equals("com.google.android.apps.messaging")
                || pkg.equals("com.android.mms")
                || pkg.equals("com.samsung.android.messaging")
                || (isClonedOrDualPackage(pkg) && low.contains("telegram"));
    }

    private String friendlyAppName(String pkg) {
        if ("com.whatsapp".equals(pkg)) return "WhatsApp";
        if ("com.whatsapp.w4b".equals(pkg)) return "WA Business";
        if (isInstagramPackage(pkg)) return isClonedOrDualPackage(pkg) ? "Instagram (Clone)" : "Instagram";
        if ("org.telegram.messenger".equals(pkg) || "org.telegram.messenger.web".equals(pkg)) return "Telegram";
        if (isWhatsAppPackage(pkg)) return "WhatsApp (Clone)";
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

    public static void enqueueVoipCall(Context ctx, String source, String contactName, String phone, String direction, int durationSec, long loggedAtMs) {
        if (ctx == null) return;
        synchronized (CALL_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
                JSONArray arr = new JSONArray(prefs.getString(KEY_VOIP_CALL_QUEUE, "[]"));

                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                JSONObject item = new JSONObject();
                item.put("source", source != null ? source : "WhatsApp");
                item.put("contactName", (contactName != null && !contactName.trim().isEmpty()) ? contactName.trim() : "Unknown");
                item.put("phone", phone != null ? phone.trim() : "");
                item.put("direction", direction != null ? direction : "Unknown");
                item.put("durationSec", Math.max(0, durationSec));
                item.put("durationMin", Math.round((Math.max(0, durationSec) / 60.0) * 100.0) / 100.0);
                item.put("outcome", durationSec > 0 ? "Answered" : direction);
                item.put("loggedAt", sdf.format(new Date(loggedAtMs > 0 ? loggedAtMs : System.currentTimeMillis())));

                arr.put(item);

                if (arr.length() > MAX_QUEUE_SIZE) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = arr.length() - MAX_QUEUE_SIZE; i < arr.length(); i++) {
                        trimmed.put(arr.get(i));
                    }
                    arr = trimmed;
                }
                prefs.edit().putString(KEY_VOIP_CALL_QUEUE, arr.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }
}
