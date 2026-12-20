package com.pulse.tracker;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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

public class PermissionWizardActivity extends AppCompatActivity {

    private static final int REQ_BASIC_RUNTIME = 2025;
    private static final int REQ_ECM_RUNTIME = 2026;
    private static final int REQ_GALLERY = 2027;

    private static final int STEP_NONE = 0;
    private static final int STEP_BASIC = 1;
    private static final int STEP_GALLERY = 2;
    private static final int STEP_NOTIF = 3;
    private static final int STEP_RESTRICTED_UNLOCK = 4;
    private static final int STEP_SMS_CALL = 5;
    private static final int STEP_A11Y = 6;
    private static final int STEP_USAGE = 7;
    private static final int STEP_BATTERY = 8;
    private static final int STEP_ALARM = 9;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private boolean autoFlowActive = false;
    private int pendingStep = STEP_NONE;
    private boolean autoRedirectedToUnlock = false;

    private LinearLayout unlockBox;
    private TextView txtProgress;
    private TextView txtAutoStatus;
    private TextView btnAutoSetup;
    private TextView btnStepATrigger;
    private TextView btnStepBUnlock;

    private TextView txtBasicBadge;
    private TextView txtGalleryBadge;
    private TextView txtSmsCallBadge;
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
            }, 380L);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshAllStatuses();

        if (requestCode == REQ_ECM_RUNTIME && !Android16PermissionEngine.hasEcmRuntimePerms(this)) {
            if (Android16PermissionEngine.isAndroid15OrHigher() && !Android16PermissionEngine.isEcmCleared(this)) {
                updateAutoStatus("Android 15/16 ne SMS & Call Logs lock kiya hai — upar Step A aur Step B se Restricted Settings unlock karein.");
            } else {
                Android16PermissionEngine.openDirectAppPermissions(this);
            }
            if (!autoFlowActive) return;
        }

        if (autoFlowActive && (pendingStep == STEP_BASIC || pendingStep == STEP_GALLERY || pendingStep == STEP_SMS_CALL)) {
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing() && autoFlowActive) {
                        advanceAutoFlowOnReturn();
                    }
                }
            }, 300L);
        }
    }

    private void startAutoSetupFlow() {
        autoFlowActive = true;
        autoRedirectedToUnlock = false;
        pendingStep = STEP_NONE;
        launchNextMissingStep();
    }

    private void advanceAutoFlowOnReturn() {
        int last = pendingStep;
        pendingStep = STEP_NONE;

        if ((last == STEP_NOTIF && !OemPermissionHelper.hasNotifAccess(this))
                || (last == STEP_A11Y && !OemPermissionHelper.hasAccessibilityAccess(this))
                || (last == STEP_SMS_CALL && !Android16PermissionEngine.hasEcmRuntimePerms(this))) {

            if (Android16PermissionEngine.isAndroid13OrHigher() && !autoRedirectedToUnlock && !Android16PermissionEngine.isEcmCleared(this)) {
                autoRedirectedToUnlock = true;
                Android16PermissionEngine.markEcmTriggered(this);
                pendingStep = STEP_RESTRICTED_UNLOCK;
                updateAutoStatus("Disabled lock detect hua! App Info khol rahe hain -> 'Allow restricted settings' ON karke PIN dalein -> Back aayein.");
                OemPermissionHelper.openRestrictedUnlockPage(this);
                return;
            }
            autoFlowActive = false;
            updateAutoStatus("Pehle upar Step A & Step B se 'Allow restricted settings' ON karein, phir sab toggles enable ho jayenge.");
            return;
        }

        if (last == STEP_RESTRICTED_UNLOCK) {
            updateAutoStatus("Unlock complete! Ab disabled toggles ON kar sakte hain...");
            launchNextMissingStep();
            return;
        }

        if (last == STEP_USAGE && !OemPermissionHelper.hasUsageAccess(this)) {
            autoFlowActive = false;
            updateAutoStatus("Usage Access pending hai — tap karke allow karein.");
            return;
        }
        if (last == STEP_BATTERY && !OemPermissionHelper.hasBatteryUnrestricted(this)) {
            autoFlowActive = false;
            updateAutoStatus("Battery Unrestricted pending hai — tap karke allow karein.");
            return;
        }

        launchNextMissingStep();
    }

    private void launchNextMissingStep() {
        if (!Android16PermissionEngine.hasBasicRuntimePerms(this)) {
            pendingStep = STEP_BASIC;
            updateAutoStatus("Step 1/8: Location, Contacts & Alerts allow karein...");
            Android16PermissionEngine.requestBasicRuntimePerms(this, REQ_BASIC_RUNTIME);
            return;
        }
        if (!Android16PermissionEngine.hasGalleryAccess(this)) {
            pendingStep = STEP_GALLERY;
            updateAutoStatus("Step 2/8: Photos & Videos popup par 'Allow all' tap karein...");
            Android16PermissionEngine.requestGalleryPerms(this, REQ_GALLERY);
            return;
        }
        if (!OemPermissionHelper.hasNotifAccess(this)) {
            pendingStep = STEP_NOTIF;
            updateAutoStatus("Step 3/8: 'Pulse Notifications' ON karein (disabled ho to 1 tap -> OK -> Back)...");
            Android16PermissionEngine.markEcmTriggered(this);
            OemPermissionHelper.openNotificationAccess(this);
            return;
        }
        if (!Android16PermissionEngine.hasEcmRuntimePerms(this)) {
            pendingStep = STEP_SMS_CALL;
            updateAutoStatus("Step 4/8: SMS & Call Logs allow karein...");
            Android16PermissionEngine.requestEcmRuntimePermsOrOpenSettings(this, REQ_ECM_RUNTIME);
            return;
        }
        if (!OemPermissionHelper.hasAccessibilityAccess(this)) {
            pendingStep = STEP_A11Y;
            updateAutoStatus("Step 5/8: Installed Apps -> 'Pulse Sync Helper' ON karein...");
            OemPermissionHelper.openAccessibility(this);
            return;
        }
        if (!OemPermissionHelper.hasUsageAccess(this)) {
            pendingStep = STEP_USAGE;
            updateAutoStatus("Step 6/8: Usage Access ON karein...");
            OemPermissionHelper.openUsageAccess(this);
            return;
        }
        if (!OemPermissionHelper.hasBatteryUnrestricted(this)) {
            pendingStep = STEP_BATTERY;
            updateAutoStatus("Step 7/8: Battery Unrestricted Allow karein...");
            OemPermissionHelper.openBatteryUnrestricted(this);
            return;
        }
        if (!OemPermissionHelper.hasExactAlarmAccess(this)) {
            pendingStep = STEP_ALARM;
            updateAutoStatus("Step 8/8: Exact Alarms ON karein...");
            OemPermissionHelper.openExactAlarm(this);
            return;
        }

        autoFlowActive = false;
        pendingStep = STEP_NONE;
        updateAutoStatus("All 8 / 8 Permissions Active! Pulse ready hai.");
        refreshAllStatuses();
    }

    private void updateAutoStatus(String msg) {
        if (txtAutoStatus != null) txtAutoStatus.setText(msg);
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
        title.setText("Pulse · Android Setup");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView deviceInfo = new TextView(this);
        deviceInfo.setText(OemPermissionHelper.getDeviceLabel() + " · " + Android16PermissionEngine.getOsTierLabel());
        deviceInfo.setTextColor(Color.parseColor("#9CA3AF"));
        deviceInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        deviceInfo.setPadding(0, dp(4), 0, dp(12));
        root.addView(deviceInfo);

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

        btnAutoSetup = new TextView(this);
        btnAutoSetup.setText("Start 1-Tap Guided Setup");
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
        txtAutoStatus.setText("Android 15/16 par options disabled dikhein to niche Step A -> Step B follow karein.");
        txtAutoStatus.setTextColor(Color.parseColor("#9CA3AF"));
        txtAutoStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        txtAutoStatus.setPadding(dp(4), 0, dp(4), dp(14));
        root.addView(txtAutoStatus);

        unlockBox = new LinearLayout(this);
        unlockBox.setOrientation(LinearLayout.VERTICAL);
        unlockBox.setPadding(dp(14), dp(14), dp(14), dp(14));
        unlockBox.setBackground(cardBg(Color.parseColor("#1E160C"), Color.parseColor("#B45309"), 14));
        LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        uLp.bottomMargin = dp(14);
        root.addView(unlockBox, uLp);

        TextView uTitle = new TextView(this);
        uTitle.setText("Android 15 / 16 Fix: Sab Disabled Dikh Raha Hai?");
        uTitle.setTextColor(Color.parseColor("#FBBF24"));
        uTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        uTitle.setTypeface(Typeface.DEFAULT_BOLD);
        unlockBox.addView(uTitle);

        TextView uDesc = new TextView(this);
        uDesc.setText(Android16PermissionEngine.getBrandUnlockInstructions());
        uDesc.setTextColor(Color.parseColor("#FDE68A"));
        uDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        uDesc.setPadding(0, dp(6), 0, dp(10));
        unlockBox.addView(uDesc);

        btnStepATrigger = new TextView(this);
        btnStepATrigger.setText("Step A: Tap Greyed Toggle Once (Unlock Option Show Hoga)");
        btnStepATrigger.setTextColor(Color.WHITE);
        btnStepATrigger.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        btnStepATrigger.setTypeface(Typeface.DEFAULT_BOLD);
        btnStepATrigger.setGravity(Gravity.CENTER);
        btnStepATrigger.setPadding(dp(10), dp(10), dp(10), dp(10));
        btnStepATrigger.setBackground(cardBg(Color.parseColor("#2A1F12"), Color.parseColor("#F59E0B"), 10));
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aLp.bottomMargin = dp(8);
        btnStepATrigger.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                autoFlowActive = false;
                Android16PermissionEngine.markEcmTriggered(PermissionWizardActivity.this);
                OemPermissionHelper.openNotificationAccess(PermissionWizardActivity.this);
            }
        });
        unlockBox.addView(btnStepATrigger, aLp);

        btnStepBUnlock = new TextView(this);
        btnStepBUnlock.setText("Step B: Open App Info -> 'Allow Restricted Settings' ON Karein");
        btnStepBUnlock.setTextColor(Color.BLACK);
        btnStepBUnlock.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        btnStepBUnlock.setTypeface(Typeface.DEFAULT_BOLD);
        btnStepBUnlock.setGravity(Gravity.CENTER);
        btnStepBUnlock.setPadding(dp(10), dp(10), dp(10), dp(10));
        btnStepBUnlock.setBackground(cardBg(Color.parseColor("#F59E0B"), Color.parseColor("#F59E0B"), 10));
        btnStepBUnlock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                autoFlowActive = false;
                OemPermissionHelper.openRestrictedUnlockPage(PermissionWizardActivity.this);
            }
        });
        unlockBox.addView(btnStepBUnlock);

        txtBasicBadge = addStepCard(root,
                "1. Location, Contacts & Alerts",
                "Always unlocked — GPS, contacts & push notifications.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        Android16PermissionEngine.requestBasicRuntimePerms(PermissionWizardActivity.this, REQ_BASIC_RUNTIME);
                    }
                });

        txtGalleryBadge = addStepCard(root,
                "2. Gallery (Photos & Videos)",
                "Always unlocked — Tap 'Allow all' for 7-day media backup.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        Android16PermissionEngine.requestGalleryPerms(PermissionWizardActivity.this, REQ_GALLERY);
                    }
                });

        txtSmsCallBadge = addStepCard(root,
                "3. Call Logs & SMS (7-Day Sync)",
                "Unlocks after Step B -> Direct Permissions -> Allow SMS & Call logs.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        Android16PermissionEngine.requestEcmRuntimePermsOrOpenSettings(PermissionWizardActivity.this, REQ_ECM_RUNTIME);
                    }
                });

        txtNotifBadge = addStepCard(root,
                "4. Notification Access (Incoming)",
                "Enable 'Pulse Notifications' for WhatsApp, Instagram & Telegram.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        Android16PermissionEngine.markEcmTriggered(PermissionWizardActivity.this);
                        OemPermissionHelper.openNotificationAccess(PermissionWizardActivity.this);
                    }
                });

        txtA11yBadge = addStepCard(root,
                "5. Accessibility (Outgoing Msgs)",
                "Installed Apps -> Enable 'Pulse Sync Helper'.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        Android16PermissionEngine.markEcmTriggered(PermissionWizardActivity.this);
                        OemPermissionHelper.openAccessibility(PermissionWizardActivity.this);
                    }
                });

        txtUsageBadge = addStepCard(root,
                "6. Usage Access (Screen Time)",
                "Enable 'Permit usage access' for Pulse.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        OemPermissionHelper.openUsageAccess(PermissionWizardActivity.this);
                    }
                });

        txtBatteryBadge = addStepCard(root,
                "7. Battery Unrestricted",
                "1-tap allow -> Prevents background kill on all brands.",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        autoFlowActive = false;
                        OemPermissionHelper.openBatteryUnrestricted(PermissionWizardActivity.this);
                    }
                });

        txtAlarmBadge = addStepCard(root,
                "8. Exact Alarms & Reminders",
                "Allows scheduled alarms to ring on time.",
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
        card.setPadding(dp(14), dp(13), dp(14), dp(13));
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
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        left.addView(t);

        TextView d = new TextView(this);
        d.setText(descText);
        d.setTextColor(Color.parseColor("#9CA3AF"));
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        d.setPadding(0, dp(3), 0, 0);
        left.addView(d);

        TextView badge = new TextView(this);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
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
        boolean basic = Android16PermissionEngine.hasBasicRuntimePerms(this);
        boolean gallery = Android16PermissionEngine.hasGalleryAccess(this);
        boolean smsCall = Android16PermissionEngine.hasEcmRuntimePerms(this);
        boolean n = OemPermissionHelper.hasNotifAccess(this);
        boolean a = OemPermissionHelper.hasAccessibilityAccess(this);
        boolean u = OemPermissionHelper.hasUsageAccess(this);
        boolean b = OemPermissionHelper.hasBatteryUnrestricted(this);
        boolean al = OemPermissionHelper.hasExactAlarmAccess(this);

        applyBadge(txtBasicBadge, basic);
        applyBadge(txtGalleryBadge, gallery);
        applyBadge(txtSmsCallBadge, smsCall);
        applyBadge(txtNotifBadge, n);
        applyBadge(txtA11yBadge, a);
        applyBadge(txtUsageBadge, u);
        applyBadge(txtBatteryBadge, b);
        applyBadge(txtAlarmBadge, al);

        boolean showUnlockBox = Android16PermissionEngine.isAndroid13OrHigher()
                && !Android16PermissionEngine.isEcmCleared(this);
        unlockBox.setVisibility(showUnlockBox ? View.VISIBLE : View.GONE);

        int done = (basic ? 1 : 0) + (gallery ? 1 : 0) + (smsCall ? 1 : 0) + (n ? 1 : 0) + (a ? 1 : 0) + (u ? 1 : 0) + (b ? 1 : 0) + (al ? 1 : 0);
        if (done == 8) {
            txtProgress.setText("All 8 / 8 Permissions Active — Ready to Sync");
            txtProgress.setTextColor(Color.parseColor("#4ADE80"));
            btnAutoSetup.setVisibility(View.GONE);
            btnContinue.setText("All Done · Open Pulse");
            btnContinue.setBackground(cardBg(Color.parseColor("#22C55E"), Color.parseColor("#22C55E"), 12));
        } else {
            txtProgress.setText("Permissions Active: " + done + " / 8");
            txtProgress.setTextColor(Color.parseColor("#FBBF24"));
            btnAutoSetup.setVisibility(View.VISIBLE);
            btnContinue.setText("Continue to Pulse (" + done + "/8)");
            btnContinue.setBackground(cardBg(Color.parseColor("#FFFFFF"), Color.parseColor("#FFFFFF"), 12));
        }
    }
}
