// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import android.content.Context;
import android.content.SharedPreferences;

/** Persists TV receiver display, HUD, and jitter-smoothing preferences locally. */
final class TvPrefs {
    private static final String PREFS = "peanuts_tv_prefs";
    private static final String KEY_HUD_MODE = "hud_mode";
    private static final String KEY_LATENCY_PRESET = "latency_preset";
    private static final String KEY_DISPLAY_MODE = "display_mode";

    private TvPrefs() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static TvReceiverPolicy.HudMode hudMode(Context c) {
        return TvReceiverPolicy.HudMode.fromKey(prefs(c).getString(KEY_HUD_MODE, null));
    }

    static void setHudMode(Context c, TvReceiverPolicy.HudMode mode) {
        prefs(c).edit().putString(KEY_HUD_MODE, mode.key).apply();
    }

    static TvReceiverPolicy.LatencyPreset latencyPreset(Context c) {
        return TvReceiverPolicy.LatencyPreset.fromKey(prefs(c).getString(KEY_LATENCY_PRESET, null));
    }

    static void setLatencyPreset(Context c, TvReceiverPolicy.LatencyPreset preset) {
        prefs(c).edit().putString(KEY_LATENCY_PRESET, preset.key).apply();
    }

    static TvReceiverPolicy.DisplayPref displayPref(Context c) {
        return TvReceiverPolicy.DisplayPref.fromKey(prefs(c).getString(KEY_DISPLAY_MODE, null));
    }

    static void setDisplayPref(Context c, TvReceiverPolicy.DisplayPref pref) {
        prefs(c).edit().putString(KEY_DISPLAY_MODE, pref.key).apply();
    }
}
