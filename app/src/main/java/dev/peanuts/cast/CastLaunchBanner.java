// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import dev.peanuts.ingame.Bars;
import dev.peanuts.ingame.Look;

/**
 * Bounded mDNS launch prompt banner shown briefly when a game starts and a Peanuts TV receiver
 * is already running on the local network. Never takes input focus so {@code GameActivity} keeps
 * unbuffered controller dispatch intact.
 */
public final class CastLaunchBanner {
    public interface Host {
        boolean isCasting();
        void onStartSingle(TvCastBrowser.Found tv);
        void onOpenCastPanel();
    }

    private final Activity act;
    private final FrameLayout root;
    private final View insertBelow;
    private final Host host;
    private final TvCastBrowser browser;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private List<TvCastBrowser.Found> found = Collections.emptyList();
    private LinearLayout pill;
    private TextView labelView;
    private int topInsetPx;
    private boolean scanning;
    private boolean dismissed;
    private boolean showScheduled;
    private boolean hiding;

    private final Runnable stopScanRunnable = this::stopScan;
    private final Runnable showRunnable = this::showOrUpdate;
    private final Runnable autoHideRunnable = this::fadeOutAndDismiss;

    public CastLaunchBanner(Activity act, FrameLayout root, View insertBelow, Host host) {
        this.act = act;
        this.root = root;
        this.insertBelow = insertBelow;
        this.host = host;
        this.browser = new TvCastBrowser(act, list -> {
            if (dismissed || host.isCasting()) {
                dismiss();
                return;
            }
            List<TvCastBrowser.Found> ready = new ArrayList<>();
            if (list != null) {
                for (TvCastBrowser.Found tv : list) {
                    if (tv != null && tv.txt != null && tv.txt.isCompatible() && !tv.txt.busy) {
                        ready.add(tv);
                    }
                }
            }
            found = ready;
            if (found.isEmpty()) return;
            if (pill != null) {
                updateText();
            } else if (!showScheduled) {
                showScheduled = true;
                ui.postDelayed(showRunnable, CastPolicy.LAUNCH_DEBOUNCE_MS);
            }
        });
    }

    /** Updates the display-cutout top inset applied as margin above the floating banner. */
    public void setTopInset(int px) {
        topInsetPx = Math.max(0, px);
        if (pill != null && pill.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) pill.getLayoutParams();
            int want = topInsetPx + Look.dp(act, 12);
            if (lp.topMargin != want) {
                lp.topMargin = want;
                pill.requestLayout();
            }
        }
    }

    /** Runs a bounded 5-second mDNS scan and shows a tappable floating pill if TVs respond. */
    public void startScan() {
        if (scanning || host.isCasting()) return;
        dismissed = false;
        showScheduled = false;
        hiding = false;
        found = Collections.emptyList();
        scanning = true;
        browser.start();
        ui.removeCallbacks(stopScanRunnable);
        ui.postDelayed(stopScanRunnable, CastPolicy.LAUNCH_SCAN_MS);
    }

    /** Stops scanning, cancels timers, and removes the banner if visible. */
    public void dismiss() {
        dismissed = true;
        showScheduled = false;
        hiding = false;
        ui.removeCallbacks(stopScanRunnable);
        ui.removeCallbacks(showRunnable);
        ui.removeCallbacks(autoHideRunnable);
        stopScan();
        removePill();
    }

    private void stopScan() {
        if (!scanning) return;
        scanning = false;
        browser.stop();
    }

    private void showOrUpdate() {
        showScheduled = false;
        if (dismissed || host.isCasting() || found.isEmpty()) return;
        if (pill == null) {
            pill = buildPill();
            int idx = insertBelow != null ? root.indexOfChild(insertBelow) : -1;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            lp.topMargin = topInsetPx + Look.dp(act, 12);
            if (idx >= 0) root.addView(pill, idx, lp);
            else root.addView(pill, lp);
            if (Bars.moves(act)) {
                pill.setAlpha(0f);
                pill.animate().alpha(1f).setDuration(180).setInterpolator(Look.OUT).start();
            } else {
                pill.setAlpha(1f);
            }
        }
        updateText();
        ui.removeCallbacks(autoHideRunnable);
        ui.postDelayed(autoHideRunnable, CastPolicy.LAUNCH_BANNER_HIDE_MS);
    }

    private void updateText() {
        if (labelView == null) return;
        List<String> names = new ArrayList<>(found.size());
        for (TvCastBrowser.Found tv : found) {
            names.add(tv.txt.name);
        }
        String text = CastPolicy.nearbyBannerText(names);
        if (text != null) labelView.setText(text);
    }

    private LinearLayout buildPill() {
        int dp6 = Look.dp(act, 6);
        int dp8 = Look.dp(act, 8);
        int dp12 = Look.dp(act, 12);

        LinearLayout p = new LinearLayout(act);
        p.setOrientation(LinearLayout.HORIZONTAL);
        p.setGravity(Gravity.CENTER_VERTICAL);
        p.setPadding(dp12, dp8, dp8, dp8);
        p.setElevation(Look.dp(act, 8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xEE000000 | (Look.SHEET & 0x00FFFFFF));
        bg.setCornerRadius(Look.dp(act, 20));
        bg.setStroke(Math.max(1, Look.dp(act, 1)), Look.PEANUT);
        p.setBackground(bg);
        p.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        disableFocus(p);

        Drawable tvIcon = Look.line(act, "tv");
        if (tvIcon != null) {
            ImageView icon = new ImageView(act);
            icon.setImageDrawable(tvIcon);
            disableFocus(icon);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(Look.dp(act, 18), Look.dp(act, 18));
            iconLp.rightMargin = dp8;
            p.addView(icon, iconLp);
        } else {
            View dot = new View(act);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(Look.YELLOW);
            dot.setBackground(dotBg);
            disableFocus(dot);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp8, dp8);
            dotLp.rightMargin = dp8;
            p.addView(dot, dotLp);
        }

        labelView = new TextView(act);
        labelView.setTextColor(Look.TEXT);
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        labelView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        labelView.setSingleLine(true);
        disableFocus(labelView);
        p.addView(labelView);

        TextView close = new TextView(act);
        close.setText("\u2715");
        close.setTextColor(Look.QUIET);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        close.setPadding(dp12, dp6 / 2, dp6, dp6 / 2);
        close.setClickable(true);
        close.setContentDescription("Dismiss TV Cast prompt");
        disableFocus(close);
        close.setOnClickListener(v -> dismiss());
        p.addView(close);

        p.setClickable(true);
        p.setOnClickListener(v -> {
            List<TvCastBrowser.Found> snap = new ArrayList<>(found);
            dismiss();
            if (snap.size() == 1) host.onStartSingle(snap.get(0));
            else if (snap.size() > 1) host.onOpenCastPanel();
        });
        return p;
    }

    private void fadeOutAndDismiss() {
        if (pill == null || hiding) return;
        if (!Bars.moves(act)) {
            dismiss();
            return;
        }
        hiding = true;
        LinearLayout target = pill;
        target.animate().alpha(0f).setDuration(250).withEndAction(() -> {
            if (pill == target) dismiss();
        }).start();
    }

    private void removePill() {
        if (pill != null) {
            pill.animate().cancel();
            if (pill.getParent() instanceof ViewGroup) ((ViewGroup) pill.getParent()).removeView(pill);
            pill = null;
            labelView = null;
        }
    }

    private static void disableFocus(View v) {
        v.setFocusable(false);
        v.setFocusableInTouchMode(false);
        v.setDefaultFocusHighlightEnabled(false);
    }
}
