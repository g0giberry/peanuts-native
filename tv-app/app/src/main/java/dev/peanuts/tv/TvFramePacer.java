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
    private static final int STEP_UP_CONSECUTIVE_WINDOWS = 2;
    private static final double STEP_UP_RATIO_THRESHOLD = 1.75;
    private static final int STEP_DOWN_FAST_FRAMES = 6;
    private static final int FAST_DOWN_STALL_COOLDOWN_FRAMES = 8;
    private static final int INTERVAL_RING_SIZE = 300;

    public static final class CadenceSnapshot {
        public final int samples;
        public final double onCadencePct;
        public final double p50Ms;
        public final double p95Ms;
        public final double p99Ms;
        public final double maxMs;
        public final int stepChanges;
        public final int reanchors;

        public CadenceSnapshot(int samples, double onCadencePct, double p50Ms, double p95Ms,
                               double p99Ms, double maxMs, int stepChanges, int reanchors) {
            this.samples = samples;
            this.onCadencePct = onCadencePct;
            this.p50Ms = p50Ms;
            this.p95Ms = p95Ms;
            this.p99Ms = p99Ms;
            this.maxMs = maxMs;
            this.stepChanges = stepChanges;
            this.reanchors = reanchors;
        }
    }

    private int baseCushionMs;
    private int maxCushionMs;
    private int effectiveCushionMs;
    private long cushionNs;
    private int adaptPrevChurn;
    private int adaptCleanSecs;
    private int adaptCooldownSecs;
    private boolean anchored;
    private long lastScheduledVsyncNs;
    private long lastNowNs;
    private long cadenceWinStartNs;
    private int cadenceWinFrames;
    private int cadenceFastFrames;
    private int stepVsyncs = 1;
    private int stepUpStreak;
    private int fastDownCount;
    private int fastDownSuppress;
    private long emaMarginNs;
    private int emaCooldown;
    private long lastLeadNs;
    private int winSlips;
    private int winDrops;

    private final long[] ivRingNs = new long[INTERVAL_RING_SIZE];
    private int ivRingPos;
    private int ivRingCount;
    private long lastPresentedTsNs;
    private long cadenceOnCount;
    private long cadenceTotalCount;
    private int stepChanges;
    private int reanchors;

    public TvFramePacer(int cushionMs) {
        this.baseCushionMs = clampCushionMs(cushionMs);
        this.maxCushionMs = computeMaxCushionMs(this.baseCushionMs);
        this.effectiveCushionMs = this.baseCushionMs;
        this.cushionNs = this.effectiveCushionMs * 1_000_000L;
    }

    private static int clampCushionMs(int ms) {
        return ms < 4 ? 4 : (ms > 40 ? 40 : ms);
    }

    private static int computeMaxCushionMs(int baseMs) {
        return baseMs <= 10 ? 25 : 30;
    }

    /** Updates the base jitter cushion (clamped to 4..40 ms); resets pacing if changed or adapted. */
    public synchronized void setCushionMs(int cushionMs) {
        int newBase = clampCushionMs(cushionMs);
        int newMax = computeMaxCushionMs(newBase);
        if (newBase != baseCushionMs || newMax != maxCushionMs || newBase != effectiveCushionMs) {
            baseCushionMs = newBase;
            maxCushionMs = newMax;
            effectiveCushionMs = newBase;
            cushionNs = newBase * 1_000_000L;
            reset();
        }
    }

    /** Clears pacing anchor, cadence lock, adaptation, and margin history for a new stream/decoder epoch. */
    public synchronized void reset() {
        anchored = false;
        lastScheduledVsyncNs = 0L;
        lastNowNs = 0L;
        cadenceWinStartNs = 0L;
        cadenceWinFrames = 0;
        cadenceFastFrames = 0;
        stepVsyncs = 1;
        stepUpStreak = 0;
        fastDownCount = 0;
        fastDownSuppress = 0;
        emaMarginNs = 0L;
        emaCooldown = 0;
        lastLeadNs = 0L;
        resetCadenceAndAdaptation();
    }

    /** Clears cadence statistics and adaptive cushion without un-anchoring a live stream. */
    public synchronized void resetCadenceAndAdaptation() {
        effectiveCushionMs = baseCushionMs;
        cushionNs = baseCushionMs * 1_000_000L;
        adaptPrevChurn = 0;
        adaptCleanSecs = 0;
        adaptCooldownSecs = 0;
        winSlips = 0;
        winDrops = 0;
        ivRingPos = 0;
        ivRingCount = 0;
        lastPresentedTsNs = 0L;
        cadenceOnCount = 0L;
        cadenceTotalCount = 0L;
        stepChanges = 0;
        reanchors = 0;
        stepUpStreak = 0;
    }

    /**
     * Adjusts the jitter cushion in 5 ms steps from one 1-second stats window.
     * Widens on sustained {@code slips + sup} churn; decays only on clean seconds with presented frames.
     * Returns the cushion delta in ms ({@code +5}, {@code -5}, or {@code 0}).
     */
    public synchronized int adaptWindow(int presented, int slips, int sup) {
        int churn = Math.max(0, slips) + Math.max(0, sup);
        boolean triggerUp = churn >= 6 || (churn >= 3 && adaptPrevChurn >= 3);
        adaptPrevChurn = churn;
        if (triggerUp) {
            adaptCleanSecs = 0;
            if (adaptCooldownSecs == 0 && effectiveCushionMs < maxCushionMs) {
                int prev = effectiveCushionMs;
                effectiveCushionMs = Math.min(maxCushionMs, effectiveCushionMs + 5);
                cushionNs = effectiveCushionMs * 1_000_000L;
                adaptCooldownSecs = 3;
                return effectiveCushionMs - prev;
            }
            if (adaptCooldownSecs > 0) adaptCooldownSecs--;
            return 0;
        }
        if (adaptCooldownSecs > 0) adaptCooldownSecs--;
        if (churn == 0) {
            if (presented > 0) {
                adaptCleanSecs++;
                if (adaptCleanSecs >= 20 && effectiveCushionMs > baseCushionMs) {
                    int prev = effectiveCushionMs;
                    effectiveCushionMs = Math.max(baseCushionMs, effectiveCushionMs - 5);
                    cushionNs = effectiveCushionMs * 1_000_000L;
                    adaptCleanSecs = 0;
                    return effectiveCushionMs - prev;
                }
            }
        } else {
            adaptCleanSecs = 0;
        }
        return 0;
    }

    /**
     * Startup-grace-aware overload matching {@link TvReceiverPolicy#QUALITY_GRACE_MS} so initial
     * cadence locking does not widen the jitter cushion prematurely.
     */
    public synchronized int adaptWindow(int presented, int slips, int sup, long nowMs, long sessionStartMs) {
        if (sessionStartMs > 0L && nowMs >= sessionStartMs
                && (nowMs - sessionStartMs) < TvReceiverPolicy.QUALITY_GRACE_MS) {
            return 0;
        }
        return adaptWindow(presented, slips, sup);
    }

    public synchronized int effectiveCushionMs() {
        return effectiveCushionMs;
    }

    public synchronized int baseCushionMs() {
        return baseCushionMs;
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
            cadenceFastFrames = 0;
            stepUpStreak = 0;
            fastDownCount = 0;
            if (freshAnchor) {
                stepVsyncs = 1;
                fastDownSuppress = 0;
            } else {
                fastDownSuppress = stepVsyncs > 1 ? FAST_DOWN_STALL_COOLDOWN_FRAMES : 0;
                reanchors++;
            }
            lastPresentedTsNs = 0L;
            emaMarginNs = target - nowNs;
            emaCooldown = 0;
            lastLeadNs = target - nowNs;
            long renderTsNs = target - (periodNs / 4L);
            lastPresentedTsNs = renderTsNs;
            return renderTsNs;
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
        long renderTsNs = cand - (periodNs / 4L);
        if (lastPresentedTsNs > 0L) {
            long ivNs = renderTsNs - lastPresentedTsNs;
            if (ivNs > 0L) {
                ivRingNs[ivRingPos] = ivNs;
                ivRingPos = (ivRingPos + 1) % INTERVAL_RING_SIZE;
                if (ivRingCount < INTERVAL_RING_SIZE) ivRingCount++;
                cadenceTotalCount++;
                long expectedNs = stepVsyncs * periodNs;
                if (Math.abs(ivNs - expectedNs) <= (periodNs / 4L)) {
                    cadenceOnCount++;
                }
            }
        }
        lastPresentedTsNs = renderTsNs;
        return renderTsNs;
    }

    private void updateSourceCadence(long nowNs, long dtNs, long periodNs) {
        if (stepVsyncs == 1 && dtNs > (periodNs * 9L) / 2L) {
            // Wi-Fi or IDR stall gap (>75 ms at 60 Hz): reset window so stalls never fake 30 fps.
            cadenceWinStartNs = nowNs;
            cadenceWinFrames = 0;
            cadenceFastFrames = 0;
            stepUpStreak = 0;
            return;
        }
        if (stepVsyncs > 1) {
            if (dtNs > stepVsyncs * periodNs * 2L) {
                fastDownSuppress = FAST_DOWN_STALL_COOLDOWN_FRAMES;
                fastDownCount = 0;
                stepUpStreak = 0;
                cadenceWinStartNs = nowNs;
                cadenceWinFrames = 0;
                cadenceFastFrames = 0;
                return;
            }
            if (fastDownSuppress > 0) {
                fastDownSuppress--;
                fastDownCount = 0;
                stepUpStreak = 0;
                cadenceWinStartNs = nowNs;
                cadenceWinFrames = 0;
                cadenceFastFrames = 0;
                return;
            }
        }
        // Fast drop-down on sudden 30 -> 60 fps transitions so frames are not dropped.
        if (stepVsyncs > 1 && dtNs > 0L && dtNs < (periodNs * 135L) / 100L) {
            fastDownCount++;
            if (fastDownCount >= STEP_DOWN_FAST_FRAMES) {
                stepVsyncs = 1;
                stepUpStreak = 0;
                stepChanges++;
                cadenceWinStartNs = nowNs;
                cadenceWinFrames = 0;
                cadenceFastFrames = 0;
                fastDownCount = 0;
                emaCooldown = EMA_COOLDOWN_FRAMES;
                return;
            }
        } else {
            fastDownCount = 0;
        }

        // Windowed mean interval is immune to symmetric ±15 ms Wi-Fi arrival jitter.
        if (dtNs > 0L && dtNs <= (periodNs * 14L) / 10L) {
            cadenceFastFrames++;
        }
        cadenceWinFrames++;
        if (cadenceWinFrames < CADENCE_WINDOW_FRAMES) return;
        long spanNs = nowNs - cadenceWinStartNs;
        int fastInWin = cadenceFastFrames;
        cadenceWinStartNs = nowNs;
        cadenceWinFrames = 0;
        cadenceFastFrames = 0;
        if (spanNs <= 0L) return;

        double avgIntervalNs = spanNs / (double) CADENCE_WINDOW_FRAMES;
        double ratio = avgIntervalNs / periodNs;
        int detected;
        if (ratio < STEP_UP_RATIO_THRESHOLD) {
            detected = 1;
        } else if (ratio < 2.65) {
            detected = 2;
        } else if (ratio < 3.65) {
            detected = 3;
        } else {
            detected = MAX_STEP_VSYNCS;
        }
        if (detected > 1 && fastInWin >= (CADENCE_WINDOW_FRAMES / 2)) {
            detected = 1;
        }
        if (detected > stepVsyncs) {
            stepUpStreak++;
            if (stepUpStreak >= STEP_UP_CONSECUTIVE_WINDOWS) {
                stepVsyncs = detected;
                stepUpStreak = 0;
                stepChanges++;
                emaCooldown = EMA_COOLDOWN_FRAMES;
            }
        } else if (detected < stepVsyncs) {
            stepUpStreak = 0;
            stepVsyncs = detected;
            stepChanges++;
            emaCooldown = EMA_COOLDOWN_FRAMES;
        } else {
            stepUpStreak = 0;
        }
    }

    /** Returns a snapshot of recent frame-to-frame scheduled intervals and cadence lock rate. */
    public synchronized CadenceSnapshot cadenceSnapshot() {
        int n = ivRingCount;
        double pct = cadenceTotalCount > 0L ? (cadenceOnCount * 100.0) / cadenceTotalCount : 0.0;
        if (n == 0) {
            return new CadenceSnapshot(0, pct, 0.0, 0.0, 0.0, 0.0, stepChanges, reanchors);
        }
        long[] copy = new long[n];
        if (n < INTERVAL_RING_SIZE) {
            System.arraycopy(ivRingNs, 0, copy, 0, n);
        } else {
            System.arraycopy(ivRingNs, ivRingPos, copy, 0, INTERVAL_RING_SIZE - ivRingPos);
            if (ivRingPos > 0) {
                System.arraycopy(ivRingNs, 0, copy, INTERVAL_RING_SIZE - ivRingPos, ivRingPos);
            }
        }
        java.util.Arrays.sort(copy);
        return new CadenceSnapshot(
                n,
                pct,
                percentileMs(copy, 0.50),
                percentileMs(copy, 0.95),
                percentileMs(copy, 0.99),
                copy[n - 1] / 1e6,
                stepChanges,
                reanchors);
    }

    private static double percentileMs(long[] sorted, double p) {
        int n = sorted.length;
        int idx = (int) Math.ceil(n * p) - 1;
        if (idx < 0) idx = 0;
        else if (idx >= n) idx = n - 1;
        return sorted[idx] / 1e6;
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
