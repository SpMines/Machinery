package com.pulse.tracker;

import android.Manifest;
import android.app.AlarmManager;
import android.app.AppOpsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.util.Locale;

public class OemPermissionHelper {

    private static final String EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key";
    private static final String EXTRA_SHOW_FRAGMENT_ARGUMENTS = ":settings:show_fragment_args";

    public static String detectOemGroup() {
        String m = (Build.MANUFACTURER != null ? Build.MANUFACTURER : "").toLowerCase(Locale.ROOT);
        String b = (Build.BRAND != null ? Build.BRAND : "").toLowerCase(Locale.ROOT);
        String combined = m + " " + b;

        if (combined.contains("samsung")) return "SAMSUNG";
        if (combined.contains("xiaomi") || combined.contains("redmi") || combined.contains("poco")) return "XIAOMI_POCO";
        if (combined.contains("realme")) return "REALME";
        if (combined.contains("oppo") || combined.contains("oneplus")) return "OPPO_ONEPLUS";
        if (combined.contains("vivo") || combined.contains("iqoo")) return "VIVO_IQOO";
        if (combined.contains("nothing") || combined.contains("cmf")) return "NOTHING";
        return "ANDROID";
    }

    public static String getDeviceLabel() {
        String brand = Build.MANUFACTURER != null ? Build.MANUFACTURER : "Android";
        if (brand.length() > 1) {
            brand = brand.substring(0, 1).toUpperCase(Locale.ROOT) + brand.substring(1);
        }
        String rel = Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : String.valueOf(Build.VERSION.SDK_INT);
        return brand + " · Android " + rel + " (API " + Build.VERSION.SDK_INT + ")";
    }

    public static String getRestrictedUnlockGuide() {
        String oem = detectOemGroup();
        int sdk = Build.VERSION.SDK_INT;

        if (sdk < 33) {
            return "Android 12 or lower: Restricted block nahi hai. Seedha permissions ON karein.";
        }

        boolean is15Plus = sdk >= 35;

        if ("SAMSUNG".equals(oem)) {
            return is15Plus
                    ? "Samsung (Android 15/16): App Info me niche scroll karein (ya top-right 3 dots ⋮) -> 'Allow restricted settings' ON karein -> Back aayein."
                    : "Samsung (Android 13/14): App Info me top-right 3 dots (⋮) -> 'Allow restricted settings' ON karein -> Back aayein.";
        }
        if ("XIAOMI_POCO".equals(oem)) {
            return "Poco / Xiaomi (MIUI/HyperOS): App Info me niche scroll karein -> 'Allow restricted settings' ON karein (PIN dalein agar maange) -> Back aayein.";
        }
        if ("REALME".equals(oem) || "OPPO_ONEPLUS".equals(oem)) {
            return "Realme / Oppo / OnePlus: App Info me top-right 3 dots (⋮) ya niche 'Allow restricted settings' ON karein -> Back aayein.";
        }
        if ("VIVO_IQOO".equals(oem)) {
            return "Vivo / iQOO: App Info me top-right 3 dots (⋮) ya bottom toggle -> 'Allow restricted settings' ON karein -> Back aayein.";
        }
        if ("NOTHING".equals(oem)) {
            return is15Plus
                    ? "Nothing OS (Android 15/16): App Info me sabse niche 'Allow restricted settings' ON karein -> Back aayein."
                    : "Nothing OS (Android 13/14): App Info me top-right 3 dots (⋮) -> 'Allow restricted settings' ON karein -> Back aayein.";
        }

        return is15Plus
                ? "Android 15/16: App Info me niche 'Allow restricted settings' (ya top-right 3 dots ⋮) ON karein -> Back aayein."
                : "Android 13/14: App Info me top-right 3 dots (⋮) -> 'Allow restricted settings' ON karein -> Back aayein.";
    }

    private static void attachHighlightKey(Intent intent, String key) {
        if (intent == null || key == null || key.isEmpty()) return;
        Bundle bundle = new Bundle();
        bundle.putString(EXTRA_FRAGMENT_ARG_KEY, key);
        intent.putExtra(EXTRA_FRAGMENT_ARG_KEY, key);
        intent.putExtra(EXTRA_SHOW_FRAGMENT_ARGUMENTS, bundle);
    }

    private static void showHintToast(Context ctx, String msg) {
        if (ctx == null || msg == null || msg.isEmpty()) return;
        try {
            Toast.makeText(ctx.getApplicationContext(), msg, Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {}
    }

    public static boolean hasRuntimePerms(Context ctx) {
        String[] perms = new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.READ_SMS
        };
        for (String p : perms) {
            if (ContextCompat.checkSelfPermission(ctx, p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    public static boolean hasSmsAccess(Context ctx) {
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasNotifAccess(Context ctx) {
        try {
            String enabled = Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners");
            return enabled != null && enabled.contains(ctx.getPackageName());
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean hasAccessibilityAccess(Context ctx) {
        return PulseAccessibilityService.isAccessibilityEnabled(ctx);
    }

    public static boolean hasUsageAccess(Context ctx) {
        try {
            AppOpsManager appOps = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            if (appOps == null) return false;
            int mode;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mode = appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.getPackageName());
            } else {
                mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.getPackageName());
            }
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean hasBatteryUnrestricted(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Throwable e) {
            return false;
        }
    }

    public static boolean hasExactAlarmAccess(Context ctx) {
        if (Build.VERSION.SDK_INT < 31) return true;
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        } catch (Throwable e) {
            return true;
        }
    }

    public static boolean hasAllCoreSpecialPerms(Context ctx) {
        return hasNotifAccess(ctx) && hasAccessibilityAccess(ctx) && hasUsageAccess(ctx) && hasBatteryUnrestricted(ctx);
    }

    public static JSONObject buildStatusJson(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            boolean runtime = hasRuntimePerms(ctx);
            boolean sms = hasSmsAccess(ctx);
            boolean notif = hasNotifAccess(ctx);
            boolean a11y = hasAccessibilityAccess(ctx);
            boolean usage = hasUsageAccess(ctx);
            boolean battery = hasBatteryUnrestricted(ctx);
            boolean alarm = hasExactAlarmAccess(ctx);

            o.put("ok", true);
            o.put("runtime", runtime);
            o.put("sms", sms);
            o.put("notif", notif);
            o.put("accessibility", a11y);
            o.put("usage", usage);
            o.put("battery", battery);
            o.put("alarm", alarm);
            o.put("allGranted", runtime && notif && a11y && usage && battery && alarm);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("oem", detectOemGroup());
            o.put("brand", Build.MANUFACTURER != null ? Build.MANUFACTURER : "Android");
            o.put("deviceLabel", getDeviceLabel());
            o.put("restrictedGuide", getRestrictedUnlockGuide());
        } catch (Throwable ignored) {}
        return o;
    }

    public static boolean tryLaunch(Context ctx, Intent intent) {
        if (ctx == null || intent == null) return false;
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Intent buildAppInfoIntent(Context ctx, boolean highlightRestricted) {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        i.setData(Uri.parse("package:" + ctx.getPackageName()));
        if (highlightRestricted) {
            attachHighlightKey(i, "restricted_settings");
        }
        return i;
    }

    public static void openRestrictedUnlockPage(Context ctx) {
        showHintToast(ctx, getRestrictedUnlockGuide());
        if (tryLaunch(ctx, buildAppInfoIntent(ctx, true))) return;
        if (tryLaunch(ctx, buildAppInfoIntent(ctx, false))) return;
        tryLaunch(ctx, new Intent(Settings.ACTION_SETTINGS));
    }

    public static void openAppInfo(Context ctx) {
        if (tryLaunch(ctx, buildAppInfoIntent(ctx, false))) return;
        tryLaunch(ctx, new Intent(Settings.ACTION_SETTINGS));
    }

    // 1. Direct to Pulse's EXACT Notification Access toggle page (no manual search)
    public static void openNotificationAccess(Context ctx) {
        String flatComponent = new ComponentName(ctx, PulseNotifListener.class).flattenToString();
        showHintToast(ctx, "Allow 'Pulse Notifications' toggle (disabled ho to 1 baar tap karke Back aayein)");

        if (Build.VERSION.SDK_INT >= 30) {
            Intent detail = new Intent("android.settings.NOTIFICATION_LISTENER_DETAIL_SETTINGS");
            detail.putExtra("android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME", flatComponent);
            attachHighlightKey(detail, flatComponent);
            if (tryLaunch(ctx, detail)) return;
        }

        Intent listIntent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
        attachHighlightKey(listIntent, flatComponent);
        if (tryLaunch(ctx, listIntent)) return;

        openAppInfo(ctx);
    }

    // 2. Direct to Accessibility with Pulse Sync Helper auto-highlighted
    public static void openAccessibility(Context ctx) {
        String flatComponent = new ComponentName(ctx, PulseAccessibilityService.class).flattenToString();
        showHintToast(ctx, "Installed Apps -> 'Pulse Sync Helper' ON karein (disabled ho to 1 tap karke Back aayein)");

        Intent directHighlight = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        attachHighlightKey(directHighlight, flatComponent);
        if (tryLaunch(ctx, directHighlight)) return;

        if (tryLaunch(ctx, new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))) return;
        openAppInfo(ctx);
    }

    // 3. Direct to Pulse's EXACT Usage Access toggle page (no manual search)
    public static void openUsageAccess(Context ctx) {
        showHintToast(ctx, "'Permit usage access' ON karein -> Back aayein");

        Intent direct = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
        direct.setData(Uri.parse("package:" + ctx.getPackageName()));
        attachHighlightKey(direct, ctx.getPackageName());
        if (tryLaunch(ctx, direct)) return;

        Intent list = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
        attachHighlightKey(list, ctx.getPackageName());
        if (tryLaunch(ctx, list)) return;

        openAppInfo(ctx);
    }

    // 4. Direct 1-Tap Battery Unrestricted System Popup
    public static void openBatteryUnrestricted(Context ctx) {
        Uri pkgUri = Uri.parse("package:" + ctx.getPackageName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !hasBatteryUnrestricted(ctx)) {
            Intent req = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            req.setData(pkgUri);
            if (tryLaunch(ctx, req)) return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent list = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            attachHighlightKey(list, ctx.getPackageName());
            if (tryLaunch(ctx, list)) return;
        }
        openOemAutostart(ctx);
    }

    // 5. Direct to Brand Auto-Start / Background Lock screen (Samsung, Poco, Realme, Oppo, Vivo, Nothing)
    public static void openOemAutostart(Context ctx) {
        showHintToast(ctx, "Pulse ke liye Auto-Start / Unrestricted background ON karein");
        Intent[] oemIntents = new Intent[]{
                new Intent().setComponent(new ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                new Intent().setComponent(new ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")),
                new Intent().setComponent(new ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
                new Intent().setComponent(new ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
                new Intent().setComponent(new ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")),
                new Intent().setComponent(new ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")),
                new Intent().setComponent(new ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")),
                new Intent().setComponent(new ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")),
                new Intent().setComponent(new ComponentName("com.samsung.android.sm", "com.samsung.android.sm.battery.ui.BatteryActivity"))
        };
        for (Intent intent : oemIntents) {
            if (tryLaunch(ctx, intent)) return;
        }
        openAppInfo(ctx);
    }

    // 6. Direct to Pulse's EXACT Alarms & Reminders toggle page
    public static void openExactAlarm(Context ctx) {
        showHintToast(ctx, "'Allow setting alarms and reminders' ON karein");
        if (Build.VERSION.SDK_INT >= 31) {
            Intent alarmIntent = new Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM");
            alarmIntent.setData(Uri.parse("package:" + ctx.getPackageName()));
            if (tryLaunch(ctx, alarmIntent)) return;
            if (tryLaunch(ctx, new Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM"))) return;
        }
        openAppInfo(ctx);
    }
}
