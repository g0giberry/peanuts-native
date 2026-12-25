// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import java.util.List;

/**
 * Pure Java lifecycle, prompt, and recovery policy helpers for Peanuts TV Cast.
 * Contains no Android dependencies so JVM tests can exercise every branch directly.
 */
public final class CastPolicy {
    public static final long LAUNCH_SCAN_MS = 5000L;
    public static final long LAUNCH_DEBOUNCE_MS = 400L;
    public static final long LAUNCH_BANNER_HIDE_MS = 8000L;
    public static final long WAKE_PROBE_MS = 2500L;
    public static final long WAKE_BACKGROUND_THRESHOLD_MS = 10_000L;
    public static final long AUTO_RECONNECT_PROBE_MS = 2000L;
    public static final long CODEC_RETRY_WINDOW_MS = 10_000L;
    public static final int CODEC_MAX_RETRIES = 1;

    public enum DefaultHandheldMode {
        COMPANION,
        TOUCH,
        OLED
    }

    public enum WakeAction {
        RESUME_SILENT,
        STOP_NOW,
        PROBE_THEN_PROMPT,
        PROMPT_NOW
    }

    // Android AudioDeviceInfo.TYPE_* values kept as pure constants so JVM tests need no Android stub.
    public static final int AUDIO_TYPE_WIRED_HEADSET = 3;
    public static final int AUDIO_TYPE_WIRED_HEADPHONES = 4;
    public static final int AUDIO_TYPE_BLUETOOTH_A2DP = 8;
    public static final int AUDIO_TYPE_USB_DEVICE = 11;
    public static final int AUDIO_TYPE_USB_HEADSET = 22;
    public static final int AUDIO_TYPE_BLE_HEADSET = 26;

    public static final String[] AUDIO_ROUTE_LABELS = {"Auto", "TV", "Handheld"};

    public enum AudioRoute {
        AUTO("auto", "Auto"),
        TV("tv", "TV"),
        HANDHELD("handheld", "Handheld");

        public final String key;
        public final String label;

        AudioRoute(String key, String label) {
            this.key = key;
            this.label = label;
        }

        public static AudioRoute fromKey(String key) {
            if (key != null) {
                for (AudioRoute r : values()) {
                    if (r.key.equalsIgnoreCase(key.trim())) return r;
                }
            }
            return AUTO;
        }
    }

    private CastPolicy() {}

    /**
     * Returns true for private/personal audio output device types (wired headset/headphones,
     * Bluetooth A2DP, USB-C headset/DAC, and API 31+ BLE headset). Excludes HDMI, built-in
     * speaker, earpiece, and Bluetooth SCO.
     */
    public static boolean isPrivateAudioDeviceType(int deviceType) {
        return deviceType == AUDIO_TYPE_WIRED_HEADSET
                || deviceType == AUDIO_TYPE_WIRED_HEADPHONES
                || deviceType == AUDIO_TYPE_BLUETOOTH_A2DP
                || deviceType == AUDIO_TYPE_USB_DEVICE
                || deviceType == AUDIO_TYPE_USB_HEADSET
                || deviceType == AUDIO_TYPE_BLE_HEADSET;
    }

    /** Returns true if any reported output device type is a private headphone/DAC output. */
    public static boolean hasPrivateAudioOutput(int[] outputDeviceTypes) {
        if (outputDeviceTypes == null) return false;
        for (int t : outputDeviceTypes) {
            if (isPrivateAudioDeviceType(t)) return true;
        }
        return false;
    }

    /**
     * Chooses whether game audio should stream to the TV receiver given the user's override
     * and whether private headphones/Bluetooth/USB DAC are currently connected.
     */
    public static boolean shouldRouteAudioToTv(AudioRoute pref, boolean privateOutputConnected) {
        AudioRoute r = pref == null ? AudioRoute.AUTO : pref;
        if (r == AudioRoute.TV) return true;
        if (r == AudioRoute.HANDHELD) return false;
        return !privateOutputConnected;
    }

    /** Compact diagnostics token describing the selected and effective audio output route. */
    public static String audioRouteSummary(AudioRoute pref, boolean privateOutputConnected) {
        AudioRoute r = pref == null ? AudioRoute.AUTO : pref;
        return r.key + "->" + (shouldRouteAudioToTv(r, privateOutputConnected) ? "tv" : "handheld");
    }

    /** Player-facing subtitle for the Audio Output Route control inside Cast options. */
    public static String audioRouteSubtitle(AudioRoute pref, boolean privateOutputConnected) {
        AudioRoute r = pref == null ? AudioRoute.AUTO : pref;
        if (r == AudioRoute.TV) return "Always send game audio to the TV.";
        if (r == AudioRoute.HANDHELD) return "Always keep game audio on the handheld (TV muted).";
        return privateOutputConnected
                ? "Headphones detected: playing on handheld (TV muted)."
                : "Playing on TV; switches to headphones automatically.";
    }

    /**
     * Returns the floating banner text for discovered receivers on the LAN,
     * or {@code null} when no receiver is currently discovered.
     */
    public static String nearbyBannerText(List<String> tvNames) {
        if (tvNames == null || tvNames.isEmpty()) return null;
        if (tvNames.size() == 1) {
            String raw = tvNames.get(0);
            String name = (raw == null || raw.trim().isEmpty()) ? "Peanuts TV" : raw.trim();
            return name + " nearby: Tap to cast";
        }
        return tvNames.size() + " TVs nearby: Tap to cast";
    }

    public static final int[] QUALITY_MBPS = {15, 20, 30, 40};
    public static final String[] QUALITY_LABELS = {"Smooth", "Balanced", "Crisp", "Max"};

    /** Restricts stream bitrate to the supported presets (default 20 Mbps). */
    public static int sanitizeBitrate(int mbps) {
        return (mbps == 15 || mbps == 20 || mbps == 30 || mbps == 40) ? mbps : 20;
    }

    /** Returns the player-facing preset label for a supported bitrate. */
    public static String qualityLabel(int mbps) {
        switch (sanitizeBitrate(mbps)) {
            case 15: return "Smooth";
            case 30: return "Crisp";
            case 40: return "Max";
            default: return "Balanced";
        }
    }

    /** Returns a compact label + bitrate summary, e.g. {@code Balanced (20 Mbps)}. */
    public static String qualitySummary(int mbps) {
        int br = sanitizeBitrate(mbps);
        return qualityLabel(br) + " (" + br + " Mbps)";
    }

    /**
     * Picks the default handheld screen mode when casting starts. On dual-screen handhelds where
     * the companion is already showing on the second display, defaults the main screen to
     * {@link DefaultHandheldMode#OLED} (or {@link DefaultHandheldMode#TOUCH} without a gamepad)
     * to avoid rendering duplicate companion pages.
     */
    public static DefaultHandheldMode defaultHandheldMode(boolean hasCompanion,
                                                          boolean companionOnOtherDisplay,
                                                          boolean gamepadAttached) {
        if (hasCompanion && !companionOnOtherDisplay) return DefaultHandheldMode.COMPANION;
        return gamepadAttached ? DefaultHandheldMode.OLED : DefaultHandheldMode.TOUCH;
    }

    /**
     * Chooses how {@code GameActivity.onResume()} should handle an active cast session
     * after the activity returns from {@code onStop()}.
     */
    public static WakeAction wakeAction(boolean wasScreenOff, long awayMs, boolean stopOnSleep, boolean discoveredViaMdns) {
        if (wasScreenOff && stopOnSleep) return WakeAction.STOP_NOW;
        if (wasScreenOff || awayMs >= WAKE_BACKGROUND_THRESHOLD_MS) {
            return discoveredViaMdns ? WakeAction.PROBE_THEN_PROMPT : WakeAction.PROMPT_NOW;
        }
        return WakeAction.RESUME_SILENT;
    }

    /**
     * Returns whether an encoder error should trigger an automatic restart attempt
     * within the current retry window.
     */
    public static boolean shouldRetryCodecError(boolean recoverable, int retriesInWindow, long nowMs, long windowStartMs) {
        if (!recoverable) return false;
        if (windowStartMs <= 0 || nowMs - windowStartMs >= CODEC_RETRY_WINDOW_MS) return true;
        return retriesInWindow < CODEC_MAX_RETRIES;
    }

    /** Returns a directional row subtitle telling the player which app to update on version mismatch. */
    public static String versionMismatchRowSub(int tvVersion, int localVersion) {
        if (tvVersion > 0 && tvVersion < localVersion) {
            return "Update Peanuts TV (protocol v" + tvVersion + ")";
        }
        if (tvVersion > localVersion) {
            return "Update Peanuts Native (TV protocol v" + tvVersion + ")";
        }
        return "Update Peanuts TV / Peanuts Native";
    }

    /** Returns a directional toast/notice telling the player which app to update on version mismatch. */
    public static String versionMismatchNotice(String tvName, int tvVersion, int localVersion) {
        String label = (tvName == null || tvName.trim().isEmpty()) ? "TV" : tvName.trim();
        if (tvVersion > 0 && tvVersion < localVersion) {
            return "Update Peanuts TV on " + label + " to cast";
        }
        if (tvVersion > localVersion) {
            return "Update Peanuts Native to cast to " + label;
        }
        return "Update Peanuts TV / Peanuts Native to cast to " + label;
    }
}
