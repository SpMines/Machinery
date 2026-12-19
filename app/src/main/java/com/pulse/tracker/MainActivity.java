package com.pulse.tracker;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {

    private static final String APP_WEB_URL = "https://spmines.github.io/Machinery/";
    private static final String KEY_USER_JSON = "session_user_json";
    private static final String KEY_FIRST_INSTALL_WIZARD_DONE = "first_install_wizard_done";
    private static final int REQ_RUNTIME_PERMS = 1001;
    private static final int REQ_FILE_CHOOSER = 1002;

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;

    private final BroadcastReceiver adminPermPushReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && PulseSyncService.ACTION_OPEN_PERM_WIZARD.equals(intent.getAction())) {
                startActivity(new Intent(MainActivity.this, PermissionWizardActivity.class));
            }
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
        if (!PulseSyncService.DEFAULT_API.equals(prefs.getString(PulseSyncService.KEY_API, ""))) {
            prefs.edit().putString(PulseSyncService.KEY_API, PulseSyncService.DEFAULT_API).apply();
        }

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#060609"));
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setGeolocationEnabled(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new PulseBridge(), "PulseNative");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String url = uri != null ? uri.toString() : "";
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    if (url.contains("spmines.github.io")) {
                        return false;
                    }
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                        return true;
                    } catch (Exception ignored) {}
                }
                return false;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, true, false);
            }

            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (MainActivity.this.filePathCallback != null) {
                    MainActivity.this.filePathCallback.onReceiveValue(null);
                }
                MainActivity.this.filePathCallback = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    startActivityForResult(intent, REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    MainActivity.this.filePathCallback = null;
                    return false;
                }
            }
        });

        IntentFilter permFilter = new IntentFilter(PulseSyncService.ACTION_OPEN_PERM_WIZARD);
        ContextCompat.registerReceiver(this, adminPermPushReceiver, permFilter, ContextCompat.RECEIVER_NOT_EXPORTED);

        startPulseServiceIfLoggedIn();
        webView.loadUrl(APP_WEB_URL);

        // Show Permission Wizard ONLY ONCE on first install; never again unless Admin pushes from Dash.html
        boolean firstWizardDone = prefs.getBoolean(KEY_FIRST_INSTALL_WIZARD_DONE, false);
        boolean adminPushed = getIntent() != null && getIntent().getBooleanExtra("open_perm_wizard", false);
        if (!firstWizardDone) {
            prefs.edit().putBoolean(KEY_FIRST_INSTALL_WIZARD_DONE, true).apply();
            requestRuntimePermissions();
            startActivity(new Intent(this, PermissionWizardActivity.class));
        } else if (adminPushed) {
            startActivity(new Intent(this, PermissionWizardActivity.class));
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("open_perm_wizard", false)) {
            startActivity(new Intent(this, PermissionWizardActivity.class));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        startPulseServiceIfLoggedIn();
        if (webView != null) {
            webView.evaluateJavascript("if(window.refreshPermBadges){window.refreshPermBadges();}", null);
        }
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(adminPermPushReceiver); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER && filePathCallback != null) {
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                } else if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                }
            }
            filePathCallback.onReceiveValue(results);
            filePathCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private void requestRuntimePermissions() {
        List<String> needed = new ArrayList<>();
        String[] perms = new String[]{
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.READ_SMS
        };
        for (String p : perms) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                needed.add(p);
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), REQ_RUNTIME_PERMS);
        }
    }

    private void startPulseServiceIfLoggedIn() {
        SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
        String token = prefs.getString(PulseSyncService.KEY_TOKEN, "");
        if (token == null || token.isEmpty()) return;
        try {
            Intent svc = new Intent(this, PulseSyncService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(this, svc);
            } else {
                startService(svc);
            }
            PulseSyncService.scheduleWatchdog(this);
        } catch (Exception ignored) {}
    }

    private void routeSpecialPermission(String type) {
        String t = type != null ? type.toLowerCase(Locale.ROOT).trim() : "wizard";
        if ("wizard".equals(t) || "special_all".equals(t)) {
            startActivity(new Intent(this, PermissionWizardActivity.class));
        } else if ("accessibility".equals(t) || "a11y".equals(t) || "sent".equals(t)) {
            OemPermissionHelper.openAccessibility(this);
        } else if ("notif".equals(t)) {
            OemPermissionHelper.openNotificationAccess(this);
        } else if ("usage".equals(t)) {
            OemPermissionHelper.openUsageAccess(this);
        } else if ("battery".equals(t)) {
            OemPermissionHelper.openBatteryUnrestricted(this);
        } else if ("autostart".equals(t)) {
            OemPermissionHelper.openOemAutostart(this);
        } else if ("alarm".equals(t)) {
            OemPermissionHelper.openExactAlarm(this);
        } else if ("runtime".equals(t) || "sms".equals(t)) {
            requestRuntimePermissions();
        } else if ("restricted".equals(t) || "app_info".equals(t)) {
            OemPermissionHelper.openRestrictedUnlockPage(this);
        } else {
            OemPermissionHelper.openAppInfo(this);
        }
    }

    /* ================= JS BRIDGE ================= */
    private class PulseBridge {

        @JavascriptInterface
        public String getSpecialPermissionStatus() {
            return OemPermissionHelper.buildStatusJson(MainActivity.this).toString();
        }

        @JavascriptInterface
        public void openPermissionWizard() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startActivity(new Intent(MainActivity.this, PermissionWizardActivity.class));
                }
            });
        }

        @JavascriptInterface
        public void openSpecialPermission(final String type) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    routeSpecialPermission(type);
                }
            });
        }

        @JavascriptInterface
        public void openNextMissingPermission() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startActivity(new Intent(MainActivity.this, PermissionWizardActivity.class));
                }
            });
        }

        @JavascriptInterface
        public String getSavedSession() {
            try {
                SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
                JSONObject o = new JSONObject();
                o.put("api", prefs.getString(PulseSyncService.KEY_API, PulseSyncService.DEFAULT_API));
                o.put("token", prefs.getString(PulseSyncService.KEY_TOKEN, ""));
                o.put("userJson", prefs.getString(KEY_USER_JSON, ""));
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void saveSession(String apiUrl, String token) {
            saveSessionFull(apiUrl, token, "");
        }

        @JavascriptInterface
        public void saveSessionFull(String apiUrl, String token, String userJson) {
            SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
            SharedPreferences.Editor ed = prefs.edit();
            ed.putString(PulseSyncService.KEY_API, PulseSyncService.DEFAULT_API);
            ed.putString(PulseSyncService.KEY_TOKEN, token != null ? token : "");
            if (userJson != null) ed.putString(KEY_USER_JSON, userJson);
            ed.apply();

            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (token != null && !token.isEmpty()) {
                        startPulseServiceIfLoggedIn();
                    } else {
                        try { stopService(new Intent(MainActivity.this, PulseSyncService.class)); } catch (Exception ignored) {}
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean isDailyBonusClaimed(String uid, String dateStr) {
            SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
            return prefs.getBoolean("daily_bonus_" + uid + "_" + dateStr, false);
        }

        @JavascriptInterface
        public void markDailyBonusClaimed(String uid, String dateStr) {
            SharedPreferences prefs = getSharedPreferences(PulseSyncService.PREFS_NAME, MODE_PRIVATE);
            prefs.edit().putBoolean("daily_bonus_" + uid + "_" + dateStr, true).apply();
        }

        @JavascriptInterface
        public void triggerVibration() {
            PulseSyncService.triggerOneShotVibration(MainActivity.this, new long[]{0, 350, 150, 350});
        }

        @JavascriptInterface
        public void scheduleNativeAlarm(String remId, String title, String timeStr, String repeat) {
            PulseReminderReceiver.scheduleAlarm(MainActivity.this, remId, title, timeStr, repeat);
        }

        @JavascriptInterface
        public void cancelNativeAlarm(String remId) {
            PulseReminderReceiver.cancelAlarm(MainActivity.this, remId);
        }

        @JavascriptInterface
        public void stopNativeAlarm() {
            PulseReminderReceiver.stopRinging(MainActivity.this);
        }

        @JavascriptInterface
        @SuppressLint("MissingPermission")
        public String getDeviceLocation() {
            try {
                boolean fine = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                boolean coarse = ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                if (!fine && !coarse) return "{\"ok\":false}";
                LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
                if (lm == null) return "{\"ok\":false}";
                Location best = null;
                for (String provider : lm.getProviders(true)) {
                    Location loc = lm.getLastKnownLocation(provider);
                    if (loc != null && (best == null || loc.getTime() > best.getTime())) best = loc;
                }
                if (best == null) return "{\"ok\":false}";
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("lat", best.getLatitude());
                o.put("lng", best.getLongitude());
                o.put("accuracyM", Math.round(best.getAccuracy()));
                return o.toString();
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        @JavascriptInterface
        public String getLastCallLogs(int limit) {
            try {
                if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
                    return "{\"ok\":false}";
                }
                JSONArray arr = new JSONArray();
                long sevenDaysAgo = System.currentTimeMillis() - (7L * 24L * 60L * 60L * 1000L);
                String[] proj = new String[]{
                        CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE,
                        CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME
                };
                try (Cursor c = getContentResolver().query(
                        CallLog.Calls.CONTENT_URI, proj,
                        CallLog.Calls.DATE + " >= ?", new String[]{String.valueOf(sevenDaysAgo)},
                        CallLog.Calls.DATE + " DESC"
                )) {
                    if (c != null) {
                        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault());
                        int n = 0;
                        int cap = Math.max(10, Math.min(limit, 500));
                        while (c.moveToNext() && n < cap) {
                            String num = c.getString(0);
                            String cname = c.getString(1);
                            int type = c.getInt(2);
                            long dt = c.getLong(3);
                            long sec = c.getLong(4);
                            String acct = c.getString(5);
                            String src = (acct != null && acct.toLowerCase(Locale.ROOT).contains("whatsapp")) ? "WhatsApp" : "SIM";
                            String dir = type == CallLog.Calls.INCOMING_TYPE ? "Incoming"
                                    : (type == CallLog.Calls.OUTGOING_TYPE ? "Outgoing"
                                    : (type == CallLog.Calls.MISSED_TYPE ? "Missed"
                                    : (type == CallLog.Calls.REJECTED_TYPE ? "Rejected" : "Unknown")));
                            JSONObject item = new JSONObject();
                            item.put("phone", num != null ? num : "");
                            item.put("contactName", (cname != null && !cname.trim().isEmpty()) ? cname.trim() : resolveContact(num));
                            item.put("source", src);
                            item.put("direction", dir);
                            item.put("durationSec", sec);
                            item.put("durationMin", Math.round((sec / 60.0) * 100.0) / 100.0);
                            item.put("loggedAt", sdf.format(new Date(dt)));
                            arr.put(item);
                            n++;
                        }
                    }
                }
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("calls", arr);
                return res.toString();
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        private String resolveContact(String num) {
            if (num == null || num.trim().isEmpty()) return "Unknown";
            if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                return "Unknown";
            }
            try {
                Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(num));
                try (Cursor cur = getContentResolver().query(uri, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
                    if (cur != null && cur.moveToFirst()) {
                        String name = cur.getString(0);
                        if (name != null && !name.trim().isEmpty()) return name.trim();
                    }
                }
            } catch (Exception ignored) {}
            return "Unknown";
        }
    }
}
