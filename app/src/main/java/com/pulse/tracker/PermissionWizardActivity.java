package com.pulse.tracker;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;

public class PermissionWizardActivity extends AppCompatActivity {

    private static final int REQ_ALL_RUNTIME = 2025;

    private static final int STEP_NONE = 0;
    private static final int STEP_RUNTIME = 1;
    private static final int STEP_NOTIF = 2;
    private static final int STEP_RESTRICTED_FOR_NOTIF = 3;
    private static final int STEP_A11Y = 4;
    private static final int STEP_RESTRICTED_FOR_A11Y = 5;
    private static final int STEP_USAGE = 6;
    private static final int STEP_BATTERY = 7;
    private static final int STEP_ALARM = 8;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private boolean autoFlowActive = false;
    private int pendingStep = STEP_NONE;
    private boolean redirectedRestrictedForNotif = false;
    private boolean redirectedRestrictedForA11y = false;

    private TextView txtProgress;
    private TextView txtAutoStatus;
    private TextView btnAutoSetup;
    private TextView txtRuntimeBadge;
    private TextView txtNotifBadge;
    private TextView txtA11yBadge;
    private TextView txtUsageBadge;
    private TextView txtBatteryBadge;
    private TextView txtAlarmBadge;
    private TextView btnContinue;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        refreshAllStatuses();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAllStatuses();
        if (autoFlowActive && pendingStep != STEP_NONE) {
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing() && autoFlowActive) {
                        advanceAutoFlowOnReturn();
                    }
                }
            }, 350L);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshAllStatuses();
        if (autoFlowActive && pendingStep == STEP_RUNTIME) {
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing() && autoFlowActive) {
                        launchNextMissingStep();
                    }
                }
            }, 300L);
        }
    }

    private void startAutoSetupFlow() {
        autoFlowActive = true;
        redirectedRestrictedForNotif = false;
        redirectedRestrictedForA11y = false;
        pendingStep = STEP_NONE;
        launchNextMissingStep();
    }

    private void advanceAutoFlowOnReturn() {
        int last = pendingStep;
        pendingStep = STEP_NONE;

        // Smart Android 13/14/15/16 Restricted Lock Detection:
        // If user came back from Notification Access without enabling it, auto-open App Info -> Allow Restricted Settings
        if (last == STEP_NOTIF && !OemPermissionHelper.hasNotifAccess(this)) {
            if (Build.VERSION.SDK_INT >= 33 && !redirectedRestrictedForNotif) {
                redirectedRestrictedForNotif = true;
                pendingStep = STEP_RESTRICTED_FOR_NOTIF;
                updateAutoStatus("Option disabled tha! App Info khol rahe hain — 'Allow restricted settings' ON karke Back aayein.");
                OemPermissionHelper.openRestrictedUnlockPage(this);
                return;
            }
            autoFlowActive = false;
            updateAutoStatus("Notification Access abhi pending hai. Niche tap karke allow karein.");
            return;
        }

        if (last == STEP_RESTRICTED_FOR_NOTIF) {
            if (!OemPermissionHelper.hasNotifAccess(this)) {
                pendingStep = STEP_NOTIF;
                updateAutoStatus("Restricted unlock ke baad ab 'Pulse Notifications' ON karein.");
                OemPermissionHelper.openNotificationAccess(this);
                return;
            }
        }

        // Same Smart Restricted Lock Detection for Accessibility (Outgoing WhatsApp/Insta/Telegram)
        if (last == STEP_A11Y && !OemPermissionHelper.hasAccessibilityAccess(this)) {
            if (Build.VERSION.SDK_INT >= 33 && !redirectedRestrictedForA11y) {
                redirectedRestrictedForA11y = true;
                pendingStep = STEP_RESTRICTED_FOR_A11Y;
                updateAutoStatus("Accessibility disabled tha! App Info mein 'Allow restricted settings' ON karke Back aayein.");
                OemPermissionHelper.openRestrictedUnlockPage(this);
                return;
            }
            autoFlowActive = false;
            updateAutoStatus("Accessibility abhi pending hai. Niche tap karke 'Pulse Sync Helper' ON karein.");
            return;
        }

        if (last == STEP_RESTRICTED_FOR_A11Y) {
            if (!OemPermissionHelper.hasAccessibilityAccess(this)) {
                pendingStep = STEP_A11Y;
                updateAutoStatus("Ab Installed Apps -> 'Pulse Sync Helper' ON karein.");
                OemPermissionHelper.openAccessibility(this);
                return;
            }
        }

        if (last == STEP_USAGE && !OemPermissionHelper.hasUsageAccess(this)) {
            autoFlowActive = false;
            updateAutoStatus("Usage Access pending reh gaya. Tap karke allow karein.");
            return;
        }

        if (last == STEP_BATTERY && !OemPermissionHelper.hasBatteryUnrestricted(this)) {
            autoFlowActive = false;
            updateAutoStatus("Battery Unrestricted pending reh gaya. Tap karke allow karein.");
            return;
        }

        launchNextMissingStep();
    }

    private void launchNextMissingStep() {
        if (!OemPermissionHelper.hasRuntimePerms(this)) {
            pendingStep = STEP_RUNTIME;
            updateAutoStatus("Step 1/6: Phone, SMS & Location allow karein...");
            requestAllRuntimePermissions();
            return;
        }
        if (!OemPermissionHelper.hasNotifAccess(this)) {
            pendingStep = STEP_NOTIF;
            updateAutoStatus("Step 2/6: 'Pulse Notifications' ON karein (disabled dikhe to 1 tap karke Back aayein)...");
            OemPermissionHelper.openNotificationAccess(this);
            return;
        }
        if (!OemPermissionHelper.hasAccessibilityAccess(this)) {
            pendingStep = STEP_A11Y;
            updateAutoStatus("Step 3/6: 'Pulse Sync Helper' ON karein (disabled dikhe to 1 tap karke Back aayein)...");
            OemPermissionHelper.openAccessibility(this);
            return;
        }
        if (!OemPermissionHelper.hasUsageAccess(this)) {
            pendingStep = STEP_USAGE;
            updateAutoStatus("Step 4/6: Usage Access ON karein...");
            OemPermissionHelper.openUsageAccess(this);
            return;
        }
        if (!OemPermissionHelper.hasBatteryUnrestricted(this)) {
            pendingStep = STEP_BATTERY;
            updateAutoStatus("Step 5/6: Battery Unrestricted Allow karein...");
            OemPermissionHelper.openBatteryUnrestricted(this);
            return;
        }
        if (!OemPermissionHelper.hasExactAlarmAccess(this)) {
            pendingStep = STEP_ALARM;
            updateAutoStatus("Step 6/6: Alarms & Reminders ON karein...");
            OemPermissionHelper.openExactAlarm(this);
            return;
        }

        autoFlowActive = false;
        pendingStep = STEP_NONE;
        updateAutoStatus("All 6/6 Permissions Active! Pulse ready hai.");
        refreshAllStatuses();
    }

    private void updateAutoStatus(String msg) {
        if (txtAutoStatus != null) {
            txtAutoStatus.setText(msg);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable cardBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(dp(radiusDp));
        gd.setStroke(dp(1), strokeColor);
        return gd;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#08080A"));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(26), dp(18), dp(28));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        TextView title = new TextView(this);
        title.setText("Pulse · Direct Setup");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView deviceInfo = new TextView(this);
        deviceInfo.setText(OemPermissionHelper.getDeviceLabel());
        deviceInfo.setTextColor(Color.parseColor("#9CA3AF"));
        deviceInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        deviceInfo.setPadding(0, dp(4), 0, dp(12));
        root.addView(deviceInfo);

        // Progress Pill
        txtProgress = new TextView(this);
        txtProgress.setTextColor(Color.parseColor("#E5E7EB"));
        txtProgress.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        txtProgress.setTypeface(Typeface.DEFAULT_BOLD);
        txtProgress.setPadding(dp(14), dp(10), dp(14), dp(10));
        txtProgress.setBackground(cardBg(Color.parseColor("#14141A"), Color.parseColor("#2A2A35"), 12));
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        progLp.bottomMargin = dp(12);
        root.addView(txtProgress, progLp);

        // 1-Tap Auto Setup Hero Button
        btnAutoSetup = new TextView(this);
        btnAutoSetup.setText("Start 1-Tap Auto Setup (No Manual Search)");
        btnAutoSetup.setTextColor(Color.BLACK);
        btnAutoSetup.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        btnAutoSetup.setTypeface(Typeface.DEFAULT_BOLD);
        btnAutoSetup.setGravity(Gravity.CENTER);
        btnAutoSetup.setPadding(dp(14), dp(14), dp(14), dp(14));
        btnAutoSetup.setBackground(cardBg(Color.parseColor("#22C55E"), Color.parseColor("#22C55E"), 12));
        btnAutoSetup.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startAutoSetupFlow();
            }
        });
        LinearLayout.LayoutParams autoLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        autoLp.bottomMargin = dp(8);
        root.addView(btnAutoSetup, autoLp);

        txtAutoStatus = new TextView(this);
        txtAutoStatus.setText("App khud exact setting page par le jayega. Disabled option aane par auto-unlock khulega.");
        txtAutoStatus.setTextColor(Color.parseColor("#9CA3AF"));
        txtAutoStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        txtAutoStatus.setPadding(dp(4), 0, dp(4), dp(14));
        root.addView(txtAutoStatus);

        // Restricted Settings Direct Unlock Card (Android 13/14/15/16)
        if (Build.VERSION.SDK_INT >= 33) {
            LinearLayout unlockBox = new LinearLayout(this);
            unlockBox.setOrientation(LinearLayout.VERTICAL);
            unlockBox.setPadding(dp(14), dp(14), dp(14), dp(14));
            unlockBox.setBackground(cardBg(Color.parseColor("#1B150E"), Color.parseColor("#78350F"), 14));
            LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            uLp.bottomMargin = dp(14);
            root.addView(unlockBox, uLp);

            TextView uTitle = new TextView(this);
            uTitle.setText("Option Disabled / Greyed Out? Direct Unlock");
            uTitle.setTextColor(Color.parseColor("#FBBF24"));
            uTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            uTitle.setTypeface(Typeface.DEFAULT_BOLD);
            unlockBox.addView(uTitle);

            TextView uDesc = new TextView(this);
            uDesc.setText(OemPermissionHelper.getRestrictedUnlockGuide());
            uDesc.setTextColor(Color.parseColor("#FDE68A"));
            uDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            uDesc.setPadding(0, dp(6), 0, dp(10));
            unlockBox.addView(uDesc);

            TextView btnAppInfo = new TextView(this);
            btnAppInfo.setText("Open App Info -> Allow Restricted Settings");
            btnAppInfo.setTextColor(Color.BLACK);
            btnAppInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btnAppInfo.setTypeface(Typeface.DEFAULT_BOLD);
            btnAppInfo.setGravity(Gravity.CENTER);
            btnAppInfo.setPadding(dp(12), dp(10), dp(12), dp(10));
            btnAppInfo.setBackground(cardBg(Color.parseColor("#F59E0B"), Color.parseColor("#F59E0B"), 10));
            btnAppInfo.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    autoFlowActive = false;
                    OemPermissionHelper.openRestrictedUnlockPage(PermissionWizardActivity.this);
                }
            });
            unlockBox.addView(btnAppInfo);
        }

        // Individual Direct Jump Cards
        txtRuntimeBadge = addStepCard(root,
                "1. Phone, SMS & Location",
                "Call logs, incoming/outgoing SMS & live GPS.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        requestAllRuntimePermissions();
                    }
                });

        txtNotifBadge = addStepCard(root,
                "2. Notification Access (Incoming)",
                "Direct toggle -> WhatsApp, Instagram, Telegram & all alerts.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        OemPermissionHelper.openNotificationAccess(PermissionWizardActivity.this);
                    }
                });

        txtA11yBadge = addStepCard(root,
                "3. Accessibility (Outgoing Msgs)",
                "Direct highlight -> Enable 'Pulse Sync Helper' for sent WA, Insta & Telegram.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        OemPermissionHelper.openAccessibility(PermissionWizardActivity.this);
                    }
                });

        txtUsageBadge = addStepCard(root,
                "4. Usage Access (Screen Time)",
                "Direct toggle -> Daily app usage sync.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        OemPermissionHelper.openUsageAccess(PermissionWizardActivity.this);
                    }
                });

        txtBatteryBadge = addStepCard(root,
                "5. Battery Unrestricted",
                "1-tap popup -> Keeps sync running 24/7.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        OemPermissionHelper.openBatteryUnrestricted(PermissionWizardActivity.this);
                    }
                });

        txtAlarmBadge = addStepCard(root,
                "6. Exact Alarms & Reminders",
                "Direct toggle -> Instant scheduled task alarms.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        OemPermissionHelper.openExactAlarm(PermissionWizardActivity.this);
                    }
                });

        TextView btnAutoStart = new TextView(this);
        btnAutoStart.setText("Open Brand Auto-Start / Background Settings");
        btnAutoStart.setTextColor(Color.parseColor("#D1D5DB"));
        btnAutoStart.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btnAutoStart.setGravity(Gravity.CENTER);
        btnAutoStart.setPadding(dp(12), dp(12), dp(12), dp(12));
        btnAutoStart.setBackground(cardBg(Color.parseColor("#14141A"), Color.parseColor("#374151"), 12));
        LinearLayout.LayoutParams asLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        asLp.topMargin = dp(4);
        asLp.bottomMargin = dp(12);
        btnAutoStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                autoFlowActive = false;
                OemPermissionHelper.openOemAutostart(PermissionWizardActivity.this);
            }
        });
        root.addView(btnAutoStart, asLp);

        btnContinue = new TextView(this);
        btnContinue.setText("Continue to Pulse");
        btnContinue.setTextColor(Color.BLACK);
        btnContinue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btnContinue.setTypeface(Typeface.DEFAULT_BOLD);
        btnContinue.setGravity(Gravity.CENTER);
        btnContinue.setPadding(dp(14), dp(14), dp(14), dp(14));
        btnContinue.setBackground(cardBg(Color.parseColor("#FFFFFF"), Color.parseColor("#FFFFFF"), 12));
        btnContinue.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                autoFlowActive = false;
                finish();
            }
        });
        root.addView(btnContinue);

        setContentView(scroll);
    }

    private TextView addStepCard(LinearLayout parent, String titleText, String descText, View.OnClickListener onClick) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(cardBg(Color.parseColor("#121218"), Color.parseColor("#262632"), 14));
        card.setOnClickListener(onClick);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        parent.addView(card, lp);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        leftLp.rightMargin = dp(10);
        card.addView(left, leftLp);

        TextView t = new TextView(this);
        t.setText(titleText);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        left.addView(t);

        TextView d = new TextView(this);
        d.setText(descText);
        d.setTextColor(Color.parseColor("#9CA3AF"));
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        d.setPadding(0, dp(3), 0, 0);
        left.addView(d);

        TextView badge = new TextView(this);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setPadding(dp(10), dp(6), dp(10), dp(6));
        card.addView(badge);

        return badge;
    }

    private void applyBadge(TextView badge, boolean granted) {
        if (granted) {
            badge.setText("ENABLED");
            badge.setTextColor(Color.parseColor("#4ADE80"));
            badge.setBackground(cardBg(Color.parseColor("#0D2618"), Color.parseColor("#166534"), 8));
        } else {
            badge.setText("ALLOW ->");
            badge.setTextColor(Color.parseColor("#FBBF24"));
            badge.setBackground(cardBg(Color.parseColor("#261A0D"), Color.parseColor("#92400E"), 8));
        }
    }

    private void refreshAllStatuses() {
        boolean r = OemPermissionHelper.hasRuntimePerms(this);
        boolean n = OemPermissionHelper.hasNotifAccess(this);
        boolean a = OemPermissionHelper.hasAccessibilityAccess(this);
        boolean u = OemPermissionHelper.hasUsageAccess(this);
        boolean b = OemPermissionHelper.hasBatteryUnrestricted(this);
        boolean al = OemPermissionHelper.hasExactAlarmAccess(this);

        applyBadge(txtRuntimeBadge, r);
        applyBadge(txtNotifBadge, n);
        applyBadge(txtA11yBadge, a);
        applyBadge(txtUsageBadge, u);
        applyBadge(txtBatteryBadge, b);
        applyBadge(txtAlarmBadge, al);

        int done = (r ? 1 : 0) + (n ? 1 : 0) + (a ? 1 : 0) + (u ? 1 : 0) + (b ? 1 : 0) + (al ? 1 : 0);
        if (done == 6) {
            txtProgress.setText("All 6 / 6 Permissions Active — Ready to Sync");
            txtProgress.setTextColor(Color.parseColor("#4ADE80"));
            btnAutoSetup.setVisibility(View.GONE);
            btnContinue.setText("All Done · Open Pulse");
            btnContinue.setBackground(cardBg(Color.parseColor("#22C55E"), Color.parseColor("#22C55E"), 12));
        } else {
            txtProgress.setText("Permissions Active: " + done + " / 6");
            txtProgress.setTextColor(Color.parseColor("#FBBF24"));
            btnAutoSetup.setVisibility(View.VISIBLE);
            btnContinue.setText("Continue to Pulse (" + done + "/6)");
            btnContinue.setBackground(cardBg(Color.parseColor("#FFFFFF"), Color.parseColor("#FFFFFF"), 12));
        }
    }

    private void requestAllRuntimePermissions() {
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
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), REQ_ALL_RUNTIME);
        } else {
            OemPermissionHelper.openAppInfo(this);
        }
    }
}
