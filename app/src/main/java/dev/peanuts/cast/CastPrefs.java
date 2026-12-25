// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Shared multi-process preferences for Peanuts TV Cast ({@code :game} and launcher processes).
 * Mirrors {@code dev.peanuts.app.Prefs.open}'s {@code MODE_MULTI_PROCESS} usage so switches
 * made across game launches stay immediately visible.
 */
public final class CastPrefs {
    private static final String PREFS = "tv_cast";
    private static final String KEY_BITRATE = "bitrate_mbps";
    private static final String KEY_LAST_MANUAL_IP = "last_manual_ip";
    private static final String KEY_LAUNCH_PROMPT = "launch_prompt";
    private static final String KEY_STOP_ON_SLEEP = "stop_on_sleep";
    private static final String KEY_AUTO_DOCKED = "auto_docked";
    private static final String KEY_REMEMBER_ACROSS_GAMES = "remember_across_games";
    private static final String KEY_AUDIO_ROUTE = "audio_route";

    private static final String KEY_SESSION_ACTIVE = "session_active";
    private static final String KEY_TARGET_HOST = "target_host";
    private static final String KEY_TARGET_VIDEO_PORT = "target_video_port";
    private static final String KEY_TARGET_CONTROL_PORT = "target_control_port";
    private static final String KEY_TARGET_AUDIO_PORT = "target_audio_port";
    private static final String KEY_TARGET_NAME = "target_name";
    private static final String KEY_TARGET_SERVICE = "target_service";

    public static final class SavedTarget {
        public final String host;
        public final int videoPort;
        public final int controlPort;
        public final int audioPort;
        public final String name;
        public final String serviceName;
        public final int bitrateMbps;

        SavedTarget(String host, int videoPort, int controlPort, int audioPort,
                    String name, String serviceName, int bitrateMbps) {
            this.host = host;
            this.videoPort = videoPort;
            this.controlPort = controlPort;
            this.audioPort = audioPort;
            this.name = name;
            this.serviceName = serviceName;
            this.bitrateMbps = bitrateMbps;
        }
    }

    private CastPrefs() {}

    @SuppressWarnings("deprecation")
    private static SharedPreferences open(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_MULTI_PROCESS);
    }

    public static int bitrateMbps(Context c) {
        return CastPolicy.sanitizeBitrate(open(c).getInt(KEY_BITRATE, 20));
    }

    public static void setBitrateMbps(Context c, int mbps) {
        open(c).edit().putInt(KEY_BITRATE, CastPolicy.sanitizeBitrate(mbps)).apply();
    }

    public static String lastManualIp(Context c) {
        String s = open(c).getString(KEY_LAST_MANUAL_IP, "");
        return s == null ? "" : s;
    }

    public static void setLastManualIp(Context c, String ip) {
        open(c).edit().putString(KEY_LAST_MANUAL_IP, ip == null ? "" : ip.trim()).apply();
    }

    public static boolean launchPrompt(Context c) {
        return open(c).getBoolean(KEY_LAUNCH_PROMPT, true);
    }

    public static void setLaunchPrompt(Context c, boolean on) {
        open(c).edit().putBoolean(KEY_LAUNCH_PROMPT, on).apply();
    }

    public static boolean stopOnSleep(Context c) {
        return open(c).getBoolean(KEY_STOP_ON_SLEEP, false);
    }

    public static void setStopOnSleep(Context c, boolean on) {
        open(c).edit().putBoolean(KEY_STOP_ON_SLEEP, on).apply();
    }

    public static boolean autoDocked(Context c) {
        return open(c).getBoolean(KEY_AUTO_DOCKED, false);
    }

    public static void setAutoDocked(Context c, boolean on) {
        open(c).edit().putBoolean(KEY_AUTO_DOCKED, on).apply();
    }

    public static boolean rememberAcrossGames(Context c) {
        return open(c).getBoolean(KEY_REMEMBER_ACROSS_GAMES, false);
    }

    public static void setRememberAcrossGames(Context c, boolean on) {
        open(c).edit().putBoolean(KEY_REMEMBER_ACROSS_GAMES, on).apply();
    }

    public static CastPolicy.AudioRoute audioRoute(Context c) {
        return CastPolicy.AudioRoute.fromKey(open(c).getString(KEY_AUDIO_ROUTE, CastPolicy.AudioRoute.AUTO.key));
    }

    public static void setAudioRoute(Context c, CastPolicy.AudioRoute route) {
        CastPolicy.AudioRoute r = route == null ? CastPolicy.AudioRoute.AUTO : route;
        open(c).edit().putString(KEY_AUDIO_ROUTE, r.key).apply();
    }

    /** Persists the last cast target synchronously so state survives {@code Process.killProcess}. */
    public static void saveLastTarget(Context c, String host, int videoPort, int controlPort, int audioPort,
                                      String name, String serviceName, int bitrateMbps) {
        open(c).edit()
                .putString(KEY_TARGET_HOST, host == null ? "" : host)
                .putInt(KEY_TARGET_VIDEO_PORT, videoPort > 0 ? videoPort : TvCastTxt.DEFAULT_VIDEO_PORT)
                .putInt(KEY_TARGET_CONTROL_PORT, controlPort > 0 ? controlPort : TvCastTxt.DEFAULT_CONTROL_PORT)
                .putInt(KEY_TARGET_AUDIO_PORT, audioPort > 0 ? audioPort : TvCastTxt.DEFAULT_AUDIO_PORT)
                .putString(KEY_TARGET_NAME, name == null ? "" : name)
                .putString(KEY_TARGET_SERVICE, serviceName == null ? "" : serviceName)
                .putInt(KEY_BITRATE, CastPolicy.sanitizeBitrate(bitrateMbps))
                .commit();
    }

    public static SavedTarget lastTarget(Context c) {
        SharedPreferences p = open(c);
        String host = p.getString(KEY_TARGET_HOST, "");
        if (host == null || host.isEmpty()) return null;
        int vp = p.getInt(KEY_TARGET_VIDEO_PORT, TvCastTxt.DEFAULT_VIDEO_PORT);
        int cp = p.getInt(KEY_TARGET_CONTROL_PORT, TvCastTxt.DEFAULT_CONTROL_PORT);
        int ap = p.getInt(KEY_TARGET_AUDIO_PORT, TvCastTxt.DEFAULT_AUDIO_PORT);
        String name = p.getString(KEY_TARGET_NAME, "");
        String svc = p.getString(KEY_TARGET_SERVICE, "");
        int br = CastPolicy.sanitizeBitrate(p.getInt(KEY_BITRATE, 20));
        return new SavedTarget(host, vp, cp, ap, name == null || name.isEmpty() ? host : name, svc == null ? "" : svc, br);
    }

    public static boolean sessionActive(Context c) {
        return open(c).getBoolean(KEY_SESSION_ACTIVE, false);
    }

    /** Persists active cast session state synchronously so state survives {@code Process.killProcess}. */
    public static void setSessionActive(Context c, boolean active) {
        open(c).edit().putBoolean(KEY_SESSION_ACTIVE, active).commit();
    }
}
