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
    public static final long MIN_TV_IDR_INTERVAL_MS = 350L;
    public static final long POOR_QUALITY_GRACE_MS = 5_000L;
    public static final long POOR_QUALITY_WINDOW_MS = 10_000L;
    public static final int POOR_QUALITY_IDR_THRESHOLD = 4;

    /**
     * Pure-Java sender-side {@code PNID} cooldown, burst poor-quality detector, and event-ring
     * rate limiter so JVM tests can simulate IDR storms deterministically.
     */
    public static final class IdrMonitor {
        private long lastAcceptedMs;
        private final long[] burstMs = new long[POOR_QUALITY_IDR_THRESHOLD];
        private int pos;
        private int count;
        private boolean notified;
        private int acceptedCount;

        public void reset() {
            lastAcceptedMs = 0L;
            pos = 0;
            count = 0;
            notified = false;
            acceptedCount = 0;
        }

        /**
         * Evaluates an incoming TV {@code PNID} request.
         * Returns {@code 0} when throttled, {@code 1} when accepted normally, or {@code 2} when
         * accepted and triggering the one-time poor-quality notice.
         */
        public int onTvIdrRequest(long nowMs, long sessionStartMs) {
            if (lastAcceptedMs > 0L && nowMs >= lastAcceptedMs
                    && (nowMs - lastAcceptedMs) < MIN_TV_IDR_INTERVAL_MS) {
                return 0;
            }
            lastAcceptedMs = nowMs;
            acceptedCount++;
            if (!notified && sessionStartMs > 0L && (nowMs - sessionStartMs) >= POOR_QUALITY_GRACE_MS) {
                burstMs[pos] = nowMs;
                pos = (pos + 1) % POOR_QUALITY_IDR_THRESHOLD;
                if (count < POOR_QUALITY_IDR_THRESHOLD) count++;
                if (count >= POOR_QUALITY_IDR_THRESHOLD) {
                    long oldest = burstMs[pos];
                    if (nowMs - oldest <= POOR_QUALITY_WINDOW_MS) {
                        notified = true;
                        return 2;
                    }
                }
            }
            return 1;
        }

        /** Rate-limits {@code idr_req} events so IDR storms never evict {@code poor_quality}. */
        public boolean shouldRecordIdrEvent() {
            return acceptedCount <= 3 || (acceptedCount % 10) == 0;
        }

        public int acceptedCount() {
            return acceptedCount;
        }
    }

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

    public static final int[] QUALITY_MBPS = {8, 20, 30, 40};
    public static final String[] QUALITY_LABELS = {"Low", "Balanced", "High", "Max"};

    /** Restricts stream bitrate to the supported presets (migrating legacy 15 -> 8, default 20). */
    public static int sanitizeBitrate(int mbps) {
        if (mbps == 15) return 8;
        return (mbps == 8 || mbps == 20 || mbps == 30 || mbps == 40) ? mbps : 20;
    }

    /** Returns the target encoder width for a stream quality preset (Low uses 720p). */
    public static int streamWidth(int mbps) {
        return sanitizeBitrate(mbps) <= 8 ? 1280 : 1920;
    }

    /** Returns the target encoder height for a stream quality preset (Low uses 720p). */
    public static int streamHeight(int mbps) {
        return sanitizeBitrate(mbps) <= 8 ? 720 : 1080;
    }

    /** Returns true when the preset should prefer CBR (all presets prefer VBR so quiet scenes stay small on weak Wi-Fi). */
    public static boolean preferCbr(int mbps) {
        return false;
    }

    /** Returns the player-facing preset label for a supported bitrate. */
    public static String qualityLabel(int mbps) {
        switch (sanitizeBitrate(mbps)) {
            case 8: return "Low";
            case 30: return "High";
            case 40: return "Max";
            default: return "Balanced";
        }
    }

    /** Returns the resolution and bitrate label shown beside the quality slider. */
    public static String qualityValueLabel(int mbps) {
        int br = sanitizeBitrate(mbps);
        return streamHeight(br) + "p, " + br + " Mbps";
    }

    /** Returns a compact label + resolution + bitrate summary, e.g. {@code Balanced (1080p, 20 Mbps)}. */
    public static String qualitySummary(int mbps) {
        int br = sanitizeBitrate(mbps);
        return qualityLabel(br) + " (" + qualityValueLabel(br) + ")";
    }

    /** Returns the next lower quality preset bitrate, or {@code -1} when already at Low (8 Mbps). */
    public static int nextLowerBitrate(int mbps) {
        switch (sanitizeBitrate(mbps)) {
            case 40: return 30;
            case 30: return 20;
            case 20: return 8;
            default: return -1;
        }
    }

    /** Returns a one-time poor-Wi-Fi suggestion naming the next lower preset, or {@code null} at Low. */
    public static String poorQualityNotice(int mbps) {
        int next = nextLowerBitrate(mbps);
        if (next <= 0) return null;
        return "Spotty Wi-Fi: try lowering Stream quality to " + qualitySummary(next) + " in Cast menu";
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
