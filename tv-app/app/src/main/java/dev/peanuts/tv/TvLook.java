// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;

/**
 * Peanuts Native palette and drawable helpers mirrored from {@code dev.peanuts.ingame.Look}
 * for the standalone Android TV receiver app.
 */
final class TvLook {
    static final int BG = 0xFF151618;
    static final int SHEET = 0xF5202124;
    static final int CARD = 0xFF2D2E31;
    static final int CHIP = 0xFF3A3B3E;
    static final int PEANUT = 0xFF4A3920;
    static final int LEAF = 0xFF1E5B3A;
    static final int YELLOW = 0xFFFFD54F;
    static final int YELLOW_TINT = 0x26FFD54F;
    static final int ON_YELLOW = 0xFF2A1D0C;
    static final int TEXT = 0xFFE8EAED;
    static final int TAN = 0xFFCDB48C;
    static final int QUIET = 0xFFB0B3B8;
    static final int BAD = 0xFFFF9670;
    static final int OK = 0xFF81C995;
    static final int HAIRLINE = 0xFF3A3B3E;

    private TvLook() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable round(int fill, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        return d;
    }

    static GradientDrawable card(int fill, int stroke, int strokePx, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) d.setStroke(strokePx, stroke);
        return d;
    }

    static StateListDrawable focusableRow(Context c, int normalFill, float radiusDp) {
        float r = dp(c, radiusDp);
        GradientDrawable focused = card(YELLOW_TINT, YELLOW, Math.max(2, dp(c, 2.5f)), r);
        GradientDrawable pressed = card(PEANUT, YELLOW, Math.max(2, dp(c, 2.5f)), r);
        GradientDrawable normal = card(normalFill, HAIRLINE, Math.max(1, dp(c, 1f)), r);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[] {android.R.attr.state_pressed}, pressed);
        sld.addState(new int[] {android.R.attr.state_focused}, focused);
        sld.addState(new int[0], normal);
        return sld;
    }
}
