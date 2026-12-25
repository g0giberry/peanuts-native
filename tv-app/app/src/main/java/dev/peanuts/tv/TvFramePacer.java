// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

/**
 * Pure Java VSYNC-aligned video frame pacer with automatic source-cadence stepping
 * (e.g. 2 vsyncs for 30 fps games on a 60 Hz TV), a configurable millisecond jitter cushion,
 * and gentle EMA drift tracking for the Peanuts TV receiver.
 */
public final class TvFramePacer {
    public static final long DROP = -1L;
    public static final long DEFAULT_VSYNC_PERIOD_NS = 16_666_667L;

    private static final long MIN_VALID_PERIOD_NS = 4_000_000L;
    private static final long MAX_VALID_PERIOD_NS = 50_000_000L;
    private static final long PIPELINE_OVERHEAD_NS = 1_800_000L;
    private static final long REANCHOR_GAP_NS = 250_000_000L;
    private static final int EMA_COOLDOWN_FRAMES = 30;
    private static final int MAX_STEP_VSYNCS = 4;
    private static final int CADENCE_WINDOW_FRAMES = 12;
    private static final int STEP_DOWN_FAST_FRAMES = 6;
    private static final int FAST_DOWN_STALL_COOLDOWN_FRAMES = 8;

    private long cushionNs;
    private boolean anchored;
    private long lastScheduledVsyncNs;
    private long lastNowNs;
    private long cadenceWinStartNs;
    private int cadenceWinFrames;
    private int stepVsyncs = 1;
    private int fastDownCount;
    private int fastDownSuppress;
    private long emaMarginNs;
    private int emaCooldown;
    private long lastLeadNs;
    private int winSlips;
    private int winDrops;

    public TvFramePacer(int cushionMs) {
        this.cushionNs = clampCushionNs(cushionMs);
    }

    private static long clampCushionNs(int ms) {
        int clamped = ms < 4 ? 4 : (ms > 40 ? 40 : ms);
        return clamped * 1_000_000L;
    }

    /** Updates the jitter cushion (clamped to 4..40 ms); resets pacing if changed. */
    public synchronized void setCushionMs(int cushionMs) {
        long clamped = clampCushionNs(cushionMs);
        if (clamped != this.cushionNs) {
            this.cushionNs = clamped;
            reset();
        }
    }

    /** Clears pacing anchor, cadence lock, and margin history for a new stream/decoder epoch. */
    public synchronized void reset() {
        anchored = false;
        lastScheduledVsyncNs = 0L;
        lastNowNs = 0L;
        cadenceWinStartNs = 0L;
        cadenceWinFrames = 0;
        stepVsyncs = 1;
        fastDownCount = 0;
        fastDownSuppress = 0;
        emaMarginNs = 0L;
        emaCooldown = 0;
        lastLeadNs = 0L;
    }

    /**
     * Computes the desired presentation timestamp for a decoded frame ready at {@code nowNs},
     * or returns {@link #DROP} to shed excess backlog or fast-source drift.
     */
    public synchronized long schedule(long nowNs, long vsyncPhaseNs, long vsyncPeriodNs) {
        long periodNs = (vsyncPeriodNs >= MIN_VALID_PERIOD_NS && vsyncPeriodNs <= MAX_VALID_PERIOD_NS)
                ? vsyncPeriodNs
                : DEFAULT_VSYNC_PERIOD_NS;

        if (!anchored || (nowNs - lastNowNs) > REANCHOR_GAP_NS) {
            long minPipelineNs = periodNs + PIPELINE_OVERHEAD_NS;
            long targetMarginNs = minPipelineNs + cushionNs;
            long minAnchorMarginNs = minPipelineNs + (cushionNs / 2L);
            long target = snapToVsync(nowNs + targetMarginNs, vsyncPhaseNs, periodNs);
            while (target - nowNs < minAnchorMarginNs) {
                target += periodNs;
            }
            boolean freshAnchor = !anchored;
            anchored = true;
            lastScheduledVsyncNs = target;
            lastNowNs = nowNs;
            cadenceWinStartNs = nowNs;
            cadenceWinFrames = 0;
            fastDownCount = 0;
            if (freshAnchor) {
                stepVsyncs = 1;
                fastDownSuppress = 0;
            } else {
                fastDownSuppress = stepVsyncs > 1 ? FAST_DOWN_STALL_COOLDOWN_FRAMES : 0;
            }
            emaMarginNs = target - nowNs;
            emaCooldown = 0;
            lastLeadNs = target - nowNs;
            return target - (periodNs / 4L);
        }

        long dtNs = nowNs - lastNowNs;
        updateSourceCadence(nowNs, dtNs, periodNs);

        long stepNs = stepVsyncs * periodNs;
        long minPipelineNs = periodNs + PIPELINE_OVERHEAD_NS;
        long targetMarginNs = minPipelineNs + cushionNs;
        long lowEmaNs = minPipelineNs + (cushionNs / 3L);
        long highEmaNs = Math.max(targetMarginNs + stepNs, lowEmaNs + (periodNs * 3L) / 2L);
        long maxMarginNs = highEmaNs + (periodNs / 2L);
        long minAnchorMarginNs = minPipelineNs + (cushionNs / 2L);

        long cand = snapToVsync(lastScheduledVsyncNs + stepNs, vsyncPhaseNs, periodNs);
        if (cand < lastScheduledVsyncNs + (stepNs / 2L)) {
            cand += periodNs;
        }
        long margin = cand - nowNs;

        if (margin < minPipelineNs) {
            // Case A: Late arrival. Re-anchor cleanly on large stalls (> 1.5 step intervals).
            if ((nowNs + minPipelineNs - cand) > (stepNs * 3L) / 2L) {
                cand = snapToVsync(nowNs + targetMarginNs, vsyncPhaseNs, periodNs);
                while (cand - nowNs < minAnchorMarginNs) {
                    cand += periodNs;
                }
            } else {
                while (cand - nowNs < minPipelineNs) {
                    cand += periodNs;
                }
            }
            winSlips++;
            emaMarginNs = cand - nowNs;
            emaCooldown = EMA_COOLDOWN_FRAMES;
        } else if (margin > maxMarginNs) {
            // Case B: Backlog cap exceeded.
            winDrops++;
            emaCooldown = EMA_COOLDOWN_FRAMES;
            lastNowNs = nowNs;
            lastLeadNs = margin;
            return DROP;
        } else {
            // Case C: Normal range with wide-hysteresis EMA drift tracking.
            emaMarginNs = emaMarginNs + ((margin - emaMarginNs) >> 4);
            if (emaCooldown > 0) {
                emaCooldown--;
            } else if (emaMarginNs < lowEmaNs) {
                cand += periodNs;
                winSlips++;
                emaMarginNs += periodNs;
                emaCooldown = EMA_COOLDOWN_FRAMES;
            } else if (emaMarginNs > highEmaNs) {
                winDrops++;
                emaMarginNs -= periodNs;
                emaCooldown = EMA_COOLDOWN_FRAMES;
                lastNowNs = nowNs;
                lastLeadNs = margin;
                return DROP;
            }
        }

        lastScheduledVsyncNs = cand;
        lastNowNs = nowNs;
        lastLeadNs = cand - nowNs;
        return cand - (periodNs / 4L);
    }

    private void updateSourceCadence(long nowNs, long dtNs, long periodNs) {
        if (stepVsyncs > 1) {
            if (dtNs > stepVsyncs * periodNs * 2L) {
                fastDownSuppress = FAST_DOWN_STALL_COOLDOWN_FRAMES;
                fastDownCount = 0;
                cadenceWinStartNs = nowNs;
                cadenceWinFrames = 0;
                return;
            }
            if (fastDownSuppress > 0) {
                fastDownSuppress--;
                fastDownCount = 0;
                cadenceWinStartNs = nowNs;
                cadenceWinFrames = 0;
                return;
            }
        }
        // Fast drop-down on sudden 30 -> 60 fps transitions so frames are not dropped.
        if (stepVsyncs > 1 && dtNs > 0L && dtNs < (periodNs * 135L) / 100L) {
            fastDownCount++;
            if (fastDownCount >= STEP_DOWN_FAST_FRAMES) {
                stepVsyncs = 1;
                cadenceWinStartNs = nowNs;
                cadenceWinFrames = 0;
                fastDownCount = 0;
                emaCooldown = EMA_COOLDOWN_FRAMES;
                return;
            }
        } else {
            fastDownCount = 0;
        }

        // Windowed mean interval is immune to symmetric ±15 ms Wi-Fi arrival jitter.
        cadenceWinFrames++;
        if (cadenceWinFrames < CADENCE_WINDOW_FRAMES) return;
        long spanNs = nowNs - cadenceWinStartNs;
        cadenceWinStartNs = nowNs;
        cadenceWinFrames = 0;
        if (spanNs <= 0L) return;

        double avgIntervalNs = spanNs / (double) CADENCE_WINDOW_FRAMES;
        double ratio = avgIntervalNs / periodNs;
        int detected;
        if (ratio < 1.65) {
            detected = 1;
        } else if (ratio < 2.65) {
            detected = 2;
        } else if (ratio < 3.65) {
            detected = 3;
        } else {
            detected = MAX_STEP_VSYNCS;
        }
        if (detected != stepVsyncs) {
            stepVsyncs = detected;
            emaCooldown = EMA_COOLDOWN_FRAMES;
        }
    }

    /** Snaps {@code targetNs} to the nearest VSYNC tick aligned with {@code vsyncPhaseNs}. */
    public static long snapToVsync(long targetNs, long vsyncPhaseNs, long periodNs) {
        if (vsyncPhaseNs <= 0L || periodNs <= 0L) return targetNs;
        long diff = targetNs - vsyncPhaseNs;
        long k = Math.floorDiv(diff + periodNs / 2L, periodNs);
        return vsyncPhaseNs + k * periodNs;
    }

    public synchronized int stepVsyncs() {
        return stepVsyncs;
    }

    public synchronized int drainSlips() {
        int v = winSlips;
        winSlips = 0;
        return v;
    }

    public synchronized int drainDrops() {
        int v = winDrops;
        winDrops = 0;
        return v;
    }

    public synchronized long lastLeadNs() {
        return lastLeadNs;
    }
}
