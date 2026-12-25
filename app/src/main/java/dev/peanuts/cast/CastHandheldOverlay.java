// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.peanuts.companion.Companion;
import dev.peanuts.companion.CompanionEmbed;
import dev.peanuts.ingame.Look;

/**
 * Handheld screen controller while TV Cast is active.
 * Supports three modes without taking input focus (keeping {@code GameActivity}'s unbuffered
 * controller dispatch intact):
 * <ul>
 *   <li>{@link Mode#COMPANION}: full-screen {@link CompanionEmbed} above {@code gameSurface}.</li>
 *   <li>{@link Mode#TOUCH}: dark backdrop below {@code TouchControls} so on-screen controls work
 *       as a handheld gamepad while watching the TV.</li>
 *   <li>{@link Mode#OLED}: pure {@code #000000} blackout + minimum window brightness ({@code 0.01f},
 *       restored on exit/mode change/pause) while keeping {@code FLAG_KEEP_SCREEN_ON}.</li>
 * </ul>
 */
public final class CastHandheldOverlay {
    public enum Mode {
        COMPANION("Companion"),
        TOUCH("Touch"),
        OLED("OLED Black");

        public final String label;
        Mode(String label) { this.label = label; }
    }

    public interface Host {
        void onModeChanged(Mode mode);
        void onTouchOverride(int override); // 1 = force on, -1 = force off, 0 = normal
        void onRequestIdr();
        void onStopCast();
    }

    private static final long BAR_HIDE_MS = 4000;
    private static final float OLED_BRIGHTNESS = 0.01f;

    private final Activity act;
    private final FrameLayout root;
    private final View gameSurface;
    private final View insertBelow;
    private final String gameName;
    private final String targetName;
    private final Host host;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private View backdrop;          // inserted right above gameSurface (below TouchControls)
    private FrameLayout layer;      // inserted below pausedView/panel (above TouchControls)
    private FrameLayout contentBox; // holds CompanionEmbed or OLED blackout view
    private CompanionEmbed companionEmbed;
    private View oledView;
    private LinearLayout bar;       // auto-hiding top-center mode switcher pill
    private View revealTab;         // small subtle top handle when bar is hidden
    private TextView barTitle;
    private TextView barStats;
    private TextView btnCompanion, btnTouch, btnOled;

    private Mode mode;
    private boolean attached;
    private boolean preparing;
    private boolean menuOpen;
    private boolean resumed = true;
    private boolean brightnessDimmed;
    private float savedBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
    private String lastStats = "";

    private final Runnable autoHideBar = this::hideBar;

    public CastHandheldOverlay(Activity act, FrameLayout root, View gameSurface, View insertBelow,
                               String gameName, String targetName, boolean gamepadAttached, Host host) {
        this.act = act;
        this.root = root;
        this.gameSurface = gameSurface;
        this.insertBelow = insertBelow;
        this.gameName = gameName;
        this.targetName = targetName;
        this.host = host;

        CastPolicy.DefaultHandheldMode def = CastPolicy.defaultHandheldMode(
                Companion.hasCompanion(act), Companion.showingOnOtherDisplay(act), gamepadAttached);
        if (def == CastPolicy.DefaultHandheldMode.COMPANION) this.mode = Mode.COMPANION;
        else if (def == CastPolicy.DefaultHandheldMode.OLED) this.mode = Mode.OLED;
        else this.mode = Mode.TOUCH;
    }

    public Mode mode() {
        return mode;
    }

    public boolean companionAvailable() {
        return Companion.hasCompanion(act);
    }

    public void attach() {
        if (attached) return;
        attached = true;

        // 1. Solid dark backdrop directly above gameSurface (below TouchControls).
        backdrop = new View(act);
        backdrop.setBackgroundColor(Color.BLACK);
        disableFocus(backdrop);
        int bgIdx = root.indexOfChild(gameSurface);
        FrameLayout.LayoutParams full = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        root.addView(backdrop, bgIdx >= 0 ? bgIdx + 1 : 0, full);

        // 2. Upper overlay container above TouchControls, below SidePanel/GameMenu.
        layer = new FrameLayout(act);
        layer.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        disableFocus(layer);

        contentBox = new FrameLayout(act);
        contentBox.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        disableFocus(contentBox);
        layer.addView(contentBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildBar();
        int topIdx = insertBelow != null ? root.indexOfChild(insertBelow) : -1;
        if (topIdx >= 0) root.addView(layer, topIdx, full);
        else root.addView(layer, full);

        if (preparing) {
            backdrop.setVisibility(View.GONE);
            layer.setVisibility(View.GONE);
            restoreBrightness();
            if (host != null) host.onTouchOverride(0);
        } else {
            applyMode(mode);
            showBar();
        }
    }

    /**
     * Keeps the overlay hidden and brightness normal while {@code PrepareCover}
     * ("Preparing shaders") is active so Play anyway / Close remain visible and interactive.
     */
    public void setPreparing(boolean on) {
        if (preparing == on) return;
        preparing = on;
        if (!attached) return;
        if (preparing) {
            ui.removeCallbacks(autoHideBar);
            if (backdrop != null) backdrop.setVisibility(View.GONE);
            if (layer != null) layer.setVisibility(View.GONE);
            restoreBrightness();
            if (companionEmbed != null && mode == Mode.COMPANION) companionEmbed.pause();
            Companion.setCastEmbedActive(act, false);
            if (host != null) host.onTouchOverride(0);
        } else {
            if (backdrop != null) backdrop.setVisibility(View.VISIBLE);
            if (layer != null) layer.setVisibility(View.VISIBLE);
            applyMode(mode);
            showBar();
        }
    }

    public void setMode(Mode next) {
        if (next == null) return;
        if (next == Mode.COMPANION && !Companion.hasCompanion(act)) return;
        if (attached && next == mode) {
            showBar();
            return;
        }
        mode = next;
        if (attached) {
            applyMode(next);
            showBar();
        }
        if (host != null) host.onModeChanged(mode);
    }

    public void updateStats(String summary) {
        lastStats = summary == null ? "" : summary;
        if (barStats != null) {
            barStats.setText(lastStats);
            barStats.setVisibility(lastStats.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    /**
     * Temporarily restores normal window brightness while an in-game menu is open over OLED Black
     * mode, then re-dims when all main-screen menus close.
     */
    public void setMenuOpen(boolean open) {
        if (menuOpen == open) return;
        menuOpen = open;
        if (!attached) return;
        if (open) {
            hideBar();
            if (mode == Mode.OLED) restoreBrightness();
        } else if (resumed && !preparing && mode == Mode.OLED) {
            applyOledBrightness();
        }
    }

    /** Restores dimmed window brightness temporarily when GameActivity pauses. */
    public void onPause() {
        resumed = false;
        if (!attached) return;
        restoreBrightness();
        if (companionEmbed != null && mode == Mode.COMPANION) companionEmbed.pause();
    }

    /** Re-applies OLED brightness dimming and companion polling when GameActivity resumes. */
    public void onResume() {
        resumed = true;
        if (!attached || preparing) return;
        if (mode == Mode.OLED && !menuOpen) applyOledBrightness();
        if (companionEmbed != null && mode == Mode.COMPANION) companionEmbed.start();
    }

    public void detach() {
        if (!attached) return;
        attached = false;
        ui.removeCallbacks(autoHideBar);
        restoreBrightness();
        if (companionEmbed != null) {
            companionEmbed.stop();
            companionEmbed = null;
        }
        Companion.setCastEmbedActive(act, false);
        if (host != null) host.onTouchOverride(0);
        if (backdrop != null) {
            root.removeView(backdrop);
            backdrop = null;
        }
        if (layer != null) {
            root.removeView(layer);
            layer = null;
        }
        contentBox = null;
        oledView = null;
        bar = null;
        revealTab = null;
    }

    private void applyMode(Mode m) {
        if (contentBox == null || preparing) return;
        contentBox.removeAllViews();

        if (m == Mode.COMPANION) {
            restoreBrightness();
            if (host != null) host.onTouchOverride(-1);
            if (companionEmbed == null) {
                companionEmbed = Companion.createEmbeddedPage(act, gameName);
            }
            View compView = companionEmbed.view();
            disableFocusRecursive(compView);
            contentBox.addView(compView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            contentBox.setVisibility(View.VISIBLE);
            Companion.setCastEmbedActive(act, true);
            companionEmbed.start();
        } else {
            if (companionEmbed != null) companionEmbed.pause();
            Companion.setCastEmbedActive(act, false);
            if (m == Mode.TOUCH) {
                restoreBrightness();
                contentBox.setVisibility(View.GONE);
                if (host != null) host.onTouchOverride(1);
            } else { // OLED
                if (host != null) host.onTouchOverride(-1);
                if (oledView == null) {
                    oledView = new View(act);
                    oledView.setBackgroundColor(Color.BLACK);
                    disableFocus(oledView);
                    oledView.setOnTouchListener((v, e) -> {
                        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                            if (bar != null && bar.getVisibility() == View.VISIBLE) hideBar();
                            else showBar();
                        }
                        return true; // consume touches so nothing reaches TouchControls/game
                    });
                }
                contentBox.addView(oledView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                contentBox.setVisibility(View.VISIBLE);
                if (resumed && !menuOpen && !preparing) applyOledBrightness();
                else restoreBrightness();
            }
        }
        updateBarButtons();
    }

    private void buildBar() {
        int dp4 = Look.dp(act, 4);
        int dp8 = Look.dp(act, 8);
        int dp12 = Look.dp(act, 12);

        bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setGravity(Gravity.CENTER_HORIZONTAL);
        bar.setPadding(dp12, dp8, dp12, dp8);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xDD181A1E);
        bg.setCornerRadius(Look.dp(act, 16));
        bg.setStroke(Math.max(1, Look.dp(act, 1)), 0xFF3A3C42);
        bar.setBackground(bg);
        bar.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        disableFocus(bar);

        barTitle = new TextView(act);
        barTitle.setText("Casting to " + targetName);
        barTitle.setTextColor(Look.TEXT);
        barTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        barTitle.setTypeface(Typeface.DEFAULT_BOLD);
        barTitle.setSingleLine(true);
        disableFocus(barTitle);
        bar.addView(barTitle);

        barStats = new TextView(act);
        barStats.setTextColor(Look.QUIET);
        barStats.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        barStats.setTypeface(Typeface.MONOSPACE);
        barStats.setSingleLine(true);
        barStats.setVisibility(lastStats.isEmpty() ? View.GONE : View.VISIBLE);
        barStats.setText(lastStats);
        disableFocus(barStats);
        bar.addView(barStats);

        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp4 + 2;

        btnCompanion = pillButton("Companion", () -> setMode(Mode.COMPANION));
        btnTouch = pillButton("Touch", () -> setMode(Mode.TOUCH));
        btnOled = pillButton("OLED Black", () -> setMode(Mode.OLED));
        TextView btnStop = pillButton("Stop", () -> { if (host != null) host.onStopCast(); });
        btnStop.setTextColor(Look.BAD);

        row.addView(btnCompanion, chipParams(0));
        row.addView(btnTouch, chipParams(dp4 + 2));
        row.addView(btnOled, chipParams(dp4 + 2));
        row.addView(btnStop, chipParams(dp8));
        bar.addView(row, rp);

        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        bp.topMargin = Look.dp(act, 10);
        layer.addView(bar, bp);

        // Subtle top-center handle when the bar auto-hides (tiny tap target in Companion/Touch modes).
        revealTab = new View(act);
        GradientDrawable tabBg = new GradientDrawable();
        tabBg.setColor(0x66FFFFFF);
        tabBg.setCornerRadius(Look.dp(act, 999));
        revealTab.setBackground(tabBg);
        revealTab.setContentDescription("Show cast controls");
        disableFocus(revealTab);
        revealTab.setOnClickListener(v -> showBar());
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(
                Look.dp(act, 48), Look.dp(act, 5), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        tp.topMargin = Look.dp(act, 8);
        // Wrap handle in a larger touch area without showing a big box.
        FrameLayout tabHit = new FrameLayout(act);
        disableFocus(tabHit);
        tabHit.setOnClickListener(v -> showBar());
        FrameLayout.LayoutParams inner = new FrameLayout.LayoutParams(
                Look.dp(act, 44), Look.dp(act, 4), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        inner.topMargin = Look.dp(act, 6);
        tabHit.addView(revealTab, inner);
        revealTab = tabHit;
        FrameLayout.LayoutParams hitLp = new FrameLayout.LayoutParams(
                Look.dp(act, 88), Look.dp(act, 24), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        layer.addView(revealTab, hitLp);
        revealTab.setVisibility(View.GONE);
    }

    private TextView pillButton(String label, Runnable onClick) {
        TextView t = new TextView(act);
        t.setText(label);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(Look.dp(act, 10), Look.dp(act, 5), Look.dp(act, 10), Look.dp(act, 5));
        t.setBackground(Look.round(Look.CHIP, Look.dp(act, 999)));
        t.setTextColor(Look.TEXT);
        t.setClickable(true);
        disableFocus(t);
        t.setOnClickListener(v -> {
            onClick.run();
            scheduleHideBar();
        });
        return t;
    }

    private LinearLayout.LayoutParams chipParams(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = leftMargin;
        return lp;
    }

    private void updateBarButtons() {
        boolean hasComp = Companion.hasCompanion(act);
        if (btnCompanion != null) {
            btnCompanion.setVisibility(hasComp ? View.VISIBLE : View.GONE);
            styleChip(btnCompanion, mode == Mode.COMPANION);
        }
        if (btnTouch != null) styleChip(btnTouch, mode == Mode.TOUCH);
        if (btnOled != null) styleChip(btnOled, mode == Mode.OLED);
    }

    private void styleChip(TextView b, boolean selected) {
        b.setBackground(Look.round(selected ? Look.YELLOW : Look.CHIP, Look.dp(act, 999)));
        b.setTextColor(selected ? Look.ON_YELLOW : Look.TEXT);
    }

    public void showBar() {
        if (bar == null) return;
        updateBarButtons();
        bar.setVisibility(View.VISIBLE);
        bar.setAlpha(mode == Mode.OLED ? 0.65f : 1f);
        if (revealTab != null) revealTab.setVisibility(View.GONE);
        scheduleHideBar();
    }

    private void hideBar() {
        if (bar == null) return;
        bar.setVisibility(View.GONE);
        // In OLED mode keep the screen pure black (any tap reveals the bar); in Companion/Touch show subtle handle.
        if (revealTab != null) {
            revealTab.setVisibility(mode == Mode.OLED ? View.GONE : View.VISIBLE);
        }
    }

    private void scheduleHideBar() {
        ui.removeCallbacks(autoHideBar);
        ui.postDelayed(autoHideBar, BAR_HIDE_MS);
    }

    private void applyOledBrightness() {
        Window w = act.getWindow();
        if (w == null) return;
        WindowManager.LayoutParams lp = w.getAttributes();
        if (!brightnessDimmed) {
            savedBrightness = lp.screenBrightness;
            brightnessDimmed = true;
        }
        if (lp.screenBrightness != OLED_BRIGHTNESS) {
            lp.screenBrightness = OLED_BRIGHTNESS;
            w.setAttributes(lp);
        }
    }

    private void restoreBrightness() {
        if (!brightnessDimmed) return;
        brightnessDimmed = false;
        Window w = act.getWindow();
        if (w == null) return;
        WindowManager.LayoutParams lp = w.getAttributes();
        if (lp.screenBrightness != savedBrightness) {
            lp.screenBrightness = savedBrightness;
            w.setAttributes(lp);
        }
    }

    private static void disableFocus(View v) {
        v.setFocusable(false);
        v.setFocusableInTouchMode(false);
        v.setDefaultFocusHighlightEnabled(false);
    }

    private static void disableFocusRecursive(View v) {
        disableFocus(v);
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            vg.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            for (int i = 0; i < vg.getChildCount(); i++) {
                disableFocusRecursive(vg.getChildAt(i));
            }
        }
    }
}
