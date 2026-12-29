// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure Java state, protocol, preset, and audio-fade helpers for the Peanuts TV receiver.
 * Contains no Android dependencies so JVM tests can verify every transition directly.
 */
public final class TvReceiverPolicy {
    public static final int PROTOCOL_VERSION = 1;

    public static final int MAGIC_DATA = 0x504E5456;       // "PNTV"
    public static final int DATA_HEADER_BYTES = 24;
    public static final int MAGIC_IDR = 0x504E4944;        // "PNID"
    public static final int MAGIC_DISCONNECT = 0x504E4443; // "PNDC"
    public static final int MAGIC_AUDIO = 0x504E4155;      // "PNAU"
    public static final int AUDIO_HEADER_BYTES = 16;
    public static final int MAGIC_REFRESH = 0x504E5246;    // "PNRF"
    public static final int REFRESH_PACKET_BYTES = 12;

    public static final int MAGIC_HELLO = 0x504E4845;      // "PNHE"
    public static final int HELLO_PACKET_BYTES = 16;
    public static final int HELLO_FLAG_HEVC = 1;
    public static final int HELLO_FLAG_PROBE = 2;
    public static final int HELLO_FLAG_AUTO_720P = 4;
    public static final int MAGIC_HELLO_OK = 0x504E4F4B;   // "PNOK"
    public static final int HELLO_OK_PACKET_BYTES = 24;
    public static final int HELLO_STATUS_OK = 0;
    public static final int HELLO_STATUS_BUSY = 1;
    public static final int HELLO_STATUS_VERSION_MISMATCH = 2;

    public static final int MAGIC_PREWARM = 0x504E5052;    // "PNPR"
    public static final int PREWARM_HEADER_BYTES = 14;
    public static final int PREWARM_NAME_MAX_BYTES = 96;

    public static final int MAGIC_STATS = 0x504E5354;      // "PNST"
    public static final int STATS_HEADER_BYTES = 16;
    public static final int STATS_FLAG_REQUEST = 0;
    public static final int STATS_FLAG_RESPONSE = 1;
    public static final int STATS_FLAG_TRACE_REQ = 2;
    public static final int STATS_FLAG_TRACE_RESP = 3;
    public static final int STATS_MAX_PAYLOAD_BYTES = 1100;
    public static final int STATS_TRACE_REQ_BYTES = 20;
    public static final int STATS_TRACE_RESP_HEADER_BYTES = 24;
    public static final int STATS_TRACE_CHUNK_MAX_BYTES = 1080;
    public static final int STATS_TRACE_MAX_PAGES = 32;
    public static final int STATS_TRACE_MAX_RAW_BYTES = 131072;

    /** WMM AC_VI / DSCP CS5 traffic class hint for low-latency UDP sockets. */
    public static final int IP_TOS_AC_VI = 0xA0;

    public static final int DISCONNECT_BURST_COUNT = 3;
    public static final long DISCONNECT_BURST_SPACING_MS = 20L;

    public static final long STREAM_PAUSE_MS = 2000L;
    public static final long STREAM_IDLE_TIMEOUT_MS = 12_000L;
    public static final long PREWARM_TIMEOUT_MS = 5000L;
    public static final long BACK_DOUBLE_PRESS_MS = 2000L;
    public static final long HUD_AUTO_HIDE_MS = 4000L;
    public static final long QUALITY_HINT_HIDE_MS = 6000L;
    public static final long AUDIO_SILENCE_PAUSE_MS = 150L;
    public static final int AUDIO_STALE_SEQ_WINDOW = 64;
    public static final long AUDIO_BURST_SETTLE_MS = 3L;
    public static final long AUDIO_RECOVERY_MAX_WAIT_MS = 30L;
    public static final long AUDIO_UNDERRUN_COOLDOWN_MS = 250L;
    public static final long IDR_RETRY_MS = 150L;
    public static final long POST_DISCONNECT_GRACE_MS = 600L;
    public static final long QUALITY_GRACE_MS = 5_000L;
    public static final int QUALITY_RING_SECS = 10;

    /**
     * Pure-Java TV-side 10-second rolling monitor for drops, IDR requests, and audio underruns.
     * Fires once per session after a 5 s startup grace window.
     */
    public static final class QualityMonitor {
        private final long[] recentDrops = new long[QUALITY_RING_SECS];
        private final long[] recentIdrs = new long[QUALITY_RING_SECS];
        private final int[] recentAudUnder = new int[QUALITY_RING_SECS];
        private int pos;
        private int fill;
        private boolean notified;

        public void reset() {
            Arrays.fill(recentDrops, 0L);
            Arrays.fill(recentIdrs, 0L);
            Arrays.fill(recentAudUnder, 0);
            pos = 0;
            fill = 0;
            notified = false;
        }

        /** Records one 1-second stats window; returns a detail string once on trigger, else null. */
        public String recordSecond(long nowMs, long sessionStartMs, long drops, long idrs, int audUnder) {
            if (notified || sessionStartMs <= 0L || (nowMs - sessionStartMs) < QUALITY_GRACE_MS) {
                return null;
            }
            recentDrops[pos] = Math.max(0L, drops);
            recentIdrs[pos] = Math.max(0L, idrs);
            recentAudUnder[pos] = Math.max(0, audUnder);
            pos = (pos + 1) % QUALITY_RING_SECS;
            if (fill < QUALITY_RING_SECS) fill++;
            long sumDrops = 0L;
            long sumIdrs = 0L;
            int sumAudUnder = 0;
            for (int i = 0; i < fill; i++) {
                sumDrops += recentDrops[i];
                sumIdrs += recentIdrs[i];
                sumAudUnder += recentAudUnder[i];
            }
            if (sumDrops >= 4L || sumIdrs >= 4L || sumAudUnder >= 3) {
                notified = true;
                return "drops=" + sumDrops + " idr=" + sumIdrs + " aud=" + sumAudUnder;
            }
            return null;
        }
    }

    /**
     * Thread-safe adaptive {@code AudioTrack} buffer/prefill tuner. Steps up through
     * {@code 64/96/128 ms} ({@code 6/9/12} pkts) when FastMixer is unavailable ({@code perf=0})
     * or when underruns persist over a rolling 10 s window past the startup grace period.
     */
    public static final class AudioBufferTuner {
        private static final int[] TIERS_BUF_MS = {64, 96, 128};
        private static final int[] TIERS_PREFILL_PKTS = {6, 9, 12};
        private static final int AUDIO_ADAPT_RING_SECS = 10;
        private static final long AUDIO_ADAPT_COOLDOWN_MS = 10_000L;

        private int baseTier;
        private int tier;
        private boolean fastMixerDenied;
        private final int[] ring = new int[AUDIO_ADAPT_RING_SECS];
        private int pos;
        private int fill;
        private long lastStepUpMs;

        public AudioBufferTuner(LatencyPreset preset) {
            this.baseTier = presetTier(preset);
            this.tier = this.baseTier;
        }

        private static int presetTier(LatencyPreset p) {
            return p == LatencyPreset.WIFI_SMOOTH ? 1 : 0;
        }

        private void clearRingLocked() {
            Arrays.fill(ring, 0);
            pos = 0;
            fill = 0;
        }

        public synchronized void setPreset(LatencyPreset preset) {
            baseTier = presetTier(preset);
            tier = Math.max(baseTier, fastMixerDenied ? 1 : 0);
            clearRingLocked();
            lastStepUpMs = 0L;
        }

        public synchronized void resetForSession() {
            tier = Math.max(baseTier, fastMixerDenied ? 1 : 0);
            clearRingLocked();
            lastStepUpMs = 0L;
        }

        /** Records AudioTrack performance mode; returns true if the buffer tier was raised. */
        public synchronized boolean onTrackPerformanceMode(int perfMode) {
            if (perfMode == 0) {
                fastMixerDenied = true;
                if (tier < 1) {
                    tier = 1;
                    clearRingLocked();
                    return true;
                }
            }
            return false;
        }

        /** Records one 1-second audio underrun delta; returns true if the buffer tier stepped up. */
        public synchronized boolean recordSecond(long nowMs, long sessionStartMs, int underrunDelta) {
            if (sessionStartMs <= 0L || (nowMs - sessionStartMs) < QUALITY_GRACE_MS) {
                return false;
            }
            ring[pos] = Math.max(0, underrunDelta);
            pos = (pos + 1) % ring.length;
            if (fill < ring.length) fill++;
            if (tier >= TIERS_BUF_MS.length - 1) return false;
            if (lastStepUpMs > 0L && (nowMs - lastStepUpMs) < AUDIO_ADAPT_COOLDOWN_MS) return false;
            int underrunSum = 0;
            int underrunSecs = 0;
            for (int i = 0; i < fill; i++) {
                int v = ring[i];
                underrunSum += v;
                if (v > 0) underrunSecs++;
            }
            if (underrunSecs >= 3 || underrunSum >= 10) {
                tier++;
                clearRingLocked();
                lastStepUpMs = nowMs;
                return true;
            }
            return false;
        }

        public synchronized int effectiveBufferMs() {
            return TIERS_BUF_MS[tier];
        }

        public synchronized int effectivePrefillPkts() {
            return TIERS_PREFILL_PKTS[tier];
        }

        public synchronized int baseBufferMs() {
            return TIERS_BUF_MS[baseTier];
        }

        public synchronized boolean isAdapted() {
            return effectiveBufferMs() > baseBufferMs();
        }

        public synchronized boolean isFastMixerDenied() {
            return fastMixerDenied;
        }
    }

    public enum StreamState {
        IDLE,
        PREPARING,
        STREAMING,
        PAUSED_WAIT
    }

    public static final class HelloPacket {
        public final int version;
        public final int flags;
        public final long sessionId;

        public HelloPacket(int version, int flags, long sessionId) {
            this.version = version;
            this.flags = flags;
            this.sessionId = sessionId;
        }
    }

    public static final class PrewarmPacket {
        public final int done;
        public final int total;
        public final String title;

        public PrewarmPacket(int done, int total, String title) {
            this.done = done;
            this.total = total;
            this.title = title;
        }
    }

    public static final class StatsPacket {
        public final int flags;
        public final long nonce;
        public final String jsonPayload;

        public StatsPacket(int flags, long nonce, String jsonPayload) {
            this.flags = flags;
            this.nonce = nonce;
            this.jsonPayload = jsonPayload;
        }
    }

    public static final class StatsTraceReq {
        public final long nonce;
        public final int snapshotId;
        public final int pageIdx;

        public StatsTraceReq(long nonce, int snapshotId, int pageIdx) {
            this.nonce = nonce;
            this.snapshotId = snapshotId;
            this.pageIdx = pageIdx;
        }
    }

    public static final class StatsTracePage {
        public final long nonce;
        public final int snapshotId;
        public final int pageIdx;
        public final int pageCount;
        public final byte[] data;

        public StatsTracePage(long nonce, int snapshotId, int pageIdx, int pageCount, byte[] data) {
            this.nonce = nonce;
            this.snapshotId = snapshotId;
            this.pageIdx = pageIdx;
            this.pageCount = pageCount;
            this.data = data == null ? new byte[0] : data;
        }
    }

    public enum HudMode {
        AUTO("auto", "Auto-hide"),
        ALWAYS("always", "Always on"),
        OFF("off", "Off");

        public final String key;
        public final String label;

        HudMode(String key, String label) {
            this.key = key;
            this.label = label;
        }

        public static HudMode fromKey(String key) {
            if (key != null) {
                for (HudMode m : values()) {
                    if (m.key.equals(key)) return m;
                }
            }
            return AUTO;
        }

        public HudMode next() {
            HudMode[] v = values();
            return v[(ordinal() + 1) % v.length];
        }

        public HudMode prev() {
            HudMode[] v = values();
            return v[(ordinal() - 1 + v.length) % v.length];
        }
    }

    public enum LatencyPreset {
        LOW_LATENCY("low", "Low Latency", 64, 6, 10),
        WIFI_SMOOTH("smooth", "Wi-Fi Smooth", 96, 9, 20);

        public final String key;
        public final String label;
        public final int bufferMs;
        public final int prefillPkts;
        public final int videoCushionMs;

        LatencyPreset(String key, String label, int bufferMs, int prefillPkts, int videoCushionMs) {
            this.key = key;
            this.label = label;
            this.bufferMs = bufferMs;
            this.prefillPkts = prefillPkts;
            this.videoCushionMs = videoCushionMs;
        }

        public static LatencyPreset fromKey(String key) {
            if (key != null) {
                for (LatencyPreset p : values()) {
                    if (p.key.equals(key)) return p;
                }
            }
            return LOW_LATENCY;
        }

        public LatencyPreset next() {
            LatencyPreset[] v = values();
            return v[(ordinal() + 1) % v.length];
        }

        public LatencyPreset prev() {
            LatencyPreset[] v = values();
            return v[(ordinal() - 1 + v.length) % v.length];
        }
    }

    public enum DisplayPref {
        NATIVE("native", "TV Native"),
        MODE_1080P60("1080p60", "1080p 60 Hz");

        public final String key;
        public final String label;

        DisplayPref(String key, String label) {
            this.key = key;
            this.label = label;
        }

        public static DisplayPref fromKey(String key) {
            if (key != null) {
                for (DisplayPref d : values()) {
                    if (d.key.equals(key)) return d;
                }
            }
            return NATIVE;
        }

        public DisplayPref next() {
            DisplayPref[] v = values();
            return v[(ordinal() + 1) % v.length];
        }

        public DisplayPref prev() {
            DisplayPref[] v = values();
            return v[(ordinal() - 1 + v.length) % v.length];
        }
    }

    private TvReceiverPolicy() {}

    /** Evaluates the stream-idle watchdog from elapsed time since the last video packet. */
    public static StreamState evaluateWatchdog(StreamState current, long nowMs, long lastVideoPktMs) {
        if (current == null || current == StreamState.IDLE) return StreamState.IDLE;
        if (current == StreamState.PREPARING) return StreamState.PREPARING;
        long gapMs = nowMs - lastVideoPktMs;
        if (gapMs >= STREAM_IDLE_TIMEOUT_MS) return StreamState.IDLE;
        if (gapMs >= STREAM_PAUSE_MS) return StreamState.PAUSED_WAIT;
        return StreamState.STREAMING;
    }

    /** Returns IDLE when no {@code PNPR} prewarm heartbeat has arrived within the timeout. */
    public static StreamState evaluatePreparingTimeout(long nowMs, long lastPrewarmMs) {
        if (lastPrewarmMs <= 0L) return StreamState.PREPARING;
        return (nowMs - lastPrewarmMs) >= PREWARM_TIMEOUT_MS ? StreamState.IDLE : StreamState.PREPARING;
    }

    /** Returns true when a second Back press arrived within the disconnect confirmation window. */
    public static boolean isDoubleBackConfirm(long nowMs, long lastBackMs) {
        return lastBackMs > 0L && nowMs >= lastBackMs && (nowMs - lastBackMs) <= BACK_DOUBLE_PRESS_MS;
    }

    /** Formats active display mode resolution and refresh rate (e.g. {@code 3840x2160 @ 59.94 Hz}). */
    public static String formatDisplayMode(int width, int height, float refreshHz) {
        if (width <= 0 || height <= 0 || refreshHz <= 0f) return "";
        return String.format(Locale.ROOT, "%dx%d @ %.2f Hz", width, height, refreshHz);
    }

    /** Formats {@code DisplayPref.label} with active resolution/refresh when {@code NATIVE} is active. */
    public static String formatDisplayPrefLabel(DisplayPref pref, int width, int height, float refreshHz) {
        DisplayPref p = pref == null ? DisplayPref.NATIVE : pref;
        String mode = formatDisplayMode(width, height, refreshHz);
        if (p == DisplayPref.NATIVE && !mode.isEmpty()) {
            return p.label + " (" + mode + ")";
        }
        return p.label;
    }

    /** Clamps an advertised display mode for the DNS-SD beacon, falling back to 1920x1080@60. */
    public static int[] sanitizeBeaconMode(int width, int height, float refreshHz) {
        int w = width;
        int h = height;
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        } else {
            if (w < 320) w = 320;
            else if (w > 7680) w = 7680;
            if (h < 240) h = 240;
            else if (h > 4320) h = 4320;
        }
        int fps = (Float.isFinite(refreshHz) && refreshHz >= 20f && refreshHz <= 240f)
                ? Math.round(refreshHz)
                : 60;
        return new int[] {w, h, fps};
    }

    /** Resolves visible output size from {@code MediaFormat} dimensions and optional crop rect. */
    public static int[] resolveOutputSize(int width, int height,
                                          int cropLeft, int cropRight, int cropTop, int cropBottom) {
        if (cropLeft >= 0 && cropRight >= cropLeft && cropTop >= 0 && cropBottom >= cropTop) {
            int cw = cropRight - cropLeft + 1;
            int ch = cropBottom - cropTop + 1;
            if (cw > 0 && ch > 0 && (width <= 0 || cw <= width) && (height <= 0 || ch <= height)) {
                return new int[] {cw, ch};
            }
        }
        return new int[] {Math.max(0, width), Math.max(0, height)};
    }

    /**
     * Formats compact TV GPU/RAM telemetry for {@code PNST} diagnostics, shortening
     * {@code GL_VERSION} to {@code ES<M>.<N>} and capping the renderer to 36 chars so
     * payloads stay well under the 1100-byte limit and avoid false PII redactions.
     */
    public static String formatTvGpuSummary(String renderer, String glVersion,
                                            boolean hasPresentationTime, long totalRamMb) {
        String ren = cleanGpuRenderer(renderer);
        String es = shortenGlVersion(glVersion);
        String ramPart = totalRamMb > 0L
                ? String.format(Locale.ROOT, " %.1fGB", totalRamMb / 1024.0)
                : "";
        String out = ren + " (" + es + ", pt=" + (hasPresentationTime ? 1 : 0) + ")" + ramPart;
        return out.length() > 64 ? out.substring(0, 64).trim() : out;
    }

    private static String cleanGpuRenderer(String raw) {
        if (raw == null || raw.isEmpty()) return "unknown";
        StringBuilder sb = new StringBuilder(raw.length());
        boolean lastSpace = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '"' || c == '\\' || Character.isWhitespace(c)) {
                if (!lastSpace && sb.length() > 0) {
                    sb.append(' ');
                    lastSpace = true;
                }
            } else {
                sb.append(c);
                lastSpace = false;
            }
            if (sb.length() >= 36) break;
        }
        String s = sb.toString().trim();
        return s.isEmpty() ? "unknown" : s;
    }

    private static String shortenGlVersion(String glVersion) {
        if (glVersion == null || glVersion.isEmpty()) return "ES?";
        String s = glVersion.trim();
        int idx = s.toLowerCase(Locale.ROOT).indexOf("opengl es");
        if (idx < 0) return "ES?";
        int i = idx + "opengl es".length();
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '-')) i++;
        int start = i;
        while (i < s.length()) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.') i++;
            else break;
        }
        if (i == start) return "ES?";
        String ver = s.substring(start, i);
        if (ver.endsWith(".")) ver = ver.substring(0, ver.length() - 1);
        return ver.isEmpty() ? "ES?" : "ES" + ver;
    }

    /**
     * Formats non-location Wi-Fi RF link telemetry for {@code PNST} diagnostics
     * (for example {@code wifi(2.4GHz/72M/-71dBm/n)}), or {@code "wifi"} when unavailable.
     */
    public static String formatWifiSummary(int freqMhz, int linkMbps, int rssiDbm, int wifiStandard) {
        StringBuilder parts = new StringBuilder(32);
        if (freqMhz >= 2400 && freqMhz <= 2500) appendWifiPart(parts, "2.4GHz");
        else if (freqMhz >= 4900 && freqMhz < 5925) appendWifiPart(parts, "5GHz");
        else if (freqMhz >= 5925 && freqMhz <= 7125) appendWifiPart(parts, "6GHz");
        if (linkMbps > 0) appendWifiPart(parts, linkMbps + "M");
        if (rssiDbm > -127 && rssiDbm < 0) appendWifiPart(parts, rssiDbm + "dBm");
        String std = wifiStandardLabel(wifiStandard);
        if (!std.isEmpty()) appendWifiPart(parts, std);
        return parts.length() == 0 ? "wifi" : "wifi(" + parts + ")";
    }

    private static void appendWifiPart(StringBuilder sb, String part) {
        if (sb.length() > 0) sb.append('/');
        sb.append(part);
    }

    private static String wifiStandardLabel(int std) {
        switch (std) {
            case 4: return "n";
            case 5: return "ac";
            case 6: return "ax";
            case 7: return "ad";
            case 8: return "be";
            default: return "";
        }
    }

    /** Returns a one-time poor-Wi-Fi hint tailored to the active TV latency preset. */
    public static String poorQualityHint(LatencyPreset preset) {
        if (preset == null || preset == LatencyPreset.LOW_LATENCY) {
            return "Unstable stream: try lowering Stream quality on handheld or Wi-Fi Smooth in TV Settings";
        }
        return "Unstable stream: try lowering Stream quality to Low (720p) on handheld";
    }

    /** Returns true if {@code buf[0..len)} begins with the big-endian 4-byte control magic. */
    public static boolean isControlMagic(byte[] buf, int len, int expectedMagic) {
        if (buf == null || len < 4 || buf.length < 4) return false;
        return getInt(buf, 0) == expectedMagic;
    }

    /** Encodes a 4-byte big-endian control packet ({@code PNID} or {@code PNDC}). */
    public static byte[] encodeControlPacket(int magic) {
        byte[] b = new byte[4];
        putInt(b, 0, magic);
        return b;
    }

    /** Returns true when a non-keyframe skips ahead of the last frame fed to the decoder. */
    public static boolean hasFrameGap(int lastFedFrameId, int nextFrameId) {
        return lastFedFrameId >= 0 && (nextFrameId - lastFedFrameId) != 1;
    }

    /** Returns true when an incoming frame ID is a stale or duplicate fragment (wrap-safe). */
    public static boolean isStaleOrDuplicateFrame(int lastFedFrameId, int curFrameId, int incomingFrameId) {
        if (lastFedFrameId >= 0 && incomingFrameId <= lastFedFrameId && (lastFedFrameId - incomingFrameId) < 1000) {
            return true;
        }
        return curFrameId >= 0 && incomingFrameId < curFrameId && (curFrameId - incomingFrameId) < 1000;
    }

    /** Returns true when a stray video packet right after disconnect should be ignored. */
    public static boolean shouldIgnorePostDisconnectVideo(long nowMs, long lastDisconnectMs, boolean sameSender) {
        return sameSender && lastDisconnectMs > 0L && nowMs >= lastDisconnectMs
                && (nowMs - lastDisconnectMs) < POST_DISCONNECT_GRACE_MS;
    }

    /** Rate-limits {@code idr_req} events so IDR storms never evict {@code poor_quality}. */
    public static boolean shouldRecordIdrEvent(long totalIdrReqs) {
        return totalIdrReqs <= 3L || (totalIdrReqs % 10L) == 0L;
    }

    /**
     * Wrap-safe backward staleness check for {@code PNAU} audio sequence numbers.
     * Bounds the backward window to {@link #AUDIO_STALE_SEQ_WINDOW} (~320 ms) so a sender
     * restart (e.g. switching games resets {@code seq} to 0) is accepted immediately.
     */
    public static boolean isStaleAudioSeq(boolean hasLast, int lastSeq, int incomingSeq) {
        if (!hasLast) return false;
        int delta = incomingSeq - lastSeq;
        return delta <= 0 && delta > -AUDIO_STALE_SEQ_WINDOW;
    }

    /** Wrap-safe signed 32-bit comparator for ordering a drained audio packet batch. */
    public static int compareAudioSeq(int a, int b) {
        return a - b;
    }

    /** Rate-limits {@code audio_trim} events so noisy Wi-Fi never evicts other events. */
    public static boolean shouldRecordAudioTrimEvent(long totalTrimEvents) {
        return totalTrimEvents <= 3L || (totalTrimEvents % 10L) == 0L;
    }

    /** Result of planning a steady-state {@code AudioTrack} batch write. */
    public static final class AudioBurstPlan {
        public final int dropOldest;
        public final int writeCount;
        public final boolean fadeFirst;

        public AudioBurstPlan(int dropOldest, int writeCount, boolean fadeFirst) {
            this.dropOldest = dropOldest;
            this.writeCount = writeCount;
            this.fadeFirst = fadeFirst;
        }
    }

    /**
     * Plans a steady-state write from a sorted batch of {@code batchCount} packets given
     * {@code availPkts} estimated free slots before {@code AudioTrack} high-watermark.
     * Trims the oldest stale packets first so live audio is retained instead of overflowing.
     */
    public static AudioBurstPlan planSteadyAudioWrite(int batchCount, int availPkts) {
        if (batchCount <= 0) return new AudioBurstPlan(0, 0, false);
        int keep = Math.min(batchCount, Math.max(1, availPkts));
        int dropOldest = batchCount - keep;
        return new AudioBurstPlan(dropOldest, keep, dropOldest >= 2);
    }

    /**
     * Returns true when incoming audio should enter the burst-settle recovery ring.
     * Only triggers on stopped tracks, true buffer-exceeding stalls ({@code >= bufferMs}),
     * or post-underrun bursts ({@code >= prefillPkts}), avoiding false pauses on normal
     * Wi-Fi jitter spikes or lone delayed {@code getUnderrunCount()} ticks.
     */
    public static boolean shouldEnterAudioRecovery(boolean playing, long gapMs, int bufferMs,
                                                   int validCount, int prefillPkts, int underrunDelta) {
        if (!playing) return true;
        int stallThresholdMs = Math.max(40, bufferMs);
        if (gapMs >= stallThresholdMs) return true;
        return underrunDelta > 0 && validCount >= Math.max(2, prefillPkts);
    }

    /**
     * Returns true when the burst-settle recovery ring should commit atomically to
     * {@code AudioTrack}: requires {@code prefillPkts} buffered and either a quiet
     * settle timeout (burst ended) or the maximum recovery wait cap.
     */
    public static boolean shouldCommitAudioRecovery(int ringCount, int prefillPkts,
                                                    boolean quietTimeout, long recoveryElapsedMs) {
        if (ringCount < prefillPkts) return false;
        return quietTimeout || recoveryElapsedMs >= AUDIO_RECOVERY_MAX_WAIT_MS;
    }

    /** Encodes a 12-byte big-endian refresh-period packet ({@code PNRF} + 8-byte periodNs). */
    public static byte[] encodeRefreshPacket(long refreshPeriodNs) {
        byte[] b = new byte[REFRESH_PACKET_BYTES];
        putInt(b, 0, MAGIC_REFRESH);
        putLong(b, 4, refreshPeriodNs);
        return b;
    }

    /** Decodes a {@code PNRF} refresh-period packet in nanoseconds, or {@code 0} if invalid. */
    public static long decodeRefreshPacket(byte[] buf, int len) {
        if (buf == null || len < REFRESH_PACKET_BYTES || buf.length < REFRESH_PACKET_BYTES) return 0L;
        if (!isControlMagic(buf, len, MAGIC_REFRESH)) return 0L;
        long v = getLong(buf, 4);
        return v > 0L ? v : 0L;
    }

    public static HelloPacket decodeHello(byte[] buf, int len) {
        if (buf == null || len < HELLO_PACKET_BYTES || buf.length < HELLO_PACKET_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_HELLO)) return null;
        return new HelloPacket(getShort(buf, 4) & 0xFFFF, getShort(buf, 6) & 0xFFFF, getLong(buf, 8));
    }

    public static byte[] encodeHelloOk(int tvVersion, int status, long sessionId, long refreshPeriodNs) {
        byte[] b = new byte[HELLO_OK_PACKET_BYTES];
        putInt(b, 0, MAGIC_HELLO_OK);
        putShort(b, 4, tvVersion & 0xFFFF);
        b[6] = (byte) (status & 0xFF);
        b[7] = 0;
        putLong(b, 8, sessionId);
        putLong(b, 16, Math.max(0L, refreshPeriodNs));
        return b;
    }

    public static PrewarmPacket decodePrewarm(byte[] buf, int len) {
        if (buf == null || len < PREWARM_HEADER_BYTES || buf.length < PREWARM_HEADER_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_PREWARM)) return null;
        int done = getInt(buf, 4);
        int total = getInt(buf, 8);
        int nameLen = getShort(buf, 12) & 0xFFFF;
        if (nameLen > PREWARM_NAME_MAX_BYTES || PREWARM_HEADER_BYTES + nameLen > len
                || PREWARM_HEADER_BYTES + nameLen > buf.length) {
            return null;
        }
        String title = nameLen > 0
                ? new String(Arrays.copyOfRange(buf, PREWARM_HEADER_BYTES, PREWARM_HEADER_BYTES + nameLen),
                        StandardCharsets.UTF_8)
                : "";
        return new PrewarmPacket(Math.max(0, done), Math.max(0, total), title);
    }

    /** Encodes a 16-byte {@code PNST} diagnostics request packet. */
    public static byte[] encodeStatsRequest(long nonce) {
        byte[] b = new byte[STATS_HEADER_BYTES];
        putInt(b, 0, MAGIC_STATS);
        putShort(b, 4, STATS_FLAG_REQUEST);
        putShort(b, 6, 0);
        putLong(b, 8, nonce);
        return b;
    }

    /** Decodes a {@code PNST} diagnostics request packet, or null if malformed. */
    public static StatsPacket decodeStatsRequest(byte[] buf, int len) {
        if (buf == null || len < STATS_HEADER_BYTES || buf.length < STATS_HEADER_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_STATS)) return null;
        int flags = getShort(buf, 4) & 0xFFFF;
        if (flags != STATS_FLAG_REQUEST) return null;
        return new StatsPacket(flags, getLong(buf, 8), "");
    }

    /** Encodes a {@code PNST} diagnostics response packet with UTF-8 boundary-safe truncation. */
    public static byte[] encodeStatsResponse(long nonce, String jsonPayload) {
        String safe = truncateUtf8(jsonPayload == null ? "{}" : jsonPayload, STATS_MAX_PAYLOAD_BYTES);
        byte[] body = safe.getBytes(StandardCharsets.UTF_8);
        byte[] b = new byte[STATS_HEADER_BYTES + body.length];
        putInt(b, 0, MAGIC_STATS);
        putShort(b, 4, STATS_FLAG_RESPONSE);
        putShort(b, 6, body.length);
        putLong(b, 8, nonce);
        if (body.length > 0) {
            System.arraycopy(body, 0, b, STATS_HEADER_BYTES, body.length);
        }
        return b;
    }

    /** Decodes a {@code PNST} diagnostics response packet, or null if malformed. */
    public static StatsPacket decodeStatsResponse(byte[] buf, int len) {
        if (buf == null || len < STATS_HEADER_BYTES || buf.length < STATS_HEADER_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_STATS)) return null;
        int flags = getShort(buf, 4) & 0xFFFF;
        if (flags != STATS_FLAG_RESPONSE) return null;
        int bodyLen = getShort(buf, 6) & 0xFFFF;
        if (bodyLen > STATS_MAX_PAYLOAD_BYTES || STATS_HEADER_BYTES + bodyLen > len
                || STATS_HEADER_BYTES + bodyLen > buf.length) {
            return null;
        }
        String json = bodyLen > 0
                ? new String(Arrays.copyOfRange(buf, STATS_HEADER_BYTES, STATS_HEADER_BYTES + bodyLen),
                        StandardCharsets.UTF_8)
                : "";
        return new StatsPacket(flags, getLong(buf, 8), json);
    }

    /** Encodes a 20-byte {@code PNST} paged trace request packet. */
    public static byte[] encodeStatsTraceRequest(long nonce, int snapshotId, int pageIdx) {
        byte[] b = new byte[STATS_TRACE_REQ_BYTES];
        putInt(b, 0, MAGIC_STATS);
        putShort(b, 4, STATS_FLAG_TRACE_REQ);
        putShort(b, 6, pageIdx & 0xFFFF);
        putLong(b, 8, nonce);
        putInt(b, 16, snapshotId);
        return b;
    }

    /** Decodes a {@code PNST} paged trace request packet, or null if malformed. */
    public static StatsTraceReq decodeStatsTraceRequest(byte[] buf, int len) {
        if (buf == null || len < STATS_TRACE_REQ_BYTES || buf.length < STATS_TRACE_REQ_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_STATS)) return null;
        int flags = getShort(buf, 4) & 0xFFFF;
        if (flags != STATS_FLAG_TRACE_REQ) return null;
        int pageIdx = getShort(buf, 6) & 0xFFFF;
        if (pageIdx >= STATS_TRACE_MAX_PAGES) return null;
        return new StatsTraceReq(getLong(buf, 8), getInt(buf, 16), pageIdx);
    }

    /** Encodes a {@code PNST} paged trace response chunk packet. */
    public static byte[] encodeStatsTracePage(long nonce, int snapshotId, int pageIdx, int pageCount, byte[] chunk) {
        int n = chunk == null ? 0 : Math.min(chunk.length, STATS_TRACE_CHUNK_MAX_BYTES);
        byte[] b = new byte[STATS_TRACE_RESP_HEADER_BYTES + n];
        putInt(b, 0, MAGIC_STATS);
        putShort(b, 4, STATS_FLAG_TRACE_RESP);
        putShort(b, 6, n);
        putLong(b, 8, nonce);
        putInt(b, 16, snapshotId);
        putShort(b, 20, pageIdx & 0xFFFF);
        putShort(b, 22, pageCount & 0xFFFF);
        if (n > 0) {
            System.arraycopy(chunk, 0, b, STATS_TRACE_RESP_HEADER_BYTES, n);
        }
        return b;
    }

    /** Decodes a {@code PNST} paged trace response packet, or null if malformed. */
    public static StatsTracePage decodeStatsTracePage(byte[] buf, int len) {
        if (buf == null || len < STATS_TRACE_RESP_HEADER_BYTES || buf.length < STATS_TRACE_RESP_HEADER_BYTES) {
            return null;
        }
        if (!isControlMagic(buf, len, MAGIC_STATS)) return null;
        int flags = getShort(buf, 4) & 0xFFFF;
        if (flags != STATS_FLAG_TRACE_RESP) return null;
        int bodyLen = getShort(buf, 6) & 0xFFFF;
        if (bodyLen > STATS_TRACE_CHUNK_MAX_BYTES
                || STATS_TRACE_RESP_HEADER_BYTES + bodyLen > len
                || STATS_TRACE_RESP_HEADER_BYTES + bodyLen > buf.length) {
            return null;
        }
        int snapshotId = getInt(buf, 16);
        int pageIdx = getShort(buf, 20) & 0xFFFF;
        int pageCount = getShort(buf, 22) & 0xFFFF;
        if (pageCount > STATS_TRACE_MAX_PAGES) return null;
        if (pageCount > 0 && pageIdx >= pageCount) return null;
        if (pageCount == 0 && (pageIdx != 0 || bodyLen != 0)) return null;
        byte[] data = bodyLen > 0
                ? Arrays.copyOfRange(buf, STATS_TRACE_RESP_HEADER_BYTES, STATS_TRACE_RESP_HEADER_BYTES + bodyLen)
                : new byte[0];
        return new StatsTracePage(getLong(buf, 8), snapshotId, pageIdx, pageCount, data);
    }

    /** GZIP-compresses a UTF-8 string; returns empty array on empty input or error. */
    public static byte[] gzipUtf8(String text) {
        if (text == null || text.isEmpty()) return new byte[0];
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(raw.length, 4096));
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(raw);
        } catch (IOException e) {
            return new byte[0];
        }
        return baos.toByteArray();
    }

    /** GZIP-decompresses a UTF-8 string with a strict output cap; returns "" on corrupt/oversized data. */
    public static String gunzipUtf8(byte[] gzBytes, int maxRawBytes) {
        if (gzBytes == null || gzBytes.length == 0 || maxRawBytes <= 0) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(gzBytes.length * 4, maxRawBytes));
        byte[] tmp = new byte[1024];
        int total = 0;
        try (GZIPInputStream gzi = new GZIPInputStream(new ByteArrayInputStream(gzBytes))) {
            int n;
            while ((n = gzi.read(tmp)) != -1) {
                total += n;
                if (total > maxRawBytes) return "";
                out.write(tmp, 0, n);
            }
        } catch (IOException | RuntimeException e) {
            return "";
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Splits compressed bytes into fixed chunks of at most {@link #STATS_TRACE_CHUNK_MAX_BYTES}. */
    public static byte[][] splitTracePages(byte[] compressed) {
        if (compressed == null || compressed.length == 0) return new byte[0][];
        int count = (compressed.length + STATS_TRACE_CHUNK_MAX_BYTES - 1) / STATS_TRACE_CHUNK_MAX_BYTES;
        if (count > STATS_TRACE_MAX_PAGES) return new byte[0][];
        byte[][] pages = new byte[count][];
        for (int i = 0; i < count; i++) {
            int off = i * STATS_TRACE_CHUNK_MAX_BYTES;
            int n = Math.min(STATS_TRACE_CHUNK_MAX_BYTES, compressed.length - off);
            pages[i] = Arrays.copyOfRange(compressed, off, off + n);
        }
        return pages;
    }

    /** Concatenates ordered trace chunks, or returns null if any page is missing. */
    public static byte[] reassembleTracePages(byte[][] pages) {
        if (pages == null || pages.length == 0) return null;
        int total = 0;
        for (byte[] p : pages) {
            if (p == null) return null;
            total += p.length;
        }
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : pages) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    private static String truncateUtf8(String s, int maxBytes) {
        if (s == null || s.isEmpty() || maxBytes <= 0) return "";
        int bytes = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int n = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + n > maxBytes) break;
            bytes += n;
            i += Character.charCount(cp);
        }
        return s.substring(0, i);
    }

    /**
     * Applies an in-place linear fade-in ramp (0.0 -> 1.0) over stereo 16-bit little-endian PCM
     * frames in {@code buf[offset .. offset + lenBytes)} to eliminate cold-start clicks.
     */
    public static void applyFadeInPcm16(byte[] buf, int offset, int lenBytes) {
        if (buf == null || offset < 0 || lenBytes < 4 || offset + lenBytes > buf.length) return;
        int frames = lenBytes / 4;
        if (frames <= 1) return;
        double denom = frames - 1;
        for (int i = 0; i < frames; i++) {
            double gain = i / denom;
            int base = offset + i * 4;
            scaleSampleLe16(buf, base, gain);
            scaleSampleLe16(buf, base + 2, gain);
        }
    }

    private static void scaleSampleLe16(byte[] buf, int pos, double gain) {
        short s = (short) ((buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8));
        int scaled = (int) Math.round(s * gain);
        if (scaled > Short.MAX_VALUE) scaled = Short.MAX_VALUE;
        else if (scaled < Short.MIN_VALUE) scaled = Short.MIN_VALUE;
        buf[pos] = (byte) (scaled & 0xFF);
        buf[pos + 1] = (byte) ((scaled >>> 8) & 0xFF);
    }

    public static boolean shouldShowHudOnLock(HudMode mode) {
        return mode == HudMode.AUTO || mode == HudMode.ALWAYS;
    }

    public static boolean shouldAutoHideHud(HudMode mode) {
        return mode == HudMode.AUTO;
    }

    /** Integer MediaFormat hint applied before MediaCodec.configure(). */
    public static final class DecoderHint {
        public final String key;
        public final int value;

        public DecoderHint(String key, int value) {
            this.key = key;
            this.value = value;
        }
    }

    /** Heuristic hardware-decoder check for API 26-28 devices lacking {@code isHardwareAccelerated()}. */
    public static boolean isLikelyHardwareDecoder(String codecName) {
        if (codecName == null || codecName.isEmpty()) return false;
        String lower = codecName.toLowerCase(Locale.ROOT);
        return !lower.startsWith("omx.google.")
                && !lower.startsWith("c2.android.")
                && !lower.startsWith("omx.ffmpeg.")
                && !lower.contains(".sw.")
                && !lower.contains(".software.");
    }

    /** Returns vendor-specific low-latency MediaFormat keys gated by decoder component name. */
    public static DecoderHint[] vendorLowLatencyHints(String codecName) {
        if (!isLikelyHardwareDecoder(codecName)) return new DecoderHint[0];
        String lower = codecName.toLowerCase(Locale.ROOT);
        if (lower.startsWith("omx.nvidia.") || lower.startsWith("c2.nvidia.")) {
            return new DecoderHint[] {new DecoderHint("nv-low-latency", 1)};
        }
        if (lower.startsWith("omx.mtk.")) {
            return new DecoderHint[] {new DecoderHint("vdec-lowlatency", 1)};
        }
        if (lower.startsWith("c2.mtk.")) {
            return new DecoderHint[] {
                    new DecoderHint("vendor.mtk.ext.vdec.low-latency", 1),
                    new DecoderHint("vdec-lowlatency", 1)
            };
        }
        if (lower.startsWith("omx.qcom.") || lower.startsWith("c2.qti.")) {
            return new DecoderHint[] {
                    new DecoderHint("vendor.qti-ext-dec-low-latency.enable", 1),
                    new DecoderHint("vendor.qti-ext-dec-picture-order.enable", 1)
            };
        }
        if (lower.startsWith("omx.exynos.") || lower.startsWith("c2.exynos.")) {
            return new DecoderHint[] {new DecoderHint("vendor.rtc-ext-dec-low-latency.enable", 1)};
        }
        if (lower.startsWith("omx.hisi.") || lower.startsWith("c2.hisi.")) {
            return new DecoderHint[] {
                    new DecoderHint("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1),
                    new DecoderHint("vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1)
            };
        }
        if (lower.startsWith("omx.amlogic.") || lower.startsWith("c2.amlogic.")) {
            return new DecoderHint[] {new DecoderHint("vdec-lowlatency", 1)};
        }
        return new DecoderHint[] {new DecoderHint("vendor.low-latency.enable", 1)};
    }

    public static int getShort(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    public static int getInt(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16)
                | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    public static long getLong(byte[] b, int o) {
        long v = 0L;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[o + i] & 0xFFL);
        return v;
    }

    private static void putShort(byte[] b, int o, int v) {
        b[o] = (byte) ((v >>> 8) & 0xFF);
        b[o + 1] = (byte) (v & 0xFF);
    }

    private static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) ((v >>> 24) & 0xFF);
        b[o + 1] = (byte) ((v >>> 16) & 0xFF);
        b[o + 2] = (byte) ((v >>> 8) & 0xFF);
        b[o + 3] = (byte) (v & 0xFF);
    }

    private static void putLong(byte[] b, int o, long v) {
        for (int i = 0; i < 8; i++) b[o + i] = (byte) ((v >>> (56 - 8 * i)) & 0xFF);
    }
}
