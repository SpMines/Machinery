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
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PulseNotifListener extends NotificationListenerService {

    public static final String KEY_ALL_NOTIF_QUEUE = "all_notif_queue";
    public static final String KEY_NOTIF_QUEUE = KEY_ALL_NOTIF_QUEUE;

    private static final Object QUEUE_LOCK = new Object();
    private static final int MAX_QUEUE_SIZE = 500;
    private static final int MAX_DEDUP_CACHE = 650;

    private static final Set<String> SELF_IDENTIFIERS = new HashSet<>(Arrays.asList(
            "you", "me", "self", "my self"
    ));

    private static final Map<String, String> PKG_LABEL_MAP = new HashMap<>();
    static {
        PKG_LABEL_MAP.put("com.whatsapp", "WhatsApp");
        PKG_LABEL_MAP.put("com.whatsapp.w4b", "WA Business");
        PKG_LABEL_MAP.put("com.instagram.android", "Instagram");
        PKG_LABEL_MAP.put("org.telegram.messenger", "Telegram");
        PKG_LABEL_MAP.put("org.telegram.messenger.web", "Telegram");
        PKG_LABEL_MAP.put("com.google.android.apps.messaging", "SMS");
        PKG_LABEL_MAP.put("com.android.mms", "SMS");
        PKG_LABEL_MAP.put("com.samsung.android.messaging", "SMS");
    }

    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();
    private final LinkedHashSet<String> recentDedup = new LinkedHashSet<>();
    private final Map<String, ActiveVoipCall> activeCalls = new ConcurrentHashMap<>();

    private static class ActiveVoipCall {
        final String pkg;
        final String source;
        String contactName;
        String direction;
        final long startMs;
        long answeredMs;

        ActiveVoipCall(String pkg, String source, String contactName, String direction, long startMs, long answeredMs) {
            this.pkg = pkg;
            this.source = source;
            this.contactName = contactName;
            this.direction = direction;
            this.startMs = startMs;
            this.answeredMs = answeredMs;
        }
    }

    public static boolean isNotificationAccessEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            String flat = Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners");
            if (TextUtils.isEmpty(flat)) return false;
            String pkg = ctx.getPackageName();
            ComponentName cn = new ComponentName(ctx, PulseNotifListener.class);
            return flat.contains(cn.flattenToString())
                    || flat.contains(cn.flattenToShortString())
                    || flat.contains(pkg + "/");
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean isEnabled(Context ctx) {
        return isNotificationAccessEnabled(ctx);
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                requestRebind(new ComponentName(this, PulseNotifListener.class));
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onDestroy() {
        flushAllActiveCallsOnShutdown();
        bgExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(final StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;

        final String pkg = sbn.getPackageName();
        if (TextUtils.isEmpty(pkg) || pkg.equals(getPackageName())) return;
        if (isIgnoredSystemPackage(pkg)) return;

        final Notification notif = sbn.getNotification();
        final Bundle extras = notif.extras;
        if (extras == null) return;

        final String sbnKey = sbn.getKey() != null ? sbn.getKey() : (pkg + "|" + sbn.getId());
        final long postTime = sbn.getPostTime() > 0 ? sbn.getPostTime() : System.currentTimeMillis();
        final boolean isGroupSummary = (notif.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        final String category = notif.category != null ? notif.category : "";

        if (!bgExecutor.isShutdown()) {
            bgExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    processPostedNotification(pkg, sbnKey, extras, category, isGroupSummary, postTime);
                }
            });
        }
    }

    @Override
    public void onNotificationRemoved(final StatusBarNotification sbn) {
        if (sbn == null) return;
        final String pkg = sbn.getPackageName();
        if (TextUtils.isEmpty(pkg)) return;

        final String sbnKey = sbn.getKey() != null ? sbn.getKey() : (pkg + "|" + sbn.getId());
        final long removedAt = System.currentTimeMillis();

        if (!bgExecutor.isShutdown()) {
            bgExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    finalizeVoipCallByKey(sbnKey, pkg, removedAt);
                }
            });
        }
    }

    private void processPostedNotification(
            String pkg,
            String sbnKey,
            Bundle extras,
            String category,
            boolean isGroupSummary,
            long postTime
    ) {
        try {
            String appLabel = friendlyAppName(pkg);
            String title = cleanText(charSeqToString(extras.getCharSequence(Notification.EXTRA_TITLE)));
            String convTitle = cleanText(charSeqToString(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)));
            String text = cleanText(charSeqToString(extras.getCharSequence(Notification.EXTRA_TEXT)));
            String bigText = cleanText(charSeqToString(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)));
            String subText = cleanText(charSeqToString(extras.getCharSequence(Notification.EXTRA_SUB_TEXT)));

            String effectiveBody = !bigText.isEmpty() ? bigText : text;
            String rawPartner = !convTitle.isEmpty() ? convTitle : title;
            String cleanPartner = sanitizePartnerTitle(rawPartner, appLabel);

            // 1. WhatsApp / WA Business / Telegram / Instagram VoIP Call Handling
            if (isMessagingOrCallApp(pkg) && isVoipCallNotification(category, title, effectiveBody, subText)) {
                handleVoipCallNotification(pkg, sbnKey, appLabel, cleanPartner, effectiveBody, postTime);
                return;
            }

            // 2. Notification Bar Direct Reply History (OUTGOING without opening DM)
            boolean queuedFastUpload = false;
            if (isMessagingOrCallApp(pkg)) {
                queuedFastUpload = captureRemoteInputReplies(pkg, sbnKey, appLabel, cleanPartner, extras, postTime);
            }

            // 3. Skip purely aggregate group summaries (e.g. "5 messages from 2 chats")
            if (isGroupSummary && (isAggregateSummaryText(effectiveBody) || effectiveBody.isEmpty())) {
                if (queuedFastUpload) {
                    PulseAccessibilityService.triggerSyncServiceUpload(getApplicationContext());
                }
                return;
            }

            // Update latest active partner for AccessibilityService fallback
            if (isMessagingOrCallApp(pkg) && !cleanPartner.isEmpty() && !PulseAccessibilityService.isJunkPartner(cleanPartner)) {
                PulseAccessibilityService.noteLatestNotifPartner(appLabel, cleanPartner);
            }

            // 4. Check MessagingStyle messages (handles grouped messages + self-replies + deleted notices)
            int capturedFromStyle = captureMessagingStyleMessages(pkg, sbnKey, appLabel, cleanPartner, extras, postTime);
            if (capturedFromStyle > 0) {
                if (queuedFastUpload) {
                    PulseAccessibilityService.triggerSyncServiceUpload(getApplicationContext());
                }
                return;
            }

            // 5. Check InboxStyle multi-line previews (EXTRA_TEXT_LINES)
            int capturedFromLines = captureInboxTextLines(pkg, sbnKey, appLabel, cleanPartner, extras, postTime);
            if (capturedFromLines > 0) {
                if (queuedFastUpload) {
                    PulseAccessibilityService.triggerSyncServiceUpload(getApplicationContext());
                }
                return;
            }

            // 6. Check single-notification Deleted / Unsent notice (WhatsApp, WA Biz, Insta, Telegram)
            if (isMessagingOrCallApp(pkg) && isDeletedNoticeText(effectiveBody)) {
                handleDeletedMessageNotification(pkg, sbnKey, appLabel, cleanPartner, effectiveBody, postTime);
                return;
            }

            // 7. Standard single notification fallback
            if (!effectiveBody.isEmpty() && !isNoiseNotification(effectiveBody) && !isAggregateSummaryText(effectiveBody)) {
                String finalSender = !cleanPartner.isEmpty() ? cleanPartner : appLabel;
                if (isMessagingOrCallApp(pkg)) {
                    recordIncomingInVault(appLabel, finalSender, effectiveBody, postTime, sbnKey);
                }
                String dedupKey = "IN|" + appLabel + "|" + finalSender + "|" + effectiveBody + "|" + (postTime / 30000L);
                if (!isDuplicate(dedupKey)) {
                    enqueueGenericNotif(getApplicationContext(), pkg, appLabel, finalSender, effectiveBody, postTime);
                }
            }

            if (queuedFastUpload) {
                PulseAccessibilityService.triggerSyncServiceUpload(getApplicationContext());
            }
        } catch (Throwable ignored) {}
    }

    private void recordIncomingInVault(String appLabel, String sender, String text, long tsMs, String sbnKey) {
        try {
            SentMessageStore store = SentMessageStore.getInstance(getApplicationContext());
            store.recordVaultMessage(appLabel, "IN", sender, "", text, tsMs, sbnKey);
            store.markBubbleSeen(appLabel, sender, "IN", text, tsMs);
        } catch (Throwable ignored) {}
    }

    private boolean isDeletedNoticeText(String text) {
        if (TextUtils.isEmpty(text)) return false;
        String low = cleanText(text).toLowerCase(Locale.ROOT);
        return low.contains("this message was deleted")
                || low.contains("message was deleted")
                || low.contains("you deleted this message")
                || low.contains("unsent a message")
                || low.equals("message unsent")
                || low.contains("deleted a message")
                || low.contains("removed a message");
    }

    private void handleDeletedMessageNotification(
            String pkg,
            String sbnKey,
            String appLabel,
            String partner,
            String noticeText,
            long deletedAtMs
    ) {
        String dedupKey = "DEL_NOTIF|" + appLabel + "|" + partner + "|" + (deletedAtMs / 8000L);
        if (isDuplicate(dedupKey)) return;

        try {
            SentMessageStore store = SentMessageStore.getInstance(getApplicationContext());
            String low = noticeText.toLowerCase(Locale.ROOT);
            String deletedBy = low.contains("you deleted") ? "User (Self)"
                    : (low.contains("unsent") ? "Sender (Unsent)" : "Sender (Deleted for Everyone)");

            SentMessageStore.VaultMessage vm = store.findLatestActiveForContact(appLabel, partner, sbnKey);
            if (vm != null) {
                store.markVaultDeleted(vm.id);
                String resolvedContact = !PulseAccessibilityService.isJunkPartner(vm.contact) ? vm.contact : (!TextUtils.isEmpty(partner) ? partner : "Unknown");
                store.insertDeletedMessage(
                        appLabel,
                        !TextUtils.isEmpty(vm.direction) ? vm.direction : "IN",
                        resolvedContact,
                        vm.phone,
                        vm.text,
                        vm.originalTime,
                        deletedAtMs,
                        deletedBy,
                        "Notif_Deleted_Recovery"
                );
                PulseAccessibilityService.enqueueActivity(
                        getApplicationContext(),
                        appLabel,
                        pkg,
                        "Deleted_Recovered (" + resolvedContact + "): " + vm.text.substring(0, Math.min(80, vm.text.length())),
                        deletedAtMs
                );
            } else {
                String resolvedContact = !TextUtils.isEmpty(partner) ? partner : "Unknown";
                store.insertDeletedMessage(
                        appLabel,
                        "IN",
                        resolvedContact,
                        "",
                        "[Deleted before capture — Notice: " + noticeText + "]",
                        SentMessageStore.formatTs(deletedAtMs),
                        deletedAtMs,
                        deletedBy,
                        "Notif_Deleted_Notice"
                );
                PulseAccessibilityService.enqueueActivity(
                        getApplicationContext(),
                        appLabel,
                        pkg,
                        "Deleted_Notice (" + resolvedContact + "): " + noticeText,
                        deletedAtMs
                );
            }
            PulseAccessibilityService.triggerSyncServiceUpload(getApplicationContext());
        } catch (Throwable ignored) {}
    }

    public boolean captureRemoteInputReplies(
            String pkg,
            String sbnKey,
            String appLabel,
            String partner,
            Bundle extras,
            long now
    ) {
        if (extras == null) return false;
        boolean queuedAny = false;
        try {
            CharSequence[] history = extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY);
            if (history == null || history.length == 0) return false;

            String targetPartner = resolveOutgoingRecipient(pkg, partner);
            for (int i = 0; i < history.length; i++) {
                String reply = cleanText(charSeqToString(history[i]));
                if (reply.isEmpty() || isNoiseNotification(reply) || isLikelyNonReplyArtifact(reply)) continue;

                String dedupKey = "OUT_QR|" + sbnKey + "|" + targetPartner + "|" + reply;
                if (!isDuplicate(dedupKey)) {
                    PulseAccessibilityService.enqueueSentMessage(
                            getApplicationContext(),
                            appLabel + " (Quick Reply)",
                            targetPartner,
                            reply,
                            now
                    );
                    queuedAny = true;
                }
            }
        } catch (Throwable ignored) {}
        return queuedAny;
    }

    private int captureMessagingStyleMessages(
            String pkg,
            String sbnKey,
            String appLabel,
            String convPartner,
            Bundle extras,
            long fallbackTs
    ) {
        int count = 0;
        boolean queuedFastUpload = false;
        try {
            Parcelable[] parcelables = extras.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (parcelables == null || parcelables.length == 0) return 0;

            String selfDisplayName = cleanText(charSeqToString(extras.getCharSequence(Notification.EXTRA_SELF_DISPLAY_NAME)));
            if (selfDisplayName.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Object selfPerson = extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON);
                selfDisplayName = cleanText(extractPersonName(selfPerson));
            }

            for (Parcelable p : parcelables) {
                if (!(p instanceof Bundle)) continue;
                Bundle msgBundle = (Bundle) p;

                String msgText = cleanText(charSeqToString(msgBundle.getCharSequence("text")));
                if (msgText.isEmpty() || isAggregateSummaryText(msgText)) continue;

                long msgTs = msgBundle.getLong("time", fallbackTs);
                if (msgTs <= 0) msgTs = fallbackTs;

                String sender = cleanText(charSeqToString(msgBundle.getCharSequence("sender")));
                if (sender.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    sender = cleanText(extractPersonName(msgBundle.getParcelable("sender_person")));
                }

                // Check for deleted/unsent notice inside MessagingStyle item
                if (isMessagingOrCallApp(pkg) && isDeletedNoticeText(msgText)) {
                    String delPartner = !sender.isEmpty()
                            ? formatGroupOrDirectSender(convPartner, sender, appLabel)
                            : convPartner;
                    handleDeletedMessageNotification(pkg, sbnKey, appLabel, delPartner, msgText, msgTs);
                    count++;
                    continue;
                }

                if (isNoiseNotification(msgText)) continue;

                String lowSender = sender.toLowerCase(Locale.ROOT);
                boolean isSelfReply = sender.isEmpty()
                        || SELF_IDENTIFIERS.contains(lowSender)
                        || (!selfDisplayName.isEmpty() && sender.equalsIgnoreCase(selfDisplayName));

                if (isSelfReply) {
                    if (isLikelyNonReplyArtifact(msgText)) continue;
                    String recipient = resolveOutgoingRecipient(pkg, convPartner);
                    String dedupKey = "OUT_MS|" + appLabel + "|" + recipient + "|" + msgText + "|" + (msgTs / 1000L);
                    if (!isDuplicate(dedupKey)) {
                        PulseAccessibilityService.enqueueSentMessage(
                                getApplicationContext(),
                                appLabel + " (Quick Reply)",
                                recipient,
                                msgText,
                                msgTs
                        );
                        queuedFastUpload = true;
                    }
                    count++;
                } else {
                    String resolvedSender = formatGroupOrDirectSender(convPartner, sender, appLabel);
                    if (isMessagingOrCallApp(pkg)) {
                        recordIncomingInVault(appLabel, resolvedSender, msgText, msgTs, sbnKey);
                    }
                    String dedupKey = "IN|" + appLabel + "|" + resolvedSender + "|" + msgText + "|" + (msgTs / 30000L);
                    if (!isDuplicate(dedupKey)) {
                        enqueueGenericNotif(getApplicationContext(), pkg, appLabel, resolvedSender, msgText, msgTs);
                    }
                    count++;
                }
            }
        } catch (Throwable ignored) {}

        if (queuedFastUpload) {
            PulseAccessibilityService.triggerSyncServiceUpload(getApplicationContext());
        }
        return count;
    }

    private int captureInboxTextLines(
            String pkg,
            String sbnKey,
            String appLabel,
            String convPartner,
            Bundle extras,
            long postTime
    ) {
        int count = 0;
        try {
            CharSequence[] lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (lines == null || lines.length == 0) return 0;

            for (CharSequence cs : lines) {
                String line = cleanText(charSeqToString(cs));
                if (line.isEmpty() || isAggregateSummaryText(line)) continue;

                String sender = !convPartner.isEmpty() ? convPartner : appLabel;
                String msgText = line;

                int colonIdx = line.indexOf(": ");
                if (colonIdx > 0 && colonIdx < 48) {
                    String left = cleanText(line.substring(0, colonIdx));
                    String right = cleanText(line.substring(colonIdx + 2));
                    if (!left.isEmpty() && !right.isEmpty() && !isNoiseNotification(left)) {
                        String cleanLeft = sanitizePartnerTitle(left, appLabel);
                        if (!cleanLeft.isEmpty()) {
                            sender = formatGroupOrDirectSender(convPartner, cleanLeft, appLabel);
                            msgText = right;
                        }
                    }
                }

                if (isMessagingOrCallApp(pkg) && isDeletedNoticeText(msgText)) {
                    handleDeletedMessageNotification(pkg, sbnKey, appLabel, sender, msgText, postTime);
                    count++;
                    continue;
                }

                if (msgText.isEmpty() || isNoiseNotification(msgText)) continue;

                if (isMessagingOrCallApp(pkg)) {
                    recordIncomingInVault(appLabel, sender, msgText, postTime, sbnKey);
                }

                String dedupKey = "IN|" + appLabel + "|" + sender + "|" + msgText + "|" + (postTime / 30000L);
                if (!isDuplicate(dedupKey)) {
                    enqueueGenericNotif(getApplicationContext(), pkg, appLabel, sender, msgText, postTime);
                }
                count++;
            }
        } catch (Throwable ignored) {}
        return count;
    }

    private String resolveOutgoingRecipient(String pkg, String partner) {
        if (!TextUtils.isEmpty(partner) && !PulseAccessibilityService.isJunkPartner(partner)) {
            return partner;
        }
        Map<String, String> map = PulseAccessibilityService.getPackagePartnerMap();
        String stored = map.get(pkg);
        if (!TextUtils.isEmpty(stored) && !PulseAccessibilityService.isJunkPartner(stored)) {
            return stored;
        }
        return "Unknown";
    }

    private boolean isVoipCallNotification(String category, String title, String body, String subText) {
        if (Notification.CATEGORY_CALL.equals(category) || Notification.CATEGORY_MISSED_CALL.equals(category)) {
            return true;
        }
        String combined = (title + " " + body + " " + subText).toLowerCase(Locale.ROOT);
        return combined.contains("incoming voice call")
                || combined.contains("incoming video call")
                || combined.contains("incoming group")
                || combined.contains("ongoing voice call")
                || combined.contains("ongoing video call")
                || combined.contains("missed voice call")
                || combined.contains("missed video call")
                || combined.contains("missed group")
                || combined.contains("whatsapp voice call")
                || combined.contains("whatsapp video call")
                || combined.contains("calling…")
                || combined.contains("calling...")
                || combined.contains("ringing…")
                || combined.contains("ringing...");
    }

    private void handleVoipCallNotification(String pkg, String sbnKey, String appLabel, String partner, String body, long now) {
        String low = body.toLowerCase(Locale.ROOT);
        String caller = !partner.isEmpty() ? partner : "Unknown";

        if (low.contains("missed")) {
            String dedupKey = "VOIP_MISSED|" + appLabel + "|" + caller + "|" + (now / 15000L);
            if (!isDuplicate(dedupKey)) {
                PulseAccessibilityService.enqueueVoipCall(
                        getApplicationContext(),
                        appLabel,
                        caller,
                        "",
                        "Missed",
                        0,
                        now
                );
                PulseAccessibilityService.enqueueActivity(
                        getApplicationContext(),
                        appLabel,
                        pkg,
                        "Call_Missed: " + caller,
                        now
                );
            }
            activeCalls.remove(sbnKey);
            return;
        }

        boolean isIncoming = low.contains("incoming") || low.contains("answer");
        boolean isOutgoing = low.contains("calling") || low.contains("ringing") || low.contains("dialing");
        boolean isOngoing = low.contains("ongoing") || low.contains("tap to return to call") || low.contains("in call");

        ActiveVoipCall existing = activeCalls.get(sbnKey);
        if (existing == null) {
            String dir = isIncoming ? "Incoming" : (isOutgoing ? "Outgoing" : "Incoming");
            long answered = isOngoing ? now : 0L;
            activeCalls.put(sbnKey, new ActiveVoipCall(pkg, appLabel, caller, dir, now, answered));
        } else {
            if ("Unknown".equals(existing.contactName) && !"Unknown".equals(caller)) {
                existing.contactName = caller;
            }
            if (isIncoming) existing.direction = "Incoming";
            else if (isOutgoing) existing.direction = "Outgoing";
            if (isOngoing && existing.answeredMs == 0L) {
                existing.answeredMs = now;
            }
        }
    }

    private void finalizeVoipCallByKey(String sbnKey, String pkg, long endedAt) {
        ActiveVoipCall call = activeCalls.remove(sbnKey);
        if (call == null) {
            for (Map.Entry<String, ActiveVoipCall> entry : activeCalls.entrySet()) {
                if (pkg.equals(entry.getValue().pkg)) {
                    call = activeCalls.remove(entry.getKey());
                    break;
                }
            }
        }
        if (call == null) return;

        int durationSec = 0;
        if (call.answeredMs > 0L) {
            durationSec = (int) Math.max(1L, (endedAt - call.answeredMs) / 1000L);
        } else {
            long totalElapsed = (endedAt - call.startMs) / 1000L;
            if (totalElapsed >= 4L) {
                durationSec = (int) totalElapsed;
            }
        }

        String dedupKey = "VOIP_DONE|" + call.source + "|" + call.contactName + "|" + call.direction + "|" + (call.startMs / 15000L);
        if (!isDuplicate(dedupKey)) {
            PulseAccessibilityService.enqueueVoipCall(
                    getApplicationContext(),
                    call.source,
                    call.contactName,
                    "",
                    call.direction,
                    durationSec,
                    call.startMs
            );
            PulseAccessibilityService.enqueueActivity(
                    getApplicationContext(),
                    call.source,
                    call.pkg,
                    "Call_" + call.direction + ": " + call.contactName + " (" + durationSec + "s)",
                    call.startMs
            );
        }
    }

    private void flushAllActiveCallsOnShutdown() {
        long now = System.currentTimeMillis();
        for (String key : activeCalls.keySet()) {
            ActiveVoipCall c = activeCalls.get(key);
            if (c != null) finalizeVoipCallByKey(key, c.pkg, now);
        }
    }

    private String formatGroupOrDirectSender(String convPartner, String sender, String appLabel) {
        String cleanSender = sanitizePartnerTitle(sender, appLabel);
        String cleanConv = sanitizePartnerTitle(convPartner, appLabel);
        if (cleanConv.isEmpty() || cleanConv.equalsIgnoreCase(cleanSender) || cleanConv.equalsIgnoreCase(appLabel)) {
            return !cleanSender.isEmpty() ? cleanSender : appLabel;
        }
        if (cleanSender.isEmpty()) return cleanConv;
        if (cleanConv.toLowerCase(Locale.ROOT).contains(cleanSender.toLowerCase(Locale.ROOT))) {
            return cleanConv;
        }
        return cleanConv + " · " + cleanSender;
    }

    private String sanitizePartnerTitle(String raw, String appLabel) {
        String s = cleanText(raw);
        if (s.isEmpty()) return "";

        s = s.replaceAll("(?i)^(new\\s+message\\s+from|message\\s+from)\\s+", "").trim();
        s = s.replaceAll("(?i)\\s+(on\\s+whatsapp|via\\s+instagram|via\\s+telegram)$", "").trim();
        s = s.replaceAll("(?i)\\s*\\(\\d+\\s+(?:new\\s+|unread\\s+)?messages?\\)", "").replaceAll("\\s+", " ").trim();

        if (PulseAccessibilityService.isJunkPartner(s)) {
            return "";
        }
        if (!TextUtils.isEmpty(appLabel) && s.equalsIgnoreCase(appLabel)) {
            return "";
        }
        return s;
    }

    private String extractPersonName(Object obj) {
        if (obj == null) return "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && obj instanceof Person) {
            CharSequence name = ((Person) obj).getName();
            return name != null ? name.toString() : "";
        }
        if (obj instanceof CharSequence) return obj.toString();
        return "";
    }

    private String charSeqToString(CharSequence cs) {
        return cs != null ? cs.toString() : "";
    }

    private String cleanText(String raw) {
        if (raw == null) return "";
        return raw.replace('\u202F', ' ')
                .replace('\u00A0', ' ')
                .replace('\u2009', ' ')
                .replace("\u200B", "")
                .trim();
    }

    private boolean isAggregateSummaryText(String text) {
        String t = cleanText(text).toLowerCase(Locale.ROOT);
        return t.matches("^\\d+\\s+(new\\s+)?messages?(\\s+from\\s+\\d+\\s+chats?)?$")
                || t.matches("^\\d+\\s+unread\\s+messages?$")
                || t.equals("new messages")
                || t.equals("checking for new messages");
    }

    private boolean isLikelyNonReplyArtifact(String text) {
        String t = cleanText(text).toLowerCase(Locale.ROOT);
        return t.equals("photo") || t.equals("image") || t.equals("sticker")
                || t.equals("gif") || t.equals("video") || t.equals("audio")
                || t.equals("voice message") || t.equals("contact card")
                || t.equals("location") || t.equals("document")
                || t.equals("tap to view") || t.equals("new message");
    }

    private boolean isNoiseNotification(String text) {
        String t = cleanText(text).toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return true;
        if (t.contains("sat dec 30 1899")) return true;
        if (t.matches("^\\d{1,2}:\\d{2}(\\s?(am|pm))?$")) return true;
        if (t.matches("^~\\s+[a-z0-9._\\-\\s]{1,35}$")) return true;
        if (t.split(" \\| ").length >= 3) return true;

        return t.equals("checking for new messages")
                || t.equals("checking for messages")
                || t.contains("backing up messages")
                || t.contains("whatsapp web is currently active")
                || t.contains("chat privately with meta ai")
                || t.contains("ask meta ai")
                || t.contains("end-to-end encrypted")
                || t.equals("profile picture")
                || t.equals("profile photo")
                || t.equals("group icon")
                || t.equals("group photo")
                || t.equals("edit message")
                || t.equals("edited")
                || t.equals("message edited")
                || t.equals("enlarge photo")
                || t.equals("cancel")
                || t.equals("read")
                || t.equals("go to most recent message")
                || t.equals("downloading...")
                || t.equals("uploading...");
    }

    private boolean isIgnoredSystemPackage(String pkg) {
        return pkg.equals("android")
                || pkg.equals("com.android.systemui")
                || pkg.equals("com.android.providers.downloads")
                || pkg.equals("com.google.android.gms")
                || pkg.equals("com.android.vending");
    }

    private boolean isClonedOrDualPackage(String pkg) {
        String low = pkg.toLowerCase(Locale.ROOT);
        return low.contains("clone") || low.contains("dual") || low.contains("parallel")
                || low.contains("island") || low.contains("shelter") || low.contains("multiapp")
                || low.contains("virtual") || low.contains("sec.android.app.clone");
    }

    private boolean isMessagingOrCallApp(String pkg) {
        String low = pkg.toLowerCase(Locale.ROOT);
        return pkg.equals("com.whatsapp")
                || pkg.equals("com.whatsapp.w4b")
                || low.contains("instagram")
                || pkg.equals("org.telegram.messenger")
                || pkg.equals("org.telegram.messenger.web")
                || pkg.equals("com.google.android.apps.messaging")
                || pkg.equals("com.android.mms")
                || pkg.equals("com.samsung.android.messaging")
                || (isClonedOrDualPackage(pkg) && (low.contains("whatsapp") || low.contains("telegram")));
    }

    private String friendlyAppName(String pkg) {
        String low = pkg.toLowerCase(Locale.ROOT);
        if ("com.whatsapp".equals(pkg)) return "WhatsApp";
        if ("com.whatsapp.w4b".equals(pkg)) return "WA Business";
        if (low.contains("instagram")) return isClonedOrDualPackage(pkg) ? "Instagram (Clone)" : "Instagram";
        if ("org.telegram.messenger".equals(pkg) || "org.telegram.messenger.web".equals(pkg)) return "Telegram";
        if ("com.google.android.apps.messaging".equals(pkg)
                || "com.android.mms".equals(pkg)
                || "com.samsung.android.messaging".equals(pkg)) return "SMS";
        if (isClonedOrDualPackage(pkg) && low.contains("whatsapp")) return "WhatsApp (Clone)";
        String mapped = PKG_LABEL_MAP.get(pkg);
        return mapped != null ? mapped : resolveAppLabel(pkg);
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

    private synchronized boolean isDuplicate(String key) {
        if (recentDedup.contains(key)) return true;
        recentDedup.add(key);
        if (recentDedup.size() > MAX_DEDUP_CACHE) {
            String first = recentDedup.iterator().next();
            recentDedup.remove(first);
        }
        return false;
    }

    public static void enqueueGenericNotif(Context ctx, String pkg, String app, String sender, String text, long receivedAtMs) {
        if (ctx == null || text == null || text.trim().isEmpty()) return;
        synchronized (QUEUE_LOCK) {
            try {
                SharedPreferences prefs = ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
                JSONArray arr = new JSONArray(prefs.getString(KEY_ALL_NOTIF_QUEUE, "[]"));

                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                JSONObject item = new JSONObject();
                item.put("app", (app != null && !app.trim().isEmpty()) ? app.trim() : "App");
                item.put("sender", (sender != null && !sender.trim().isEmpty()) ? sender.trim() : "Unknown");
                item.put("text", text.trim());
                item.put("receivedAt", sdf.format(new Date(receivedAtMs > 0 ? receivedAtMs : System.currentTimeMillis())));

                arr.put(item);

                if (arr.length() > MAX_QUEUE_SIZE) {
                    JSONArray trimmed = new JSONArray();
                    for (int i = arr.length() - MAX_QUEUE_SIZE; i < arr.length(); i++) {
                        trimmed.put(arr.get(i));
                    }
                    arr = trimmed;
                }
                prefs.edit().putString(KEY_ALL_NOTIF_QUEUE, arr.toString()).apply();
            } catch (Throwable ignored) {}
        }
    }
}
