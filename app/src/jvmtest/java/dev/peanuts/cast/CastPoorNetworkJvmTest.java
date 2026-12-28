// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import dev.peanuts.tv.TvFramePacer;
import dev.peanuts.tv.TvReceiverPolicy;
import dev.peanuts.tv.TvReceiverPolicy.LatencyPreset;

import java.util.PriorityQueue;
import java.util.Random;

/**
 * Deterministic poor-network simulation test suite exercising sender IDR throttling/alerting,
 * TV stale/duplicate fragment guards, post-disconnect grace, 1 Hz freeze-time quality alerting,
 * and frame-pacer stall immunity without requiring Android devices or real sockets.
 */
public final class CastPoorNetworkJvmTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void eq(Object a, Object b, String msg) {
        if (a == null ? b != null : !a.equals(b)) {
            throw new AssertionError(msg + ": expected=" + b + " got=" + a);
        }
    }

    private static final class SimPkt implements Comparable<SimPkt> {
        final long deliverMs;
        final int seq;
        final int frameId;
        final int fragIdx;
        final int fragCnt;
        final boolean isKey;

        SimPkt(long deliverMs, int seq, int frameId, int fragIdx, int fragCnt, boolean isKey) {
            this.deliverMs = deliverMs;
            this.seq = seq;
            this.frameId = frameId;
            this.fragIdx = fragIdx;
            this.fragCnt = fragCnt;
            this.isKey = isKey;
        }

        @Override public int compareTo(SimPkt o) {
            int c = Long.compare(this.deliverMs, o.deliverMs);
            return c != 0 ? c : Integer.compare(this.seq, o.seq);
        }
    }

    private static final class ReasmSim {
        int curFrameId = -1;
        int lastFedFrameId = -1;
        int curFragCnt;
        int curRecvCnt;
        boolean waitingForIdr;
        int drops;
        int idrReqs;
        int fed;

        void receive(int frameId, int fragIdx, int fragCnt, boolean isKey) {
            if (TvReceiverPolicy.isStaleOrDuplicateFrame(lastFedFrameId, curFrameId, frameId)) {
                return;
            }
            if (frameId != curFrameId) {
                if (curFrameId >= 0 && curRecvCnt < curFragCnt) {
                    drops++;
                    waitingForIdr = true;
                    idrReqs++;
                }
                curFrameId = frameId;
                curFragCnt = fragCnt;
                curRecvCnt = 0;
            }
            curRecvCnt++;
            if (curRecvCnt == curFragCnt) {
                if (!isKey && TvReceiverPolicy.hasFrameGap(lastFedFrameId, curFrameId)) {
                    drops++;
                    waitingForIdr = true;
                }
                if (waitingForIdr && !isKey) {
                    idrReqs++;
                    curFrameId = -1;
                    return;
                }
                waitingForIdr = false;
                lastFedFrameId = curFrameId;
                fed++;
                curFrameId = -1;
            }
        }
    }

    private static void testDelayedDuplicateImmunity() {
        Random rng = new Random(42L);
        PriorityQueue<SimPkt> q = new PriorityQueue<>();
        int seq = 0;
        int totalFrames = 600;
        int fragsPerFrame = 6;
        for (int f = 1; f <= totalFrames; f++) {
            long baseMs = f * 16L;
            for (int i = 0; i < fragsPerFrame; i++) {
                q.add(new SimPkt(baseMs, seq++, f, i, fragsPerFrame, f == 1));
                if (rng.nextDouble() < 0.08) {
                    long lateMs = baseMs + 25L + rng.nextInt(21);
                    q.add(new SimPkt(lateMs, seq++, f, i, fragsPerFrame, f == 1));
                }
            }
        }
        ReasmSim rx = new ReasmSim();
        while (!q.isEmpty()) {
            SimPkt p = q.poll();
            rx.receive(p.frameId, p.fragIdx, p.fragCnt, p.isKey);
        }
        eq(rx.drops, 0, "8% delayed duplicates cause zero drops");
        eq(rx.idrReqs, 0, "8% delayed duplicates cause zero IDR requests");
        eq(rx.fed, totalFrames, "all frames delivered cleanly");
    }

    private static void testHotelWifiStormAndFreezeAlerting() {
        // 1. Sender IDR cooldown + single poor_quality trigger + event-ring rate limit
        CastPolicy.IdrMonitor idr = new CastPolicy.IdrMonitor();
        long start = 1_000L;
        int accepted = 0;
        int triggers = 0;
        int recordedEvents = 0;
        // Hammer PNID every 50 ms from t=6s to t=20s (simulating 2.5% loss storm)
        for (long t = start + 6_000L; t <= start + 20_000L; t += 50L) {
            int res = idr.onTvIdrRequest(t, start);
            if (res > 0) {
                accepted++;
                if (idr.shouldRecordIdrEvent()) recordedEvents++;
            }
            if (res == 2) triggers++;
        }
        check(accepted >= 35 && accepted <= 42, "350ms cooldown caps burst rate: " + accepted);
        eq(triggers, 1, "sender poor_quality fires exactly once");
        check(recordedEvents <= 8, "idr_req event rate-limit protects 32-entry ring: " + recordedEvents);

        // 2. TV QualityMonitor triggers once during 0-fps freeze via 1 Hz watchdog ticks
        TvReceiverPolicy.QualityMonitor tvMon = new TvReceiverPolicy.QualityMonitor();
        int tvTriggers = 0;
        for (int s = 1; s <= 12; s++) {
            String msg = tvMon.recordSecond(start + s * 1_000L, start, 10L, 2L, 0);
            if (msg != null) {
                tvTriggers++;
                check(msg.contains("drops="), "tv trigger includes drops: " + msg);
            }
        }
        eq(tvTriggers, 1, "TV poor_quality triggers exactly once during freeze");

        // 3. TV QualityMonitor also triggers on audio-only underruns >= 3
        tvMon.reset();
        String audOnly = null;
        for (int s = 1; s <= 8; s++) {
            String msg = tvMon.recordSecond(start + s * 1_000L, start, 0L, 0L, s == 6 ? 3 : 0);
            if (msg != null) audOnly = msg;
        }
        check(audOnly != null && audOnly.contains("aud=3"), "audio-only underruns trigger hint: " + audOnly);

        // 4. TV idr_req event rate-limit
        int tvRecorded = 0;
        for (long i = 1; i <= 50; i++) {
            if (TvReceiverPolicy.shouldRecordIdrEvent(i)) tvRecorded++;
        }
        eq(tvRecorded, 8, "TV idr_req events capped (1,2,3,10,20,30,40,50)");

        // 5. TvFramePacer stays step=1 through repeated 65 ms stalls and 150-300 ms IDR freezes
        long period = 16_683_333L;
        long phase = 1_000_000_000L;
        long now = phase + 5_000_000L;
        TvFramePacer pacer = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        Random rng = new Random(99L);
        for (int i = 0; i < 180; i++) {
            if (i > 0 && i % 15 == 0) {
                now += 150_000_000L + rng.nextInt(150) * 1_000_000L;
            } else if (i > 0 && i % 6 == 0) {
                now += 65_000_000L;
            } else {
                now += period;
            }
            pacer.schedule(now, phase, period);
            eq(pacer.stepVsyncs(), 1, "60 fps stays step=1 across storm at i=" + i);
        }
    }

    private static void testPostDisconnectGrace() {
        long dcMs = 10_000L;
        check(TvReceiverPolicy.shouldIgnorePostDisconnectVideo(10_015L, dcMs, true), "late packet at +15ms ignored");
        check(TvReceiverPolicy.shouldIgnorePostDisconnectVideo(10_599L, dcMs, true), "late packet at +599ms ignored");
        check(!TvReceiverPolicy.shouldIgnorePostDisconnectVideo(10_600L, dcMs, true), "packet at +600ms allowed");
        check(!TvReceiverPolicy.shouldIgnorePostDisconnectVideo(10_015L, dcMs, false), "different sender allowed");
        check(!TvReceiverPolicy.shouldIgnorePostDisconnectVideo(10_015L, 0L, true), "after PNHE reset allowed");
    }

    private static void testStartupGraceImmunity() {
        CastPolicy.IdrMonitor idr = new CastPolicy.IdrMonitor();
        TvReceiverPolicy.QualityMonitor tvMon = new TvReceiverPolicy.QualityMonitor();
        long start = 1_000L;
        for (long t = start + 500L; t <= start + 4_500L; t += 400L) {
            check(idr.onTvIdrRequest(t, start) != 2, "no sender alert during 5s grace");
        }
        for (int s = 1; s <= 4; s++) {
            eq(tvMon.recordSecond(start + s * 1_000L, start, 50L, 5L, 10), null, "no TV alert during 5s grace");
        }
    }

    private static void testHealthyJitterWifi() {
        long period = 16_683_333L;
        long phase = 1_000_000_000L;
        long[] jit10 = {0L, 9_000_000L, -8_000_000L, 10_000_000L, -9_000_000L, 4_000_000L};

        TvFramePacer p60 = new TvFramePacer(LatencyPreset.WIFI_SMOOTH.videoCushionMs);
        long t60 = phase + 5_000_000L;
        for (int i = 0; i < 300; i++) {
            long ts = p60.schedule(t60 + i * period + jit10[i % jit10.length], phase, period);
            check(ts != TvFramePacer.DROP, "healthy 60 fps Wi-Fi must not drop");
        }
        eq(p60.stepVsyncs(), 1, "healthy 60 fps stays step=1");
        eq(p60.cadenceSnapshot().onCadencePct, 100.0, "healthy 60 fps 100% on-cadence");

        TvFramePacer p30 = new TvFramePacer(LatencyPreset.WIFI_SMOOTH.videoCushionMs);
        long t30 = phase + 5_000_000L;
        for (int i = 0; i < 120; i++) {
            p30.schedule(t30 + i * 2L * period + jit10[i % jit10.length], phase, period);
        }
        eq(p30.stepVsyncs(), 2, "healthy 30 fps locks step=2");
    }

    private static void testMultiWakeupAudioBurstRecovery() {
        // Simulate 180 ms Wi-Fi stall draining 36 audio packets across 8 wakeups (4-5 pkts each, 2 ms apart).
        int prefill = LatencyPreset.LOW_LATENCY.prefillPkts; // 6 pkts = 30 ms
        int[][] wakeups = {
            {1, 2, 3, 4},
            {5, 6, 7, 8, 9},
            {10, 11, 12, 13},
            {14, 15, 16, 17, 18},
            {19, 20, 21, 22},
            {23, 24, 25, 26, 27},
            {28, 29, 30, 31},
            {32, 33, 34, 35, 36}
        };
        int[] ring = new int[prefill];
        int head = 0;
        int count = 0;
        int trimmed = 0;
        boolean committed = false;
        long tMs = 0L;
        for (int w = 0; w < wakeups.length; w++) {
            tMs += 2L;
            for (int seq : wakeups[w]) {
                if (count < prefill) {
                    ring[(head + count) % prefill] = seq;
                    count++;
                } else {
                    ring[head] = seq;
                    head = (head + 1) % prefill;
                    trimmed++;
                }
            }
            if (TvReceiverPolicy.shouldCommitAudioRecovery(count, prefill, false, tMs)) {
                committed = true;
            }
        }
        check(!committed, "burst did not commit prematurely during 16 ms drain");
        check(TvReceiverPolicy.shouldCommitAudioRecovery(count, prefill, true, tMs + 3L),
                "burst commits on 3 ms quiet timeout");
        eq(trimmed, 30, "trimmed oldest 30 stale packets across 8 wakeups");
        eq(count, prefill, "kept exactly prefillPkts newest packets");
        eq(ring[head], 31, "oldest kept packet is seq 31");
        eq(ring[(head + prefill - 1) % prefill], 36, "newest kept packet is seq 36");

        // Intra-burst reorder [10, 12, 11] heals cleanly via wrap-safe insertion sort.
        int[] batch = {10, 12, 11};
        for (int i = 1; i < batch.length; i++) {
            int val = batch[i];
            int j = i - 1;
            while (j >= 0 && TvReceiverPolicy.compareAudioSeq(batch[j], val) > 0) {
                batch[j + 1] = batch[j];
                j--;
            }
            batch[j + 1] = val;
        }
        eq(batch[0], 10, "sorted[0]");
        eq(batch[1], 11, "sorted[1]");
        eq(batch[2], 12, "sorted[2]");

        // Game switch seq reset: 120000 -> 0 accepted immediately even without epoch reset;
        // quick switch 40 -> 0 accepted when hasLast is cleared by audioSessionEpoch reset.
        check(!TvReceiverPolicy.isStaleAudioSeq(true, 120_000, 0), "long session seq reset accepted");
        check(!TvReceiverPolicy.isStaleAudioSeq(false, 40, 0), "epoch-cleared quick switch accepted");
    }

    private static void testHotspotAdaptationAndRecovery() {
        TvReceiverPolicy.AudioBufferTuner aud = new TvReceiverPolicy.AudioBufferTuner(LatencyPreset.LOW_LATENCY);
        TvFramePacer pacer = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long start = 1_000L;
        // Realtek perf=0 jumps audio buffer 64 -> 96 ms immediately.
        check(aud.onTrackPerformanceMode(0), "hotspot perf=0 lifts audio to 96ms");
        eq(aud.effectiveBufferMs(), 96, "audio at 96ms");
        // Persistent hotspot underruns step audio 96 -> 128 ms and pacer churn widens 10 -> 25 ms.
        int audSteps = 0;
        for (int s = 6; s <= 25; s++) {
            if (aud.recordSecond(start + s * 1_000L, start, 3)) audSteps++;
            pacer.adaptWindow(60, 2, 2); // churn=4 consecutive -> widens
        }
        check(audSteps >= 1, "audio stepped up on hotspot underruns");
        eq(aud.effectiveBufferMs(), 128, "audio reached 128ms");
        eq(pacer.effectiveCushionMs(), 25, "pacer widened to 25ms cap");
        // Once hotspot jitter clears (60 clean seconds at 60 fps), pacer decays back to 10 ms.
        for (int s = 0; s < 60; s++) pacer.adaptWindow(60, 0, 0);
        eq(pacer.effectiveCushionMs(), 10, "pacer decayed back to 10ms");
    }

    public static void main(String[] args) {
        testDelayedDuplicateImmunity();
        testHotelWifiStormAndFreezeAlerting();
        testPostDisconnectGrace();
        testStartupGraceImmunity();
        testHealthyJitterWifi();
        testMultiWakeupAudioBurstRecovery();
        testHotspotAdaptationAndRecovery();
        System.out.println("ok");
    }
}
