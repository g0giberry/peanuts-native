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
    public static final long POOR_QUALITY_BANNER_CLEAR_MS = 60_000L;

    /**
     * Tracks a persistent in-menu poor-quality warning note that clears when the player lowers
     * quality, stops casting, or after {@link #POOR_QUALITY_BANNER_CLEAR_MS} without new triggers.
     */
    public static final class PoorQualityBanner {
        private boolean active;
        private long lastTriggerMs;

        public void onTriggered(long nowMs) {
            active = true;
            lastTriggerMs = nowMs;
        }

        public boolean onCleanSecond(long nowMs) {
            if (active && nowMs >= lastTriggerMs && (nowMs - lastTriggerMs) >= POOR_QUALITY_BANNER_CLEAR_MS) {
                active = false;
                lastTriggerMs = 0L;
                return true;
            }
            return false;
        }

        public boolean onBitrateChanged(int prevMbps, int nextMbps) {
            if (active && sanitizeBitrate(nextMbps) < sanitizeBitrate(prevMbps)) {
                active = false;
                lastTriggerMs = 0L;
                return true;
            }
            return false;
        }

        public void reset() {
            active = false;
            lastTriggerMs = 0L;
        }

        public boolean isActive() {
            return active;
        }

        public String message(int currentMbps) {
            if (!active) return null;
            String notice = poorQualityNotice(currentMbps);
            return notice != null
                    ? notice
                    : "Unstable stream: try Wi-Fi Smooth in Peanuts TV settings.";
        }
    }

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

    /**
     * Pure-Java closed-loop VBR overshoot governor. Monitors rolling 500 ms sustained and
     * 200 ms burst bitrates (always divided by the fixed window duration so sparse/paused
     * frames never produce bogus spikes), applies fast multiplicative attack down to a 50%
     * floor and slow additive release, and auto-disables if the encoder emits unsolicited
     * keyframes right after governor updates.
     */
    public static final class BitrateGovernor {
        public static final long LONG_WINDOW_NS = 500_000_000L;
        public static final long SHORT_WINDOW_NS = 200_000_000L;
        public static final int MIN_FRAMES_IN_WINDOW = 6;
        public static final int MIN_BURST_FRAMES = 4;
        public static final double ATTACK_LONG_RATIO = 1.15;
        public static final double ATTACK_SHORT_RATIO = 1.45;
        public static final double RELEASE_RATIO = 0.85;
        public static final long ATTACK_COOLDOWN_NS = 300_000_000L;
        public static final long RELEASE_HOLD_NS = 1_500_000_000L;
        public static final long RELEASE_STEP_INTERVAL_NS = 1_000_000_000L;
        public static final double MIN_FLOOR_RATIO = 0.50;
        public static final int MIN_DELTA_BPS = 500_000;
        private static final int RING_CAP = 64;

        private final long[] tsNs = new long[RING_CAP];
        private final int[] bytes = new int[RING_CAP];
        private int pos;
        private int count;

        private int targetBps;
        private int appliedBps;
        private long lastAdjustNs;
        private long belowSinceNs;
        private int framesSinceGovUpdate;
        private int unexpectedIdrs;
        private boolean disabled;

        public BitrateGovernor(int targetBps) {
            reset(targetBps);
        }

        public void reset(int nextTargetBps) {
            int safe = Math.max(2_000_000, nextTargetBps);
            this.targetBps = safe;
            this.appliedBps = safe;
            this.pos = 0;
            this.count = 0;
            this.lastAdjustNs = 0L;
            this.belowSinceNs = 0L;
            this.framesSinceGovUpdate = 0;
            this.unexpectedIdrs = 0;
            this.disabled = false;
        }

        public int targetBps() { return targetBps; }
        public int appliedBps() { return appliedBps; }
        public boolean isDisabled() { return disabled; }
        public boolean isThrottled() { return appliedBps < targetBps; }

        /**
         * Records one encoded non-config frame and returns the new target bitrate in bps
         * when {@code MediaCodec.PARAMETER_KEY_VIDEO_BITRATE} should be updated, or {@code -1}.
         */
        public int onFrame(long nowNs, int frameBytes, boolean isKeyFrame, boolean expectedKeyFrame) {
            if (isKeyFrame && !expectedKeyFrame && framesSinceGovUpdate > 0 && framesSinceGovUpdate <= 3) {
                unexpectedIdrs++;
                if (unexpectedIdrs >= 2 && !disabled) {
                    disabled = true;
                    framesSinceGovUpdate = 0;
                    if (appliedBps != targetBps) {
                        appliedBps = targetBps;
                        return targetBps;
                    }
                    return -1;
                }
            }
            if (framesSinceGovUpdate > 0) {
                framesSinceGovUpdate++;
            }
            if (disabled) return -1;

            tsNs[pos] = nowNs;
            bytes[pos] = Math.max(0, frameBytes);
            pos = (pos + 1) % RING_CAP;
            if (count < RING_CAP) count++;

            long longBytes = 0L;
            int longCount = 0;
            long shortBytes = 0L;
            int shortCount = 0;
            long longCutoff = nowNs - LONG_WINDOW_NS;
            long shortCutoff = nowNs - SHORT_WINDOW_NS;
            for (int i = 0; i < count; i++) {
                int idx = (pos - 1 - i + RING_CAP) % RING_CAP;
                long t = tsNs[idx];
                if (t < longCutoff) break;
                int b = bytes[idx];
                longBytes += b;
                longCount++;
                if (t >= shortCutoff) {
                    shortBytes += b;
                    shortCount++;
                }
            }

            double longBps = (longBytes * 8.0 * 1e9) / LONG_WINDOW_NS;
            double shortBps = (shortBytes * 8.0 * 1e9) / SHORT_WINDOW_NS;
            boolean longOver = longCount >= MIN_FRAMES_IN_WINDOW && longBps > targetBps * ATTACK_LONG_RATIO;
            boolean shortOver = longCount >= MIN_FRAMES_IN_WINDOW && shortCount >= MIN_BURST_FRAMES
                    && shortBps > targetBps * ATTACK_SHORT_RATIO;

            if ((longOver || shortOver)
                    && (lastAdjustNs == 0L || nowNs - lastAdjustNs >= ATTACK_COOLDOWN_NS)) {
                double worstBps = Math.max(longBps, shortCount >= MIN_BURST_FRAMES ? shortBps : 0.0);
                int floorBps = Math.max(2_000_000, (int) Math.round(targetBps * MIN_FLOOR_RATIO));
                int desired = (int) Math.round(appliedBps * (targetBps / worstBps));
                desired = Math.max(floorBps, Math.min(targetBps, desired));
                desired = ((desired + 125_000) / 250_000) * 250_000;
                desired = Math.max(floorBps, Math.min(targetBps, desired));
                belowSinceNs = 0L;
                if (desired < appliedBps && (appliedBps - desired) >= MIN_DELTA_BPS) {
                    appliedBps = desired;
                    lastAdjustNs = nowNs;
                    framesSinceGovUpdate = 1;
                    return appliedBps;
                }
                return -1;
            }

            if (appliedBps < targetBps && longBps < targetBps * RELEASE_RATIO) {
                if (belowSinceNs == 0L) {
                    belowSinceNs = nowNs;
                } else if ((nowNs - belowSinceNs) >= RELEASE_HOLD_NS
                        && (lastAdjustNs == 0L || nowNs - lastAdjustNs >= RELEASE_STEP_INTERVAL_NS)) {
                    int step = Math.max(500_000, (int) Math.round(targetBps * 0.10));
                    int next = Math.min(targetBps, appliedBps + step);
                    if (next > appliedBps) {
                        appliedBps = next;
                        lastAdjustNs = nowNs;
                        framesSinceGovUpdate = 1;
                        return appliedBps;
                    }
                }
            } else if (longBps >= targetBps * RELEASE_RATIO) {
                belowSinceNs = 0L;
            }
            return -1;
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

    /**
     * Returns true when a discovered TV's advertised display height is 720p-class (<= 768,
     * covering 1280x720 and 1366x768 panels) and the requested bitrate exceeds Low (8 Mbps).
     */
    public static boolean shouldAutoCap720p(int tvHeight, int requestedBitrateMbps) {
        return tvHeight > 0 && tvHeight <= 768 && sanitizeBitrate(requestedBitrateMbps) > 8;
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

    /** Returns a static caution when Max (40 Mbps) is selected, or {@code null} for other presets. */
    public static String highBitrateCaution(int mbps) {
        if (sanitizeBitrate(mbps) >= 40) {
            return "Max (40 Mbps) needs strong 5 GHz / Ethernet and a fast TV decoder; switch to Balanced (20 Mbps) if you see stutters.";
        }
        return null;
    }

    /** Returns a one-time poor-Wi-Fi suggestion naming the next lower preset, or {@code null} at Low. */
    public static String poorQualityNotice(int mbps) {
        int next = nextLowerBitrate(mbps);
        if (next <= 0) return null;
        return "Unstable stream: try lowering Stream quality to " + qualitySummary(next) + " in Cast menu";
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
