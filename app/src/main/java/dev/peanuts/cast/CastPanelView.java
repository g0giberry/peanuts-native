// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

import dev.peanuts.ingame.Cards;
import dev.peanuts.ingame.Look;
import dev.peanuts.ingame.Pop;
import dev.peanuts.ingame.Row;
import dev.peanuts.ui.Sheet;

/**
 * In-game "Cast to TV" section mounted at the top of {@code SidePanel}'s Display tab.
 * Built with {@link Cards}, {@link Row}, and {@link Pop} so every row is a single controller focus
 * stop aligned with the overhauled in-game menu. Automatically starts {@link TvCastBrowser} only
 * while visible and idle, preserves controller focus across async mDNS updates, and routes Manual
 * IP and infrequent Cast options through {@link Pop#sheet} + {@link Pop#show}.
 */
public final class CastPanelView extends LinearLayout {
    private static final long DISCOVERY_TIPS_DELAY_MS = 5000L;
    private static final long RES_SWITCH_DEBOUNCE_MS = 350L;

    public interface Host {
        boolean isCasting();
        boolean isConnecting();
        String connectingTarget();
        String targetLabel();
        String statsSummary();
        String poorQualityNote();
        CastHandheldOverlay.Mode handheldMode();
        boolean companionAvailable();
        boolean canAutoDocked();
        boolean isHandheldModeNow();
        void onAutoDockedChanged(boolean enabled);
        boolean isPrivateAudioConnected();
        boolean isOn24GhzWifi();
        void onAudioRouteChanged(CastPolicy.AudioRoute route);
        void runConnectionTest(String host, int controlPort, String targetName, Consumer<String> onDone);
        void exportDiagnostics(String host, int controlPort, String targetName, boolean share);
        void startCast(String host, int videoPort, int controlPort, int audioPort,
                       String displayName, String serviceName, int bitrateMbps, int tvHeight);
        void stopCast();
        void setHandheldMode(CastHandheldOverlay.Mode mode);
        void requestIdr();
        int activeBitrateMbps();
        boolean isAuto720p();
        void setBitrateMbps(int bitrateMbps);
        void closePanel();
        float textScale();
        int rowPx();
        int rowsWidth();
        void setStateListener(Runnable onChange);
    }

    private final Activity act;
    private final Host host;
    private final TvCastBrowser browser;
    private final LinearLayout body;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final WeakHashMap<View, String> focusKeys = new WeakHashMap<>();
    private final Map<String, View> byFocusKey = new HashMap<>();

    private List<TvCastBrowser.Found> discovered = Collections.emptyList();
    private boolean visible;
    private boolean browsing;
    private boolean showDiscoveryTips;
    private int bitrateMbps;
    private TextView liveStatsView;
    private boolean lastCastingState;
    private boolean lastConnectingState;
    private int lastActiveBitrate;
    private boolean lastAuto720p;
    private String lastPoorQualityNote;
    private int pendingBitrateMbps = -1;

    private final Runnable applyPendingBitrateTask = () -> {
        int br = pendingBitrateMbps;
        pendingBitrateMbps = -1;
        if (br > 0) CastPanelView.this.host.setBitrateMbps(br);
    };

    private final Runnable discoveryTipsTask = () -> {
        if (browsing && discovered.isEmpty() && !CastPanelView.this.host.isCasting()) {
            showDiscoveryTips = true;
            rebuild();
        }
    };

    public CastPanelView(Activity act, Host host) {
        super(act);
        this.act = act;
        this.host = host;
        setOrientation(VERTICAL);

        bitrateMbps = CastPrefs.bitrateMbps(act);

        browser = new TvCastBrowser(act, list -> {
            discovered = list;
            if (!list.isEmpty()) {
                showDiscoveryTips = false;
                ui.removeCallbacks(discoveryTipsTask);
            }
            if (!host.isCasting()) rebuild();
        });

        body = new LinearLayout(act);
        body.setOrientation(VERTICAL);
        addView(body, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        lastCastingState = host.isCasting();
        lastConnectingState = host.isConnecting();
        lastActiveBitrate = host.activeBitrateMbps();
        lastAuto720p = host.isAuto720p();
        lastPoorQualityNote = host.poorQualityNote();
        rebuild();
    }

    @Override public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        visible = isVisible;
        syncLifecycle();
    }

    @Override protected void onDetachedFromWindow() {
        visible = false;
        syncLifecycle();
        super.onDetachedFromWindow();
    }

    private void syncLifecycle() {
        if (visible) {
            host.setStateListener(this::onHostChanged);
            if (!host.isCasting()) startBrowsing();
            else stopBrowsing();
            rebuild();
        } else {
            flushPendingBitrate();
            host.setStateListener(null);
            stopBrowsing();
        }
    }

    private void flushPendingBitrate() {
        ui.removeCallbacks(applyPendingBitrateTask);
        int br = pendingBitrateMbps;
        pendingBitrateMbps = -1;
        if (br > 0) host.setBitrateMbps(br);
    }

    private void startBrowsing() {
        if (browsing) return;
        browsing = true;
        showDiscoveryTips = false;
        ui.removeCallbacks(discoveryTipsTask);
        ui.postDelayed(discoveryTipsTask, DISCOVERY_TIPS_DELAY_MS);
        browser.start();
    }

    private void stopBrowsing() {
        if (!browsing) return;
        browsing = false;
        showDiscoveryTips = false;
        ui.removeCallbacks(discoveryTipsTask);
        browser.stop();
        discovered = Collections.emptyList();
    }

    private void onHostChanged() {
        boolean nowCasting = host.isCasting();
        boolean nowConnecting = host.isConnecting();
        int nowActiveBr = host.activeBitrateMbps();
        boolean nowAuto720p = host.isAuto720p();
        String nowPoor = host.poorQualityNote();
        boolean activeMetaChanged = nowCasting
                && (nowActiveBr != lastActiveBitrate
                        || nowAuto720p != lastAuto720p
                        || !java.util.Objects.equals(nowPoor, lastPoorQualityNote));
        if (nowCasting != lastCastingState || nowConnecting != lastConnectingState || activeMetaChanged) {
            lastCastingState = nowCasting;
            lastConnectingState = nowConnecting;
            lastActiveBitrate = nowActiveBr;
            lastAuto720p = nowAuto720p;
            lastPoorQualityNote = nowPoor;
            if (visible) {
                if (nowCasting) stopBrowsing();
                else startBrowsing();
            }
            rebuild();
        } else if (nowCasting && liveStatsView != null) {
            String s = host.statsSummary();
            liveStatsView.setText(s == null || s.isEmpty() ? "Starting encoder..." : s);
        }
    }

    private void registerFocus(View v, String key) {
        focusKeys.put(v, key);
        byFocusKey.put(key, v);
    }

    private void rebuild() {
        View focused = body.findFocus();
        String savedKey = focused != null ? focusKeys.get(focused) : null;
        boolean restoreFocus = savedKey != null && !isInTouchMode();

        body.removeAllViews();
        byFocusKey.clear();
        focusKeys.clear();
        liveStatsView = null;

        Cards cards = new Cards(act, body, host.textScale(), host.rowPx(), host.rowsWidth(), line -> {});
        if (host.isCasting()) {
            buildActive(cards);
        } else {
            buildIdle(cards);
        }
        Row options = cards.open(0, "settings", "Cast options",
                "Audio route, behavior toggles, connection test, and diagnostics.",
                "",
                this::openOptionsDialog);
        registerFocus(options, "options");

        if (restoreFocus) {
            View target = byFocusKey.get(savedKey);
            if (target == null) {
                ArrayList<View> all = body.getFocusables(View.FOCUS_FORWARD);
                if (!all.isEmpty()) target = all.get(0);
            }
            if (target != null) {
                target.requestFocus();
            }
        }
    }

    private void buildIdle(Cards cards) {
        bitrateMbps = CastPrefs.bitrateMbps(act);
        cards.section("Cast to TV");

        if (host.isConnecting()) {
            cards.note("Connecting to " + host.connectingTarget() + "...");
            Row cancel = cards.open(0, "stop", "Cancel",
                    "Cancel the connection attempt and stay on the handheld.",
                    "",
                    host::stopCast).leads(false);
            registerFocus(cancel, "cancel");
        } else if (discovered.isEmpty()) {
            cards.note(showDiscoveryTips
                    ? "No TV found yet. Make sure Peanuts TV is open on the same Wi-Fi network, turn off any VPN or Guest Wi-Fi isolation, or use Manual IP below."
                    : "Looking for Peanuts TV on your Wi-Fi network...");
        } else {
            for (TvCastBrowser.Found tv : discovered) {
                if (!tv.txt.isCompatible()) {
                    Row r = cards.open(0, "tv", tv.txt.name,
                            "Update Peanuts TV and Peanuts Native to match protocol versions.",
                            "Update",
                            () -> {}).leads(false);
                    r.sub(CastPolicy.versionMismatchRowSub(tv.txt.version, TvCastTxt.VERSION));
                    r.setEnabled(false);
                    registerFocus(r, "tv:" + tv.service);
                } else if (tv.txt.busy) {
                    Row r = cards.open(0, "tv", tv.txt.name,
                            "This TV is currently streaming from another handheld.",
                            "Busy",
                            () -> {}).leads(false);
                    r.sub(tv.host + ":" + tv.txt.videoPort + "  In use by another device");
                    r.setEnabled(false);
                    registerFocus(r, "tv:" + tv.service);
                } else {
                    Row r = cards.open(0, "tv", tv.txt.name,
                            "Start casting to " + tv.txt.name + ".",
                            "Cast",
                            () -> {
                                host.startCast(tv.host, tv.txt.videoPort, tv.txt.controlPort,
                                        tv.txt.audioPort, tv.txt.name, tv.service, bitrateMbps, tv.txt.height);
                                host.closePanel();
                            });
                    r.sub(tv.host + ":" + tv.txt.videoPort + "  " + tv.txt.modeSummary());
                    registerFocus(r, "tv:" + tv.service);
                }
            }
        }

        if (!host.isConnecting() && host.isOn24GhzWifi() && bitrateMbps > 8) {
            cards.note("2.4 GHz Wi-Fi detected. Use Low (720p) for smoother casting, or switch to 5 GHz.");
        } else if (!host.isConnecting()) {
            String caution = CastPolicy.highBitrateCaution(bitrateMbps);
            if (caution != null) cards.note(caution);
        }

        buildQualityRow(cards, bitrateMbps);

        String lastIp = CastPrefs.lastManualIp(act);
        Row manual = cards.open(0, "link", "Manual IP",
                "Enter a TV IP address if automatic discovery is blocked.",
                lastIp.isEmpty() ? "Enter" : lastIp,
                this::promptManualIp);
        registerFocus(manual, "manual");
    }

    private void buildActive(Cards cards) {
        cards.section("Cast to TV");

        float text = host.textScale();
        LinearLayout statusBlock = new LinearLayout(act);
        statusBlock.setOrientation(VERTICAL);
        statusBlock.setPadding(Look.dp(act, 14), Look.dp(act, 10), Look.dp(act, 14), Look.dp(act, 6));

        TextView title = new TextView(act);
        title.setText("Casting to " + host.targetLabel());
        title.setTextColor(Look.YELLOW);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14 * text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        statusBlock.addView(title);

        liveStatsView = new TextView(act);
        String stats = host.statsSummary();
        liveStatsView.setText(stats == null || stats.isEmpty() ? "Starting encoder..." : stats);
        liveStatsView.setTextColor(Look.QUIET);
        liveStatsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11 * text);
        liveStatsView.setTypeface(Typeface.MONOSPACE);
        liveStatsView.setPadding(0, Look.dp(act, 4), 0, 0);
        statusBlock.addView(liveStatsView);

        cards.add(statusBlock);

        if (host.canAutoDocked() && !CastPrefs.autoDocked(act) && host.isHandheldModeNow()) {
            cards.note("Game is in Handheld mode (720p). Turn on Docked mode while casting for sharper 1080p.");
        }

        int shownBr = CastPolicy.sanitizeBitrate(host.activeBitrateMbps());
        if (host.isAuto720p()) {
            cards.note("720p TV detected: started at Low (720p) without changing your saved preference. Slide to override.");
        }

        String poorNote = host.poorQualityNote();
        if (poorNote != null) {
            cards.note(poorNote);
        } else if (host.isOn24GhzWifi() && shownBr > 8) {
            cards.note("2.4 GHz Wi-Fi detected. Use Low (720p) for smoother casting, or switch to 5 GHz.");
        } else {
            String caution = CastPolicy.highBitrateCaution(shownBr);
            if (caution != null) cards.note(caution);
        }

        // Live stream quality notched slider (Low restarts encoder at 720p VBR)
        buildQualityRow(cards, shownBr);

        // Handheld display mode segmented choice
        boolean hasComp = host.companionAvailable();
        CastHandheldOverlay.Mode current = host.handheldMode();
        if (hasComp) {
            String[] modes = {"Companion", "Touch", "Blackout"};
            int at = current == CastHandheldOverlay.Mode.COMPANION ? 0
                    : current == CastHandheldOverlay.Mode.TOUCH ? 1 : 2;
            Row modeRow = cards.choice(0, "tv_companion", "Handheld screen",
                    "What shows on the handheld while casting.",
                    modes, at,
                    i -> host.setHandheldMode(i == 0 ? CastHandheldOverlay.Mode.COMPANION
                            : i == 1 ? CastHandheldOverlay.Mode.TOUCH
                            : CastHandheldOverlay.Mode.OLED));
            registerFocus(modeRow, "mode");
        } else {
            String[] modes = {"Touch", "Blackout"};
            int at = current == CastHandheldOverlay.Mode.TOUCH ? 0 : 1;
            Row modeRow = cards.choice(0, "tv_companion", "Handheld screen",
                    "What shows on the handheld while casting.",
                    modes, at,
                    i -> host.setHandheldMode(i == 0 ? CastHandheldOverlay.Mode.TOUCH
                            : CastHandheldOverlay.Mode.OLED));
            modeRow.sub("No companion for this game");
            registerFocus(modeRow, "mode");
        }

        Row idr = cards.open(0, "display", "Refresh TV",
                "Request a fresh keyframe from the encoder.",
                "Sync",
                host::requestIdr).leads(false);
        registerFocus(idr, "idr");

        Row stop = cards.open(0, "stop", "Stop casting",
                "Return video and audio to the handheld.",
                "",
                host::stopCast).leads(false);
        registerFocus(stop, "stop");
    }

    private void buildQualityRow(Cards cards, int currentBr) {
        int idx = qualityIndex(currentBr);
        Row q = cards.notches(0, "quality", "Stream quality",
                qualityHint(currentBr),
                CastPolicy.QUALITY_LABELS,
                idx,
                i -> CastPolicy.qualityValueLabel(CastPolicy.QUALITY_MBPS[i]),
                i -> {
                    int nextBr = CastPolicy.QUALITY_MBPS[i];
                    bitrateMbps = nextBr;
                    CastPrefs.setBitrateMbps(act, nextBr);
                    ui.removeCallbacks(applyPendingBitrateTask);
                    pendingBitrateMbps = -1;
                    if (host.isCasting()) {
                        int activeBr = CastPolicy.sanitizeBitrate(host.activeBitrateMbps());
                        boolean resChange = CastPolicy.streamHeight(nextBr) != CastPolicy.streamHeight(activeBr);
                        if (resChange) {
                            pendingBitrateMbps = nextBr;
                            ui.postDelayed(applyPendingBitrateTask, RES_SWITCH_DEBOUNCE_MS);
                        } else {
                            host.setBitrateMbps(nextBr);
                        }
                    } else {
                        host.setBitrateMbps(nextBr);
                        rebuild();
                    }
                });
        registerFocus(q, "quality");
    }

    private static int qualityIndex(int mbps) {
        for (int i = 0; i < CastPolicy.QUALITY_MBPS.length; i++) {
            if (CastPolicy.QUALITY_MBPS[i] == mbps) return i;
        }
        return 1; // default Balanced (20 Mbps)
    }

    private static String qualityHint(int mbps) {
        return CastPolicy.qualitySummary(mbps) + ". Low uses 720p for 2.4 GHz or weak Wi-Fi.";
    }

    private static final class DiagTarget {
        final String host;
        final int controlPort;
        final String name;

        DiagTarget(String host, int controlPort, String name) {
            this.host = host;
            this.controlPort = controlPort;
            this.name = name;
        }
    }

    private DiagTarget resolveDiagTarget() {
        CastPrefs.SavedTarget saved = CastPrefs.lastTarget(act);
        if (host.isCasting() && saved != null && !saved.host.isEmpty()) {
            return new DiagTarget(saved.host, saved.controlPort, saved.name);
        }
        if (saved != null && !saved.host.isEmpty()) {
            for (TvCastBrowser.Found tv : discovered) {
                if (!tv.txt.isCompatible()) continue;
                boolean svcMatch = !saved.serviceName.isEmpty() && saved.serviceName.equals(tv.service);
                boolean hostMatch = saved.host.equals(tv.host);
                if (svcMatch || hostMatch) {
                    return new DiagTarget(tv.host, tv.txt.controlPort, tv.txt.name);
                }
            }
        }
        for (TvCastBrowser.Found tv : discovered) {
            if (tv.txt.isCompatible()) {
                return new DiagTarget(tv.host, tv.txt.controlPort, tv.txt.name);
            }
        }
        if (saved != null && !saved.host.isEmpty()) {
            return new DiagTarget(saved.host, saved.controlPort, saved.name);
        }
        String lastIp = CastPrefs.lastManualIp(act);
        TvCastTxt.Target t = TvCastTxt.parseManualTarget(lastIp);
        if (t != null) {
            return new DiagTarget(t.host, TvCastTxt.DEFAULT_CONTROL_PORT, t.host);
        }
        return new DiagTarget("", TvCastTxt.DEFAULT_CONTROL_PORT, "");
    }

    private void openOptionsDialog() {
        Sheet.Body wrap = new Sheet.Body(act);
        int dialogWidthDp = 400;
        int screenPx = act.getResources().getDisplayMetrics().widthPixels;
        int contentWidthPx = Math.max(Look.dp(act, 260),
                Math.min(Look.dp(act, dialogWidthDp), screenPx) - Look.dp(act, Sheet.SIDE * 2));
        Cards optCards = new Cards(act, wrap, host.textScale(), host.rowPx(), contentWidthPx, line -> {});
        optCards.section(null);

        boolean privAudio = host.isPrivateAudioConnected();
        CastPolicy.AudioRoute curRoute = CastPrefs.audioRoute(act);
        Row[] routeRowRef = new Row[1];
        Row routeRow = optCards.choice(0, "audio", "Audio output",
                CastPolicy.audioRouteSubtitle(curRoute, privAudio),
                CastPolicy.AUDIO_ROUTE_LABELS,
                curRoute.ordinal(),
                i -> {
                    CastPolicy.AudioRoute next = CastPolicy.AudioRoute.values()[i];
                    CastPrefs.setAudioRoute(act, next);
                    host.onAudioRouteChanged(next);
                    if (routeRowRef[0] != null) {
                        routeRowRef[0].sub(CastPolicy.audioRouteSubtitle(next, host.isPrivateAudioConnected()));
                    }
                });
        routeRowRef[0] = routeRow;

        optCards.toggle(0, "eye", "Nearby TV launch prompt",
                "Show a brief prompt on game start when a TV is ready.",
                CastPrefs.launchPrompt(act),
                on -> CastPrefs.setLaunchPrompt(act, on));

        optCards.toggle(0, "sleep", "Stop casting on sleep",
                "End the TV session when the handheld screen turns off.",
                CastPrefs.stopOnSleep(act),
                on -> CastPrefs.setStopOnSleep(act, on));

        optCards.toggle(0, "play", "Keep casting across games",
                "Carry the active TV stream into the next game you launch.",
                CastPrefs.rememberAcrossGames(act),
                on -> CastPrefs.setRememberAcrossGames(act, on));

        boolean[] dockedChanged = {false};
        if (host.canAutoDocked()) {
            optCards.toggle(0, "docked", "Docked mode while casting",
                    "Switch the game to docked 1080p while streaming to a TV.",
                    CastPrefs.autoDocked(act),
                    on -> {
                        CastPrefs.setAutoDocked(act, on);
                        host.onAutoDockedChanged(on);
                        dockedChanged[0] = true;
                    });
        }

        optCards.section("Diagnostics");
        DiagTarget dt = resolveDiagTarget();
        boolean hasTarget = !dt.host.isEmpty();

        TextView probeSummary = new TextView(act);
        probeSummary.setText(hasTarget
                ? "Ready to probe " + dt.name + " (no session lock)."
                : "Discover a TV or enter a Manual IP to run a connection test.");
        probeSummary.setTextColor(Look.QUIET);
        probeSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11 * host.textScale());
        probeSummary.setTypeface(Typeface.MONOSPACE);
        probeSummary.setPadding(Look.dp(act, 14), Look.dp(act, 4), Look.dp(act, 14), Look.dp(act, 6));

        boolean[] testing = {false};
        Row testRow = optCards.open(0, "self_test", "Test connection",
                "Run a 2-second RTT, packet-loss, and TV diagnostics probe.",
                hasTarget ? "2s probe" : "No TV",
                () -> {
                    if (testing[0] || !hasTarget) return;
                    testing[0] = true;
                    probeSummary.setText("Probing " + dt.name + " (2s)...");
                    host.runConnectionTest(dt.host, dt.controlPort, dt.name, summary -> {
                        testing[0] = false;
                        probeSummary.setText(summary);
                    });
                }).leads(false);
        testRow.setEnabled(hasTarget);
        optCards.add(probeSummary);

        optCards.open(0, "log", "Copy diagnostics JSON",
                "Copy a scrubbed report (no IPs, SSIDs, serials, or paths).",
                "Copy",
                () -> host.exportDiagnostics(dt.host, dt.controlPort, dt.name, false)).leads(false);

        optCards.open(0, "share", "Share diagnostics JSON",
                "Share active or last cast session with 120s timeline.",
                "Share",
                () -> host.exportDiagnostics(dt.host, dt.controlPort, dt.name, true)).leads(false);

        Sheet sheet = Pop.sheet(act, "tv", "Cast options")
                .closes()
                .setView(wrap);
        AlertDialog dialog = Pop.show(act, sheet, dialogWidthDp, routeRow);
        dialog.setOnDismissListener(d -> {
            if (dockedChanged[0] && host.isCasting()) rebuild();
            View opt = byFocusKey.get("options");
            if (opt != null && !isInTouchMode()) opt.requestFocus();
        });
    }

    private void promptManualIp() {
        EditText input = new EditText(act);
        input.setHint("TV IP address (optional :port)");
        input.setTextColor(Look.TEXT);
        input.setHintTextColor(Look.QUIET);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(true);
        String saved = CastPrefs.lastManualIp(act);
        if (!saved.isEmpty()) {
            input.setText(saved);
            input.setSelection(saved.length());
        }

        Sheet.Body wrap = new Sheet.Body(act);
        wrap.addView(input);

        TextView err = new TextView(act);
        err.setTextColor(Look.BAD);
        err.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        err.setPadding(0, Look.dp(act, 6), 0, 0);
        err.setVisibility(GONE);
        wrap.addView(err);

        Sheet sheet = Pop.sheet(act, "tv", "Cast to TV (Manual IP)")
                .setView(wrap)
                .setPositiveButton("Cast", null)
                .setNegativeButton("Cancel", null);
        AlertDialog dialog = Pop.show(act, sheet, 360, input);

        Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (ok != null) {
            ok.setOnClickListener(v -> {
                String raw = input.getText() == null ? "" : input.getText().toString().trim();
                TvCastTxt.Target t = TvCastTxt.parseManualTarget(raw);
                if (t == null) {
                    err.setText("Enter a valid LAN IP or host[:port]");
                    err.setVisibility(VISIBLE);
                    return;
                }
                CastPrefs.setLastManualIp(act, raw);
                dialog.dismiss();
                host.startCast(t.host, t.port, TvCastTxt.DEFAULT_CONTROL_PORT,
                        TvCastTxt.DEFAULT_AUDIO_PORT, t.host, "", bitrateMbps, 0);
                host.closePanel();
            });
        }
    }
}
