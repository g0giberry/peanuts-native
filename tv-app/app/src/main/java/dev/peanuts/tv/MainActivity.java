// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.Locale;

import dev.peanuts.tv.TvReceiverPolicy.DisplayPref;
import dev.peanuts.tv.TvReceiverPolicy.HudMode;
import dev.peanuts.tv.TvReceiverPolicy.LatencyPreset;
import dev.peanuts.tv.TvReceiverPolicy.StreamState;

/**
 * Lean Android TV UI Activity for Peanuts TV Cast. All UDP transport, session locking,
 * decoder setup, frame pacing, and audio playback live in {@link TvSessionController}.
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, TvSessionController.Listener {
    private static final String TAG = "PeanutsTv";
    private static final long WATCHDOG_TICK_MS = 500L;
    private static final long VSYNC_POLL_MS = 500L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TvSessionController controller;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private boolean audioFocusHeld;

    // Views
    private SurfaceView surfaceView;
    private TvPeanutBackgroundView peanutBg;
    private View idleView;
    private TextView idleDeviceName;
    private View idleMdnsDot;
    private TextView idleMdnsText;
    private TextView idleAddress;
    private TextView idlePresetSummary;
    private TextView idleVersionTag;
    private TextView idleSettingsBtn;

    private View preparingView;
    private TextView prepGameTitle;
    private ProgressBar prepBar;
    private TextView prepStatus;

    private View pausedOverlay;
    private TextView pausedDetail;
    private TextView hud;
    private TextView backToast;
    private TextView qualityToast;

    private View settingsOverlay;
    private TextView settingsSubtitle;
    private TextView settingsBuildInfo;
    private View rowHud;
    private TextView valHud;
    private View rowLatency;
    private TextView valLatency;
    private View rowDisplay;
    private TextView valDisplay;
    private View rowRefresh;
    private View rowDisconnect;

    // Preferences & UI state
    private volatile HudMode hudMode = HudMode.AUTO;
    private volatile LatencyPreset latencyPreset = LatencyPreset.LOW_LATENCY;
    private volatile DisplayPref displayPref = DisplayPref.NATIVE;
    private boolean beaconActive;
    private String deviceDisplayName = "Peanuts TV";
    private boolean hudManualHidden;
    private boolean lockHudShownForEpoch;
    private long lastBackPressMs;

    private void syncMode(Display.Mode m) {
        if (m != null && m.getPhysicalWidth() > 0 && m.getPhysicalHeight() > 0 && controller != null) {
            controller.updateDisplayMode(m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate());
        }
    }

    private final Choreographer.FrameCallback vsyncCallback = frameTimeNanos -> {
        Display d = currentDisplay();
        if (d != null) syncMode(d.getMode());
        if (controller != null) controller.updateVsync(frameTimeNanos, d != null ? d.getRefreshRate() : 0f);
    };

    private final Runnable vsyncPollTask = new Runnable() {
        @Override public void run() {
            if (controller == null || !controller.isRunning()) return;
            Choreographer.getInstance().postFrameCallback(vsyncCallback);
            ui.postDelayed(this, VSYNC_POLL_MS);
        }
    };

    private final Runnable watchdogTask = new Runnable() {
        @Override public void run() {
            if (controller != null) controller.evaluateWatchdogTick();
            ui.postDelayed(this, WATCHDOG_TICK_MS);
        }
    };

    private final Runnable autoHideHudTask = () -> {
        if (controller != null && controller.state() != StreamState.IDLE
                && TvReceiverPolicy.shouldAutoHideHud(hudMode) && hud != null) {
            hud.setVisibility(View.GONE);
        }
    };

    private final Runnable hideBackToastTask = () -> { if (backToast != null) backToast.setVisibility(View.GONE); };
    private final Runnable hideQualityToastTask = () -> { if (qualityToast != null) qualityToast.setVisibility(View.GONE); };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        hudMode = TvPrefs.hudMode(this);
        latencyPreset = TvPrefs.latencyPreset(this);
        displayPref = TvPrefs.displayPref(this);
        deviceDisplayName = TvCastBeacon.resolveFriendlyName(this);
        controller = new TvSessionController(this, latencyPreset, this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        // Idle screen allows OLED TV screensavers; FLAG_KEEP_SCREEN_ON is added only while PREPARING/STREAMING.
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applyDisplayMode();
        hideSystemUi();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(TvLook.BG);

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, matchParent());

        peanutBg = new TvPeanutBackgroundView(this);
        root.addView(peanutBg, matchParent());

        idleView = buildIdleView();
        root.addView(idleView, matchParent());

        preparingView = buildPreparingView();
        preparingView.setVisibility(View.GONE);
        root.addView(preparingView, matchParent());

        pausedOverlay = buildPausedOverlay();
        pausedOverlay.setVisibility(View.GONE);
        root.addView(pausedOverlay, matchParent());

        hud = buildHud();
        hud.setVisibility(View.GONE);
        int margin = TvLook.dp(this, 18);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        hp.leftMargin = margin;
        hp.topMargin = margin;
        root.addView(hud, hp);

        backToast = buildBackToast();
        backToast.setVisibility(View.GONE);
        FrameLayout.LayoutParams btp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        btp.bottomMargin = TvLook.dp(this, 32);
        root.addView(backToast, btp);

        qualityToast = buildQualityToast();
        qualityToast.setVisibility(View.GONE);
        FrameLayout.LayoutParams qtp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        qtp.topMargin = TvLook.dp(this, 24);
        root.addView(qualityToast, qtp);

        settingsOverlay = buildSettingsOverlay();
        settingsOverlay.setVisibility(View.GONE);
        root.addView(settingsOverlay, matchParent());

        setContentView(root);
        peanutBg.setRunning(true);
        refreshIdleUi();
        refreshSettingsUi();
        if (idleSettingsBtn != null) idleSettingsBtn.requestFocus();
    }

    @SuppressWarnings("deprecation")
    private Display currentDisplay() {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Display d = getDisplay();
                if (d != null) return d;
            }
            WindowManager wm = getWindowManager();
            return wm != null ? wm.getDefaultDisplay() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private String formattedDisplayPref() {
        Display d = currentDisplay();
        Display.Mode m = d != null ? d.getMode() : null;
        if (m == null) return displayPref.label;
        syncMode(m);
        return TvReceiverPolicy.formatDisplayPrefLabel(displayPref, m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate());
    }

    private static String buildTagString() {
        return "v" + BuildConfig.VERSION_NAME
                + " (" + BuildConfig.TV_BRANCH + "@" + BuildConfig.TV_COMMIT + ")"
                + "  |  proto v" + BuildConfig.PROTOCOL_VERSION;
    }

    private View buildIdleView() {
        FrameLayout wrap = new FrameLayout(this);
        int pad = TvLook.dp(this, 36);
        wrap.setPadding(pad, pad, pad, pad);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(TvLook.card(TvLook.SHEET, TvLook.PEANUT, Math.max(2, TvLook.dp(this, 1.5f)), TvLook.dp(this, 20)));
        int cp = TvLook.dp(this, 28);
        card.setPadding(cp, cp, cp, cp);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(buildPeanutBadge(56));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tcp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tcp.leftMargin = TvLook.dp(this, 16);

        TextView title = new TextView(this);
        title.setText("Peanuts TV");
        title.setTextColor(TvLook.TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        titleCol.addView(title);

        idleDeviceName = new TextView(this);
        idleDeviceName.setTextColor(TvLook.TAN);
        idleDeviceName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        titleCol.addView(idleDeviceName);
        header.addView(titleCol, tcp);

        LinearLayout statusPill = new LinearLayout(this);
        statusPill.setOrientation(LinearLayout.HORIZONTAL);
        statusPill.setGravity(Gravity.CENTER_VERTICAL);
        statusPill.setBackground(TvLook.card(TvLook.CARD, TvLook.HAIRLINE, Math.max(1, TvLook.dp(this, 1)), TvLook.dp(this, 999)));
        statusPill.setPadding(TvLook.dp(this, 12), TvLook.dp(this, 6), TvLook.dp(this, 12), TvLook.dp(this, 6));

        idleMdnsDot = new View(this);
        int dotSize = TvLook.dp(this, 8);
        LinearLayout.LayoutParams dpLp = new LinearLayout.LayoutParams(dotSize, dotSize);
        dpLp.rightMargin = TvLook.dp(this, 8);
        statusPill.addView(idleMdnsDot, dpLp);

        idleMdnsText = new TextView(this);
        idleMdnsText.setTextColor(TvLook.TEXT);
        idleMdnsText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusPill.addView(idleMdnsText);
        header.addView(statusPill);
        card.addView(header);

        LinearLayout addrBox = new LinearLayout(this);
        addrBox.setOrientation(LinearLayout.VERTICAL);
        addrBox.setBackground(TvLook.card(TvLook.CARD, TvLook.PEANUT, Math.max(1, TvLook.dp(this, 1)), TvLook.dp(this, 14)));
        addrBox.setPadding(TvLook.dp(this, 18), TvLook.dp(this, 14), TvLook.dp(this, 18), TvLook.dp(this, 14));
        LinearLayout.LayoutParams abp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        abp.topMargin = TvLook.dp(this, 20);

        addrBox.addView(sectionLabel("MANUAL IP ADDRESS"));

        idleAddress = new TextView(this);
        idleAddress.setTextColor(TvLook.YELLOW);
        idleAddress.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        idleAddress.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = TvLook.dp(this, 4);
        addrBox.addView(idleAddress, alp);

        idlePresetSummary = new TextView(this);
        idlePresetSummary.setTextColor(TvLook.QUIET);
        idlePresetSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = TvLook.dp(this, 6);
        addrBox.addView(idlePresetSummary, plp);
        card.addView(addrBox, abp);

        TextView tipsHead = sectionLabel("HOW TO CONNECT");
        LinearLayout.LayoutParams thp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        thp.topMargin = TvLook.dp(this, 20);
        card.addView(tipsHead, thp);

        String[] tips = {
                "1. Open a game in Peanuts Native on your handheld.",
                "2. Open the in-game menu, go to Display -> Cast to TV, and pick this TV.",
                "3. Best latency: wired Ethernet on TV, 5 GHz / 6 GHz Wi-Fi on handheld, and TV Game Mode."
        };
        for (String line : tips) {
            TextView tv = new TextView(this);
            tv.setText(line);
            tv.setTextColor(TvLook.QUIET);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = TvLook.dp(this, 6);
            card.addView(tv, tlp);
        }

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fp.topMargin = TvLook.dp(this, 22);

        idleSettingsBtn = new TextView(this);
        idleSettingsBtn.setText("Settings");
        idleSettingsBtn.setTextColor(TvLook.TEXT);
        idleSettingsBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        idleSettingsBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        idleSettingsBtn.setBackground(TvLook.focusableRow(this, TvLook.CARD, 999));
        idleSettingsBtn.setPadding(TvLook.dp(this, 20), TvLook.dp(this, 10), TvLook.dp(this, 20), TvLook.dp(this, 10));
        idleSettingsBtn.setFocusable(true);
        idleSettingsBtn.setClickable(true);
        idleSettingsBtn.setOnClickListener(v -> openSettings());
        footer.addView(idleSettingsBtn);

        LinearLayout metaCol = new LinearLayout(this);
        metaCol.setOrientation(LinearLayout.VERTICAL);
        metaCol.setGravity(Gravity.END);
        LinearLayout.LayoutParams rhl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rhl.leftMargin = TvLook.dp(this, 16);

        TextView remoteHint = new TextView(this);
        remoteHint.setText("While casting: OK toggles HUD  |  Menu / Down opens settings  |  Back x2 disconnects");
        remoteHint.setTextColor(TvLook.QUIET);
        remoteHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        remoteHint.setGravity(Gravity.END);
        metaCol.addView(remoteHint);

        idleVersionTag = new TextView(this);
        idleVersionTag.setTextColor(TvLook.TAN);
        idleVersionTag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        idleVersionTag.setTypeface(Typeface.MONOSPACE);
        idleVersionTag.setGravity(Gravity.END);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.topMargin = TvLook.dp(this, 4);
        metaCol.addView(idleVersionTag, vlp);

        footer.addView(metaCol, rhl);
        card.addView(footer, fp);

        int maxW = Math.min(TvLook.dp(this, 700), getResources().getDisplayMetrics().widthPixels - pad * 2);
        wrap.addView(card, new FrameLayout.LayoutParams(maxW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return wrap;
    }

    private View buildPreparingView() {
        FrameLayout wrap = new FrameLayout(this);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(TvLook.card(TvLook.SHEET, TvLook.PEANUT, Math.max(2, TvLook.dp(this, 1.5f)), TvLook.dp(this, 20)));
        int cp = TvLook.dp(this, 32);
        card.setPadding(cp + TvLook.dp(this, 12), cp, cp + TvLook.dp(this, 12), cp);

        card.addView(buildPeanutBadge(68));

        TextView head = new TextView(this);
        head.setText("Preparing shaders");
        head.setTextColor(TvLook.TEXT);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        head.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.topMargin = TvLook.dp(this, 16);
        card.addView(head, hp);

        prepGameTitle = new TextView(this);
        prepGameTitle.setTextColor(TvLook.TAN);
        prepGameTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.topMargin = TvLook.dp(this, 6);
        card.addView(prepGameTitle, glp);

        prepBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        prepBar.setMax(100);
        prepBar.setProgress(0);
        prepBar.setIndeterminate(true);
        prepBar.setProgressDrawable(TvLook.round(TvLook.YELLOW, TvLook.dp(this, 999)));
        android.graphics.drawable.ClipDrawable progClip = new android.graphics.drawable.ClipDrawable(
                TvLook.round(TvLook.YELLOW, TvLook.dp(this, 999)), Gravity.START,
                android.graphics.drawable.ClipDrawable.HORIZONTAL);
        android.graphics.drawable.LayerDrawable layers = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[] {
                TvLook.round(TvLook.CARD, TvLook.dp(this, 999)), progClip
        });
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        prepBar.setProgressDrawable(layers);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(TvLook.dp(this, 360), TvLook.dp(this, 12));
        bp.topMargin = TvLook.dp(this, 20);
        card.addView(prepBar, bp);

        prepStatus = new TextView(this);
        prepStatus.setText("Starting game...");
        prepStatus.setTextColor(TvLook.YELLOW);
        prepStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        prepStatus.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        prepStatus.setFontFeatureSettings("tnum");
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = TvLook.dp(this, 12);
        card.addView(prepStatus, slp);

        TextView note = new TextView(this);
        note.setText("First run for this graphics driver. Back x2 disconnects.");
        note.setTextColor(TvLook.QUIET);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = TvLook.dp(this, 10);
        card.addView(note, nlp);

        wrap.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return wrap;
    }

    private FrameLayout buildPeanutBadge(int sizeDp) {
        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(TvLook.card(TvLook.LEAF, TvLook.YELLOW, Math.max(2, TvLook.dp(this, 1.5f)), TvLook.dp(this, 999)));
        int sz = TvLook.dp(this, sizeDp);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_peanut_happy);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        badge.addView(logo, matchParent());
        int lpPad = TvLook.dp(this, 6);
        badge.setPadding(lpPad, lpPad, lpPad, lpPad);
        badge.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        return badge;
    }

    private View buildPausedOverlay() {
        FrameLayout wrap = new FrameLayout(this);
        wrap.setBackgroundColor(0xB8151618);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(TvLook.card(TvLook.SHEET, TvLook.PEANUT, Math.max(2, TvLook.dp(this, 1.5f)), TvLook.dp(this, 16)));
        int cp = TvLook.dp(this, 24);
        card.setPadding(cp + TvLook.dp(this, 8), cp, cp + TvLook.dp(this, 8), cp);

        TextView title = new TextView(this);
        title.setText("Paused: waiting for handheld...");
        title.setTextColor(TvLook.TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        card.addView(title);

        pausedDetail = new TextView(this);
        pausedDetail.setTextColor(TvLook.TAN);
        pausedDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = TvLook.dp(this, 8);
        card.addView(pausedDetail, dlp);

        TextView hint = new TextView(this);
        hint.setText("OK: HUD  |  Menu / Down: settings  |  Back x2: disconnect");
        hint.setTextColor(TvLook.QUIET);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = TvLook.dp(this, 12);
        card.addView(hint, hlp);

        wrap.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return wrap;
    }

    private TextView buildHud() {
        TextView t = new TextView(this);
        t.setTextColor(TvLook.TEXT);
        t.setBackground(TvLook.card(0xCC202124, TvLook.PEANUT, Math.max(1, TvLook.dp(this, 1)), TvLook.dp(this, 10)));
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        int p = TvLook.dp(this, 12);
        t.setPadding(p, TvLook.dp(this, 8), p, TvLook.dp(this, 8));
        return t;
    }

    private TextView buildToastPill(String text, int strokeColor, int textSp, int padH, int padV) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(TvLook.TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setFocusable(false);
        t.setFocusableInTouchMode(false);
        t.setBackground(TvLook.card(TvLook.SHEET, strokeColor, Math.max(1, TvLook.dp(this, 1.5f)), TvLook.dp(this, 999)));
        t.setPadding(TvLook.dp(this, padH), TvLook.dp(this, padV), TvLook.dp(this, padH), TvLook.dp(this, padV));
        return t;
    }

    private TextView buildBackToast() { return buildToastPill("Press Back again to disconnect", TvLook.YELLOW, 14, 20, 10); }
    private TextView buildQualityToast() { return buildToastPill("", TvLook.PEANUT, 13, 18, 10); }

    private View buildSettingsOverlay() {
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(0x99000000);
        scrim.setOnClickListener(v -> closeSettings());

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(TvLook.card(TvLook.SHEET, TvLook.PEANUT, Math.max(2, TvLook.dp(this, 1.5f)), TvLook.dp(this, 16)));
        int p = TvLook.dp(this, 20);
        panel.setPadding(p, p, p, p);
        panel.setClickable(true);

        panel.addView(sectionLabel("PEANUTS TV SETTINGS"));

        settingsSubtitle = new TextView(this);
        settingsSubtitle.setTextColor(TvLook.QUIET);
        settingsSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = TvLook.dp(this, 4);
        slp.bottomMargin = TvLook.dp(this, 14);
        panel.addView(settingsSubtitle, slp);

        TextView[] vo = new TextView[1];
        rowHud = buildSettingRow(panel, "Stats HUD", vo, () -> cycleHudMode(false), () -> cycleHudMode(true));
        valHud = vo[0];
        rowLatency = buildSettingRow(panel, "Latency & Audio", vo, () -> cycleLatencyPreset(false), () -> cycleLatencyPreset(true));
        valLatency = vo[0];
        rowDisplay = buildSettingRow(panel, "Display Mode", vo, () -> cycleDisplayPref(false), () -> cycleDisplayPref(true));
        valDisplay = vo[0];

        rowRefresh = buildActionRow(panel, "Refresh Stream (IDR)", TvLook.TEXT, () -> {
            controller.requestIdrNow();
            closeSettings();
        });
        rowDisconnect = buildActionRow(panel, "Disconnect Session", TvLook.BAD, () -> {
            closeSettings();
            controller.disconnectToIdle("tv-menu-disconnect");
        });
        buildActionRow(panel, "Close", TvLook.TAN, this::closeSettings);

        settingsBuildInfo = new TextView(this);
        settingsBuildInfo.setTextColor(TvLook.TAN);
        settingsBuildInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        settingsBuildInfo.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams bip = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bip.topMargin = TvLook.dp(this, 8);
        panel.addView(settingsBuildInfo, bip);

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                TvLook.dp(this, 420), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        plp.rightMargin = TvLook.dp(this, 32);
        scrim.addView(panel, plp);
        return scrim;
    }

    private TextView sectionLabel(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(TvLook.TAN);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLetterSpacing(0.08f);
        return t;
    }

    private View buildSettingRow(LinearLayout parent, String label, TextView[] valueOut, Runnable onPrev, Runnable onNext) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(TvLook.focusableRow(this, TvLook.CARD, 12));
        row.setPadding(TvLook.dp(this, 14), TvLook.dp(this, 12), TvLook.dp(this, 14), TvLook.dp(this, 12));
        row.setFocusable(true);
        row.setClickable(true);

        TextView lbl = new TextView(this);
        lbl.setText(label);
        lbl.setTextColor(TvLook.TEXT);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        row.addView(lbl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView val = new TextView(this);
        val.setTextColor(TvLook.YELLOW);
        val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        val.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        row.addView(val);
        valueOut[0] = val;

        row.setOnClickListener(v -> onNext.run());
        row.setOnKeyListener((v, code, e) -> {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) { onPrev.run(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { onNext.run(); return true; }
            }
            return false;
        });

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = TvLook.dp(this, 8);
        parent.addView(row, lp);
        return row;
    }

    private View buildActionRow(LinearLayout parent, String label, int textColor, Runnable onClick) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btn.setBackground(TvLook.focusableRow(this, TvLook.CARD, 12));
        btn.setPadding(TvLook.dp(this, 14), TvLook.dp(this, 12), TvLook.dp(this, 14), TvLook.dp(this, 12));
        btn.setFocusable(true);
        btn.setClickable(true);
        btn.setOnClickListener(v -> onClick.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = TvLook.dp(this, 8);
        parent.addView(btn, lp);
        return btn;
    }

    private void cycleHudMode(boolean forward) {
        hudMode = forward ? hudMode.next() : hudMode.prev();
        TvPrefs.setHudMode(this, hudMode);
        hudManualHidden = false;
        if (controller.state() != StreamState.IDLE) applyHudVisibilityForState();
        refreshSettingsUi();
        refreshIdleUi();
    }

    private void cycleLatencyPreset(boolean forward) {
        latencyPreset = forward ? latencyPreset.next() : latencyPreset.prev();
        TvPrefs.setLatencyPreset(this, latencyPreset);
        controller.setLatencyPreset(latencyPreset);
        refreshSettingsUi();
        refreshIdleUi();
    }

    private void cycleDisplayPref(boolean forward) {
        displayPref = forward ? displayPref.next() : displayPref.prev();
        TvPrefs.setDisplayPref(this, displayPref);
        applyDisplayMode();
        refreshSettingsUi();
        refreshIdleUi();
    }

    private void openSettings() {
        if (settingsOverlay == null) return;
        refreshSettingsUi();
        settingsOverlay.setVisibility(View.VISIBLE);
        if (rowHud != null) rowHud.requestFocus();
    }

    private void closeSettings() {
        if (settingsOverlay == null) return;
        settingsOverlay.setVisibility(View.GONE);
        if (controller.state() == StreamState.IDLE && idleSettingsBtn != null) {
            idleSettingsBtn.requestFocus();
        }
    }

    private void refreshSettingsUi() {
        if (valHud != null) valHud.setText(hudMode.label);
        if (valLatency != null) valLatency.setText(latencyPreset.label + " (" + latencyPreset.bufferMs + " ms)");
        String dispLabel = formattedDisplayPref();
        if (controller != null) controller.updateDisplaySummary(dispLabel);
        if (valDisplay != null) valDisplay.setText(dispLabel);
        boolean active = controller != null && controller.state() != StreamState.IDLE;
        if (rowRefresh != null) rowRefresh.setVisibility(active ? View.VISIBLE : View.GONE);
        if (rowDisconnect != null) rowDisconnect.setVisibility(active ? View.VISIBLE : View.GONE);
        if (settingsSubtitle != null) {
            settingsSubtitle.setText(active
                    ? "Connected to " + controller.lastSender() + "  |  " + deviceDisplayName
                    : deviceDisplayName + "  |  " + TvSessionController.localIpv4() + ":" + TvSessionController.DATA_PORT);
        }
        if (settingsBuildInfo != null) {
            settingsBuildInfo.setText(buildTagString());
        }
    }

    private void refreshIdleUi() {
        if (idleDeviceName != null) idleDeviceName.setText(deviceDisplayName);
        if (idleMdnsDot != null) {
            idleMdnsDot.setBackground(TvLook.round(beaconActive ? TvLook.OK : TvLook.BAD, TvLook.dp(this, 999)));
        }
        if (idleMdnsText != null) {
            idleMdnsText.setText(beaconActive ? "Ready on LAN (discovery active)" : "Manual IP only");
        }
        if (idleAddress != null) {
            idleAddress.setText(TvSessionController.localIpv4() + ":" + TvSessionController.DATA_PORT);
        }
        if (idlePresetSummary != null) {
            idlePresetSummary.setText(formattedDisplayPref() + "  |  " + latencyPreset.label
                    + " (" + latencyPreset.bufferMs + " ms)  |  HUD: " + hudMode.label);
        }
        if (idleVersionTag != null) {
            idleVersionTag.setText(buildTagString());
        }
    }

    private void applyHudVisibilityForState() {
        ui.removeCallbacks(autoHideHudTask);
        if (hud == null) return;
        if (controller.state() == StreamState.IDLE || controller.state() == StreamState.PREPARING
                || hudMode == HudMode.OFF || hudManualHidden) {
            hud.setVisibility(View.GONE);
            return;
        }
        hud.setVisibility(View.VISIBLE);
        if (TvReceiverPolicy.shouldAutoHideHud(hudMode)) {
            ui.postDelayed(autoHideHudTask, TvReceiverPolicy.HUD_AUTO_HIDE_MS);
        }
    }

    private void toggleHud() {
        if (hud == null || controller.state() != StreamState.STREAMING) return;
        ui.removeCallbacks(autoHideHudTask);
        if (hud.getVisibility() == View.VISIBLE) {
            hudManualHidden = true;
            hud.setVisibility(View.GONE);
        } else {
            hudManualHidden = false;
            hud.setVisibility(View.VISIBLE);
            if (TvReceiverPolicy.shouldAutoHideHud(hudMode)) {
                ui.postDelayed(autoHideHudTask, TvReceiverPolicy.HUD_AUTO_HIDE_MS);
            }
        }
    }

    private void requestAudioFocus() {
        if (audioManager == null || audioFocusHeld) return;
        if (audioFocusRequest == null) {
            audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .build();
        }
        try {
            int res = audioManager.requestAudioFocus(audioFocusRequest);
            audioFocusHeld = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        } catch (RuntimeException ignored) {}
    }

    private void abandonAudioFocus() {
        if (audioManager == null || !audioFocusHeld || audioFocusRequest == null) return;
        try { audioManager.abandonAudioFocusRequest(audioFocusRequest); } catch (RuntimeException ignored) {}
        audioFocusHeld = false;
    }

    private void setKeepScreenOn(boolean on) {
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void applyDisplayMode() {
        try {
            Display d = currentDisplay();
            if (d == null) return;
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            if (displayPref == DisplayPref.NATIVE) {
                lp.preferredDisplayModeId = 0;
                getWindow().setAttributes(lp);
                Log.i(TAG, "display mode preference set to TV Native");
            } else {
                Display.Mode best = null;
                float bestDiff = Float.MAX_VALUE;
                for (Display.Mode m : d.getSupportedModes()) {
                    if (m.getPhysicalWidth() == 1920 && m.getPhysicalHeight() == 1080) {
                        float diff = Math.abs(m.getRefreshRate() - 60.0f);
                        if (diff < bestDiff) {
                            bestDiff = diff;
                            best = m;
                        }
                    }
                }
                if (best != null) {
                    lp.preferredDisplayModeId = best.getModeId();
                    getWindow().setAttributes(lp);
                }
            }
            if (controller != null && controller.isRunning()) {
                Choreographer.getInstance().postFrameCallback(vsyncCallback);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "applyDisplayMode failed: " + e.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    // ---- TvSessionController.Listener ----

    @Override public void onBeaconState(boolean active, String displayName) {
        ui.post(() -> {
            beaconActive = active;
            if (displayName != null && !displayName.isEmpty()) deviceDisplayName = displayName;
            refreshIdleUi();
            refreshSettingsUi();
        });
    }

    @Override public void onStateChanged(StreamState state) {
        ui.post(() -> {
            boolean keepAwake = (state == StreamState.PREPARING || state == StreamState.STREAMING);
            setKeepScreenOn(keepAwake);
            boolean showBg = (state == StreamState.IDLE || state == StreamState.PREPARING);
            if (peanutBg != null) {
                peanutBg.setVisibility(showBg ? View.VISIBLE : View.GONE);
                peanutBg.setRunning(showBg);
            }
            if (state == StreamState.PREPARING) {
                if (pausedOverlay != null) pausedOverlay.setVisibility(View.GONE);
            } else if (state == StreamState.STREAMING) {
                if (pausedOverlay != null) pausedOverlay.setVisibility(View.GONE);
            }
            refreshSettingsUi();
        });
    }

    @Override public void onPrewarmProgress(int done, int total, String gameTitle) {
        ui.post(() -> {
            if (controller.state() != StreamState.PREPARING) return;
            if (idleView != null) idleView.setVisibility(View.GONE);
            if (pausedOverlay != null) pausedOverlay.setVisibility(View.GONE);
            if (preparingView != null) preparingView.setVisibility(View.VISIBLE);
            String title = (gameTitle == null || gameTitle.isEmpty()) ? "Game" : gameTitle;
            if (prepGameTitle != null) prepGameTitle.setText(title);
            if (total <= 0) {
                if (prepBar != null) prepBar.setIndeterminate(true);
                if (prepStatus != null) prepStatus.setText("Starting " + title + "...");
            } else {
                int clamped = Math.min(done, total);
                int pct = (int) ((100L * clamped) / total);
                if (prepBar != null) {
                    prepBar.setIndeterminate(false);
                    prepBar.setMax(total);
                    prepBar.setProgress(clamped);
                }
                if (prepStatus != null) {
                    prepStatus.setText(String.format(Locale.US, "%,d / %,d  (%d%%)", clamped, total, pct));
                }
            }
        });
    }

    @Override public void onVideoLocked() {
        ui.post(() -> {
            requestAudioFocus();
            setKeepScreenOn(true);
            if (peanutBg != null) {
                peanutBg.setRunning(false);
                peanutBg.setVisibility(View.GONE);
            }
            if (idleView != null) idleView.setVisibility(View.GONE);
            if (preparingView != null) preparingView.setVisibility(View.GONE);
            if (pausedOverlay != null) pausedOverlay.setVisibility(View.GONE);
            if (!lockHudShownForEpoch) {
                lockHudShownForEpoch = true;
                hudManualHidden = false;
                if (TvReceiverPolicy.shouldShowHudOnLock(hudMode)) applyHudVisibilityForState();
                else if (hud != null) hud.setVisibility(View.GONE);
            }
            refreshSettingsUi();
        });
    }

    @Override public void onPausedCountdown(int remainSec, String sender) {
        ui.post(() -> {
            if (pausedOverlay == null) return;
            if (pausedDetail != null) {
                pausedDetail.setText("No video from " + sender + "  |  Returning to idle in " + remainSec + "s");
            }
            pausedOverlay.setVisibility(View.VISIBLE);
            if (idleView != null) idleView.setVisibility(View.GONE);
        });
    }

    @Override public void onHudStats(String hudText) {
        ui.post(() -> { if (hud != null) hud.setText(hudText); });
    }

    @Override public void onTopToast(String message) {
        ui.post(() -> {
            if (qualityToast == null || message == null || message.isEmpty()) return;
            qualityToast.setText(message);
            qualityToast.setVisibility(View.VISIBLE);
            ui.removeCallbacks(hideQualityToastTask);
            ui.postDelayed(hideQualityToastTask, TvReceiverPolicy.QUALITY_HINT_HIDE_MS);
        });
    }

    @Override public void onResetToIdle() {
        ui.post(() -> {
            ui.removeCallbacks(autoHideHudTask);
            ui.removeCallbacks(hideBackToastTask);
            ui.removeCallbacks(hideQualityToastTask);
            abandonAudioFocus();
            setKeepScreenOn(false);
            lockHudShownForEpoch = false;
            hudManualHidden = false;
            lastBackPressMs = 0L;
            if (backToast != null) backToast.setVisibility(View.GONE);
            if (qualityToast != null) qualityToast.setVisibility(View.GONE);
            if (preparingView != null) preparingView.setVisibility(View.GONE);
            if (pausedOverlay != null) pausedOverlay.setVisibility(View.GONE);
            if (hud != null) hud.setVisibility(View.GONE);
            if (peanutBg != null) {
                peanutBg.setVisibility(View.VISIBLE);
                peanutBg.setRunning(true);
            }
            if (idleView != null) idleView.setVisibility(View.VISIBLE);
            refreshIdleUi();
            refreshSettingsUi();
            if ((settingsOverlay == null || settingsOverlay.getVisibility() != View.VISIBLE)
                    && idleSettingsBtn != null) {
                idleSettingsBtn.requestFocus();
            }
        });
    }

    // ---- Key handling ----

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                boolean open = settingsOverlay != null && settingsOverlay.getVisibility() == View.VISIBLE;
                if (open) closeSettings();
                else openSettings();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        boolean settingsOpen = settingsOverlay != null && settingsOverlay.getVisibility() == View.VISIBLE;
        if (settingsOpen) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
                closeSettings();
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }

        if (controller.state() != StreamState.IDLE) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                    || keyCode == KeyEvent.KEYCODE_ENTER
                    || keyCode == KeyEvent.KEYCODE_INFO
                    || keyCode == KeyEvent.KEYCODE_I) {
                toggleHud();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                openSettings();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                long now = SystemClock.elapsedRealtime();
                if (TvReceiverPolicy.isDoubleBackConfirm(now, lastBackPressMs)) {
                    lastBackPressMs = 0L;
                    ui.removeCallbacks(hideBackToastTask);
                    if (backToast != null) backToast.setVisibility(View.GONE);
                    controller.disconnectToIdle("tv-back-disconnect");
                } else {
                    lastBackPressMs = now;
                    if (backToast != null) {
                        backToast.setVisibility(View.VISIBLE);
                        ui.removeCallbacks(hideBackToastTask);
                        ui.postDelayed(hideBackToastTask, TvReceiverPolicy.BACK_DOUBLE_PRESS_MS);
                    }
                }
                return true;
            }
        } else if (keyCode == KeyEvent.KEYCODE_BACK) {
            finish();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ---- Surface & lifecycle ----

    @Override public void surfaceCreated(SurfaceHolder holder) {
        Surface s = holder.getSurface();
        if (Build.VERSION.SDK_INT >= 30) {
            try { s.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE); } catch (RuntimeException ignored) {}
        }
        controller.setSurface(s);
        controller.start();
        ui.removeCallbacks(watchdogTask);
        ui.postDelayed(watchdogTask, WATCHDOG_TICK_MS);
        ui.removeCallbacks(vsyncPollTask);
        Choreographer.getInstance().postFrameCallback(vsyncCallback);
        ui.postDelayed(vsyncPollTask, VSYNC_POLL_MS);
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        controller.setSurface(holder.getSurface());
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        ui.removeCallbacks(watchdogTask);
        ui.removeCallbacks(vsyncPollTask);
        ui.removeCallbacks(autoHideHudTask);
        controller.stop();
        controller.setSurface(null);
    }

    @Override protected void onStop() {
        abandonAudioFocus();
        if (peanutBg != null) peanutBg.setRunning(false);
        if (controller.state() != StreamState.IDLE) {
            controller.disconnectToIdle("activity-stop");
        }
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        if (peanutBg != null && (controller.state() == StreamState.IDLE || controller.state() == StreamState.PREPARING)) {
            peanutBg.setRunning(true);
        }
    }

    @Override protected void onDestroy() {
        abandonAudioFocus();
        ui.removeCallbacksAndMessages(null);
        controller.shutdown();
        super.onDestroy();
    }

    private static FrameLayout.LayoutParams matchParent() {
        return new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }
}
