package com.pulse.tracker;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Dedicated Android 15 (API 35) & Android 16 (API 36) Enhanced Confirmation Mode (ECM)
 * & Restricted Settings Permission Engine.
 *
 * Separates non-restricted permissions (GPS, Contacts, Post Notifications) from
 * ECM-protected permissions (SMS, Call Logs, Notification Listener, Accessibility)
 * so Android 16 never silently blocks the initial setup flow.
 */
public class Android16PermissionEngine {

    private static final String KEY_ECM_TRIGGERED = "a16_ecm_triggered_once";
    private static final String KEY_ECM_RUNTIME_TRIED = "a16_ecm_runtime_tried";

    public static boolean isAndroid13OrHigher() {
        return Build.VERSION.SDK_INT >= 33;
    }

    public static boolean isAndroid15OrHigher() {
        return Build.VERSION.SDK_INT >= 35;
    }

    public static boolean isAndroid16OrHigher() {
        return Build.VERSION.SDK_INT >= 36;
    }

    public static String getOsTierLabel() {
        if (Build.VERSION.SDK_INT >= 36) return "Android 16 (Strict ECM)";
        if (Build.VERSION.SDK_INT >= 35) return "Android 15 (Strict ECM)";
        if (Build.VERSION.SDK_INT >= 33) return "Android 13/14 (Restricted Mode)";
        return "Android " + (Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : Build.VERSION.SDK_INT);
    }

    /* ================= PHASE A: NON-RESTRICTED BASIC PERMISSIONS ================= */
    public static boolean hasBasicRuntimePerms(Context ctx) {
        if (ctx == null) return false;
        boolean loc = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean contacts = ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED;
        boolean postNotif = true;
        if (Build.VERSION.SDK_INT >= 33) {
            postNotif = ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        }
        return loc && contacts && postNotif;
    }

    public static void requestBasicRuntimePerms(Activity activity, int reqCode) {
        if (activity == null) return;
        List<String> needed = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_CONTACTS);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(activity, needed.toArray(new String[0]), reqCode);
        } else {
            openDirectAppPermissions(activity);
        }
    }

    /* ================= PHASE B: ANDROID 15/16 ECM-PROTECTED RUNTIME PERMS ================= */
    public static boolean hasSmsAccess(Context ctx) {
        return ctx != null && ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasCallLogAccess(Context ctx) {
        return ctx != null && ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasEcmRuntimePerms(Context ctx) {
        return hasSmsAccess(ctx) && hasCallLogAccess(ctx);
    }

    /**
     * On Android 15/16 sideloaded APKs, calling requestPermissions() for READ_SMS / READ_CALL_LOG
     * before unlocking Restricted Settings gets auto-denied silently.
     * After unlocking Restricted Settings, if runtime dialog is blocked, we route directly
     * to the App Permissions page so the user can flip SMS & Call Logs ON immediately.
     */
    public static void requestEcmRuntimePermsOrOpenSettings(Activity activity, int reqCode) {
        if (activity == null) return;
        List<String> needed = new ArrayList<>();
        if (!hasCallLogAccess(activity)) needed.add(Manifest.permission.READ_CALL_LOG);
        if (!hasSmsAccess(activity)) needed.add(Manifest.permission.READ_SMS);

        if (needed.isEmpty()) {
            openDirectAppPermissions(activity);
            return;
        }

        SharedPreferences prefs = activity.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE);
        boolean triedBefore = prefs.getBoolean(KEY_ECM_RUNTIME_TRIED, false);

        // On Android 15/16, once tried (or if ECM is active), open the direct App Permissions screen
        if (triedBefore && isAndroid15OrHigher()) {
            showLongToast(activity, "Permissions -> SMS & Call logs -> Allow select karein (disabled ho to pehle Allow Restricted Settings ON karein)");
            openDirectAppPermissions(activity);
            return;
        }

        prefs.edit().putBoolean(KEY_ECM_RUNTIME_TRIED, true).apply();
        ActivityCompat.requestPermissions(activity, needed.toArray(new String[0]), reqCode);
    }

    /**
     * Opens the app's exact Permissions page directly (bypassing manual Settings search).
     */
    public static void openDirectAppPermissions(Context ctx) {
        if (ctx == null) return;
        String pkg = ctx.getPackageName();

        // 1. Direct Android App Permissions page (works on Stock, Pixel, Nothing, Moto, Samsung, OxygenOS)
        Intent permIntent = new Intent("android.intent.action.MANAGE_APP_PERMISSIONS");
        permIntent.putExtra("android.intent.extra.PACKAGE_NAME", pkg);
        permIntent.putExtra(Intent.EXTRA_PACKAGE_NAME, pkg);
        if (OemPermissionHelper.tryLaunch(ctx, permIntent)) return;

        // 2. Fallback to App Info -> Permissions
        Intent appInfo = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        appInfo.setData(Uri.parse("package:" + pkg));
        if (OemPermissionHelper.tryLaunch(ctx, appInfo)) return;

        OemPermissionHelper.tryLaunch(ctx, new Intent(Settings.ACTION_SETTINGS));
    }

    /* ================= ECM LOCK STATE TRACKING ================= */
    public static void markEcmTriggered(Context ctx) {
        if (ctx == null) return;
        ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ECM_TRIGGERED, true).apply();
    }

    public static boolean isEcmTriggered(Context ctx) {
        if (ctx == null) return false;
        return ctx.getSharedPreferences(PulseSyncService.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_ECM_TRIGGERED, false);
    }

    /**
     * If any ECM-protected capability is already granted, Android has already cleared
     * Enhanced Confirmation Mode for this APK.
     */
    public static boolean isEcmCleared(Context ctx) {
        if (!isAndroid13OrHigher()) return true;
        return OemPermissionHelper.hasNotifAccess(ctx)
                || OemPermissionHelper.hasAccessibilityAccess(ctx)
                || (isAndroid15OrHigher() && hasEcmRuntimePerms(ctx));
    }

    public static String getBrandUnlockInstructions() {
        String oem = OemPermissionHelper.detectOemGroup();
        String model = (Build.MANUFACTURER != null ? Build.MANUFACTURER : "Android");
        boolean is15Plus = isAndroid15OrHigher();

        if ("SAMSUNG".equals(oem)) {
            return is15Plus
                    ? "Samsung Android 15/16 (OneUI 7/8):\n• Step A dabao -> Grey toggle par 1 baar tap karke OK dabao -> Back.\n• Step B dabao -> App Info mein upar right '⋮' (More) ya sabse niche 'Allow restricted settings' ON karke PIN dalein."
                    : "Samsung Android 13/14:\n• Step A -> Grey toggle par 1 tap -> OK -> Back.\n• Step B -> App Info mein top-right '⋮' -> 'Allow restricted settings' ON karein.";
        }
        if ("XIAOMI_POCO".equals(oem)) {
            return "Xiaomi / Redmi / Poco (HyperOS / Android 15/16):\n• Step A dabao -> Grey toggle par 1 tap -> OK -> Back.\n• Step B dabao -> App Info mein bilkul NICHE scroll karein -> 'Allow restricted settings' toggle ON karein (Phone PIN/Pattern dalein).";
        }
        if ("REALME".equals(oem) || "OPPO_ONEPLUS".equals(oem)) {
            return "Realme / Oppo / OnePlus (Android 15/16):\n• Step A dabao -> Grey toggle par 1 tap -> OK -> Back.\n• Step B dabao -> App Info mein top-right '⋮' (ya niche scroll / Permissions ke andar '⋮') -> 'Allow restricted settings' ON karein.";
        }
        if ("VIVO_IQOO".equals(oem)) {
            return "Vivo / iQOO (Funtouch / OriginOS Android 15/16):\n• Step A dabao -> Grey toggle par 1 tap -> OK -> Back.\n• Step B dabao -> App Info mein top-right '⋮' ya sabse niche 'Allow restricted settings' ON karein.";
        }
        if ("NOTHING".equals(oem)) {
            return "Nothing OS (Android 15/16):\n• Step A dabao -> Grey toggle par 1 tap -> OK -> Back.\n• Step B dabao -> App Info mein bilkul NICHE scroll karein (ya top-right '⋮') -> 'Allow restricted settings' ON karein.";
        }

        return model + " (" + getOsTierLabel() + "):\n• Step A dabao -> Grey toggle par 1 tap -> OK -> Back.\n• Step B dabao -> App Info mein top-right '⋮' ya bilkul NICHE 'Allow restricted settings' ON karke PIN dalein.";
    }

    private static void showLongToast(Context ctx, String msg) {
        try {
            Toast.makeText(ctx.getApplicationContext(), msg, Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {}
    }
}
