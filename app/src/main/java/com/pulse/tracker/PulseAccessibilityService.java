package com.pulse.tracker;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class PulseAccessibilityService extends AccessibilityService {

    private static final String TAG = "PulseA11yService";
    public static final String KEY_SENT_MSG_QUEUE = "sent_msg_queue";
    private static final int MAX_QUEUED_SENT = 1500;
    private static final int MAX_TEXT_CHARS = 4000;
    private static final Object SENT_LOCK = new Object();

    private static final Set<String> TARGET_PACKAGES = new HashSet<>(Arrays.asList(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.instagram.android",
            "com.instagram.lite",
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.thunderdog.challegram",
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms",
            "com.facebook.orca"
    ));

    private static final String[] HEADER_VIEW_ID_HINTS = new String[]{
            "conversation_contact_name",
            "header_title",
            "action_bar_title",
            "conversation_title",
            "thread_title",
            "toolbar_title",
            "contact_name",
            "chat_title",
            "recipient_name",
            "title_text_view",
            "direct_thread_header"
    };

    private static final String[] SEND_ID_HINTS = new String[]{
            "send",
            "send_btn",
            "send_button",
            "button_send",
            "send_message_button",
            "direct_thread_send",
            "row_thread_composer_button_send",
            "chat_send_button"
    };

    private static final Set<String> IGNORED_TITLES = new HashSet<>(Arrays.asList(
            "whatsapp", "whatsapp business", "instagram", "instagram lite", "telegram", "telegram x",
            "messages", "messenger", "chats", "calls", "status", "updates", "communities", "search",
            "type a message", "message", "message...", "online", "typing...", "last seen",
            "recording audio...", "active now", "direct", "notes", "requests", "primary", "general"
    ));

    private final Map<String, String> draftByPkg = new ConcurrentHashMap<>();
    private final Map<String, Long> draftTsByPkg = new ConcurrentHashMap<>();
    private final Map<String, String> recipientByPkg = new ConcurrentHashMap<>();
    private final Map<String, String> appLabelCache = new ConcurrentHashMap<>();
    private final Map<String, Long> lastLoggedMap = new ConcurrentHashMap<>();

    public static boolean isAccessibilityEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            int enabled = Settings.Secure.getInt(ctx.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            if (enabled != 1) return false;
            String services = Settings.Secure.getString(
                    ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            );
            if (services == null) return false;
            String pkg = ctx.getPackageName();
            return services.contains(pkg + "/" + PulseAccessibilityService.class.getName())
                    || services.contains(pkg + "/.PulseAccessibilityService")
                    || services.contains(pkg);
        } catch (Throwable e) {
            return false;
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Log.i(TAG, "Accessibility service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();
        if (!TARGET_PACKAGES.contains(pkg)) return;

        int type = event.getEventType();

        try {
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                refreshRecipientIfAvailable(pkg);
                return;
            }

            if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
                AccessibilityNodeInfo src = event.getSource();
                if (src != null && src.isPassword()) return;

                String currentText = extractEventText(event);
                String prevDraft = draftByPkg.get(pkg);
                long now = System.currentTimeMillis();

                if (!currentText.isEmpty()) {
                    if (isSearchInput(src)) return;
                    if (isPlaceholderText(currentText)) {
                        if (prevDraft != null && !prevDraft.isEmpty()) {
                            Long lastTs = draftTsByPkg.get(pkg);
                            if (lastTs != null && (now - lastTs) < 15_000L) {
                                flushOutgoingMessage(pkg, prevDraft);
                            }
                            draftByPkg.remove(pkg);
                        }
                        return;
                    }
                    draftByPkg.put(pkg, currentText);
                    draftTsByPkg.put(pkg, now);
                    refreshRecipientIfAvailable(pkg);
                } else if (prevDraft != null && !prevDraft.isEmpty()) {
                    Long lastTs = draftTsByPkg.get(pkg);
                    int removed = event.getRemovedCount();
                    if (lastTs != null && (now - lastTs) < 15_000L && removed >= Math.max(1, prevDraft.length() - 2)) {
                        flushOutgoingMessage(pkg, prevDraft);
                    }
                    draftByPkg.remove(pkg);
                }
                return;
            }

            if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                AccessibilityNodeInfo src = event.getSource();
                if (isSendButton(src, event)) {
                    String draft = draftByPkg.get(pkg);
                    if (draft == null || draft.trim().isEmpty()) {
                        draft = readActiveInputText();
                    }
                    if (draft != null && !draft.trim().isEmpty() && !isPlaceholderText(draft)) {
                        flushOutgoingMessage(pkg, draft.trim());
                        draftByPkg.remove(pkg);
                    }
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "Event error: " + e.getMessage());
        }
    }

    @Override
    public void onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted");
    }

    private boolean isPlaceholderText(String s) {
        String low = s.toLowerCase(Locale.ROOT).trim();
        return low.equals("message") || low.equals("message...") || low.equals("type a message")
                || low.equals("broadcast") || low.equals("add a comment...") || low.equals("write a message...");
    }

    private String extractEventText(AccessibilityEvent event) {
        if (event.getText() == null || event.getText().isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (CharSequence cs : event.getText()) {
            if (cs != null) sb.append(cs);
        }
        String s = sb.toString().trim();
        return s.length() > MAX_TEXT_CHARS ? s.substring(0, MAX_TEXT_CHARS) : s;
    }

    private boolean isSearchInput(AccessibilityNodeInfo node) {
        if (node == null) return false;
        String id = node.getViewIdResourceName();
        if (id != null && id.toLowerCase(Locale.ROOT).contains("search")) return true;
        CharSequence hint = node.getHintText();
        if (hint != null && hint.toString().toLowerCase(Locale.ROOT).contains("search")) return true;
        return false;
    }

    private boolean isSendButton(AccessibilityNodeInfo src, AccessibilityEvent event) {
        if (src != null) {
            String resId = src.getViewIdResourceName();
            if (resId != null) {
                String low = resId.toLowerCase(Locale.ROOT);
                for (String hint : SEND_ID_HINTS) {
                    if (low.contains(hint)) return true;
                }
            }
            CharSequence desc = src.getContentDescription();
            if (desc != null) {
                String low = desc.toString().toLowerCase(Locale.ROOT).trim();
                if (low.equals("send") || low.startsWith("send ") || low.contains("send message")) {
                    return true;
                }
            }
            CharSequence txt = src.getText();
            if (txt != null && "send".equalsIgnoreCase(txt.toString().trim())) {
                return true;
            }
        }
        CharSequence evDesc = event.getContentDescription();
        if (evDesc != null) {
            String low = evDesc.toString().toLowerCase(Locale.ROOT).trim();
            return low.equals("send") || low.startsWith("send ");
        }
        return false;
    }

    private String readActiveInputText() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "";
        Queue<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int visited = 0;
        while (!q.isEmpty() && visited < 90) {
            AccessibilityNodeInfo node = q.poll();
            if (node == null) continue;
            visited++;
            CharSequence cls = node.getClassName();
            if (cls != null && cls.toString().contains("EditText") && !node.isPassword() && !isSearchInput(node)) {
                CharSequence txt = node.getText();
                if (txt != null && txt.length() > 0) {
                    return txt.toString().trim();
                }
            }
            int count = node.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch != null) q.add(ch);
            }
        }
        return "";
    }

    private void refreshRecipientIfAvailable(String pkg) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        String found = findRecipientName(root);
        if (found != null && !found.isEmpty()) {
            recipientByPkg.put(pkg, found);
        }
    }

    private String findRecipientName(AccessibilityNodeInfo root) {
        Queue<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int visited = 0;
        String fallbackCandidate = "";

        while (!q.isEmpty() && visited < 90) {
            AccessibilityNodeInfo node = q.poll();
            if (node == null) continue;
            visited++;

            String resId = node.getViewIdResourceName();
            CharSequence textCs = node.getText();
            String text = textCs != null ? textCs.toString().trim() : "";

            if (!text.isEmpty() && text.length() <= 60 && !isIgnoredTitle(text)) {
                if (resId != null) {
                    String lowId = resId.toLowerCase(Locale.ROOT);
                    for (String hint : HEADER_VIEW_ID_HINTS) {
                        if (lowId.contains(hint)) {
                            return text;
                        }
                    }
                }
                if (fallbackCandidate.isEmpty() && visited <= 22) {
                    CharSequence cls = node.getClassName();
                    if (cls != null && cls.toString().contains("TextView")) {
                        fallbackCandidate = text;
                    }
                }
            }

            int count = node.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch != null) q.add(ch);
            }
        }
        return fallbackCandidate;
    }

    private boolean isIgnoredTitle(String s) {
        String low = s.toLowerCase(Locale.ROOT).trim();
        if (IGNORED_TITLES.contains(low)) return true;
        if (low.startsWith("last seen") || low.startsWith("active ") || low.endsWith("subscribers")
                || low.endsWith("members") || low.matches("^\\d{1,2}:\\d{2}.*")) {
            return true;
        }
        return false;
    }

    private String resolveAppName(String pkg) {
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
        } catch (Throwable ignored) {}
        appLabelCache.put(pkg, label);
        return label;
    }

    private void flushOutgoingMessage(String pkg, String text) {
        String clean = text != null ? text.trim() : "";
        if (clean.isEmpty()) return;

        refreshRecipientIfAvailable(pkg);
        String recipient = recipientByPkg.get(pkg);
        if (recipient == null || recipient.trim().isEmpty()) recipient = "Unknown Chat";
        String appName = resolveAppName(pkg);

        long now = System.currentTimeMillis();
        String dedupKey = pkg + "|" + recipient + "|" + clean;
        Long prevMs = lastLoggedMap.get(dedupKey);
        if (prevMs != null && (now - prevMs) < 4000L) {
            return;
        }
        lastLoggedMap.put(dedupKey, now);
        if (lastLoggedMap.size() > 100) {
            lastLoggedMap.clear();
            lastLoggedMap.put(dedupKey, now);
        }

        enqueueSentMessage(this, appName, recipient, clean, now);
    }

    public static void enqueueSentMessage(Context ctx, String appName, String recipient, String text, long tsMs) {
        if (ctx == null || text == null || text.trim().isEmpty()) return;
        synchronized (SENT_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
                JSONArray arr = new JSONArray(prefs.getString(KEY_SENT_MSG_QUEUE, "[]"));
                JSONObject item = new JSONObject();
                item.put("app", appName != null && !appName.isEmpty() ? appName : "App");
                item.put("recipient", recipient != null && !recipient.isEmpty() ? recipient : "Unknown");
                item.put("text", text.trim());
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                item.put("sentAt", sdf.format(new Date(tsMs)));
                arr.put(item);

                while (arr.length() > MAX_QUEUED_SENT) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = 1; i < arr.length(); i++) {
                        trimmed.put(arr.get(i));
                    }
                    arr = trimmed;
                }
                prefs.edit().putString(KEY_SENT_MSG_QUEUE, arr.toString()).commit();
            } catch (Throwable ignored) {}
        }
    }
}
