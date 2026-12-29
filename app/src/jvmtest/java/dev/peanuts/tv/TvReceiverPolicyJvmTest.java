// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import dev.peanuts.tv.TvReceiverPolicy.DisplayPref;
import dev.peanuts.tv.TvReceiverPolicy.HudMode;
import dev.peanuts.tv.TvReceiverPolicy.LatencyPreset;
import dev.peanuts.tv.TvReceiverPolicy.StreamState;

public final class TvReceiverPolicyJvmTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void eq(Object a, Object b, String msg) {
        if (a == null ? b != null : !a.equals(b)) {
            throw new AssertionError(msg + ": expected=" + b + " got=" + a);
        }
    }

    private static short readLe16(byte[] buf, int pos) {
        return (short) ((buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8));
    }

    private static void writeLe16(byte[] buf, int pos, short val) {
        buf[pos] = (byte) (val & 0xFF);
        buf[pos + 1] = (byte) ((val >>> 8) & 0xFF);
    }

    public static void main(String[] args) {
        // evaluateWatchdog
        eq(TvReceiverPolicy.evaluateWatchdog(StreamState.IDLE, 10_000L, 0L),
                StreamState.IDLE, "idle stays idle");
        eq(TvReceiverPolicy.evaluateWatchdog(StreamState.PREPARING, 20_000L, 0L),
                StreamState.PREPARING, "preparing ignores video watchdog");
        eq(TvReceiverPolicy.evaluatePreparingTimeout(4_999L, 0L),
                StreamState.PREPARING, "preparing zero timestamp waits");
        eq(TvReceiverPolicy.evaluatePreparingTimeout(5_999L, 1_000L),
                StreamState.PREPARING, "preparing before 5s stays preparing");
        eq(TvReceiverPolicy.evaluatePreparingTimeout(6_000L, 1_000L),
                StreamState.IDLE, "preparing times out at 5s");
        eq(TvReceiverPolicy.evaluateWatchdog(StreamState.STREAMING, 1500L, 0L),
                StreamState.STREAMING, "streaming under 2s");
        eq(TvReceiverPolicy.evaluateWatchdog(StreamState.STREAMING, 2000L, 0L),
                StreamState.PAUSED_WAIT, "paused at 2s");
        eq(TvReceiverPolicy.evaluateWatchdog(StreamState.PAUSED_WAIT, 11_999L, 0L),
                StreamState.PAUSED_WAIT, "still paused before 12s");
        eq(TvReceiverPolicy.evaluateWatchdog(StreamState.PAUSED_WAIT, 12_000L, 0L),
                StreamState.IDLE, "idle at 12s");
        eq(TvReceiverPolicy.evaluateWatchdog(StreamState.PAUSED_WAIT, 12_500L, 12_400L),
                StreamState.STREAMING, "resumed packet returns to streaming");

        // Double-press Back confirmation
        check(!TvReceiverPolicy.isDoubleBackConfirm(1000L, 0L), "first back is not confirm");
        check(TvReceiverPolicy.isDoubleBackConfirm(2500L, 1000L), "second back within 2s confirms");
        check(TvReceiverPolicy.isDoubleBackConfirm(3000L, 1000L), "second back at 2s confirms");
        check(!TvReceiverPolicy.isDoubleBackConfirm(3001L, 1000L), "second back past 2s expires");

        // Display mode formatting
        eq(TvReceiverPolicy.formatDisplayMode(3840, 2160, 59.94f),
                "3840x2160 @ 59.94 Hz", "4k5994 mode");
        eq(TvReceiverPolicy.formatDisplayMode(1920, 1080, 60.0f),
                "1920x1080 @ 60.00 Hz", "1080p60 mode");
        eq(TvReceiverPolicy.formatDisplayPrefLabel(DisplayPref.NATIVE, 3840, 2160, 59.94f),
                "TV Native (3840x2160 @ 59.94 Hz)", "native label includes mode");
        eq(TvReceiverPolicy.formatDisplayPrefLabel(DisplayPref.MODE_1080P60, 1920, 1080, 60.0f),
                "1080p 60 Hz", "fixed mode label");

        // Control packet encode/decode
        byte[] idr = TvReceiverPolicy.encodeControlPacket(TvReceiverPolicy.MAGIC_IDR);
        byte[] dc = TvReceiverPolicy.encodeControlPacket(TvReceiverPolicy.MAGIC_DISCONNECT);
        eq(idr.length, 4, "idr length");
        eq(dc.length, 4, "dc length");
        check(TvReceiverPolicy.isControlMagic(idr, 4, TvReceiverPolicy.MAGIC_IDR), "idr magic matches");
        check(TvReceiverPolicy.isControlMagic(dc, 4, TvReceiverPolicy.MAGIC_DISCONNECT), "dc magic matches");
        check(!TvReceiverPolicy.isControlMagic(dc, 4, TvReceiverPolicy.MAGIC_IDR), "dc does not match idr");
        check(!TvReceiverPolicy.isControlMagic(dc, 3, TvReceiverPolicy.MAGIC_DISCONNECT), "short packet rejected");
        check(!TvReceiverPolicy.isControlMagic(null, 4, TvReceiverPolicy.MAGIC_DISCONNECT), "null packet rejected");

        // Enum round-trips and cycling
        eq(HudMode.fromKey(null), HudMode.AUTO, "hud default");
        eq(HudMode.fromKey("always"), HudMode.ALWAYS, "hud always");
        eq(HudMode.fromKey("off"), HudMode.OFF, "hud off");
        eq(HudMode.AUTO.next(), HudMode.ALWAYS, "hud cycle 1");
        eq(HudMode.ALWAYS.next(), HudMode.OFF, "hud cycle 2");
        eq(HudMode.OFF.next(), HudMode.AUTO, "hud wrap");
        check(TvReceiverPolicy.shouldShowHudOnLock(HudMode.AUTO), "auto shows on lock");
        check(TvReceiverPolicy.shouldShowHudOnLock(HudMode.ALWAYS), "always shows on lock");
        check(!TvReceiverPolicy.shouldShowHudOnLock(HudMode.OFF), "off hides on lock");
        check(TvReceiverPolicy.shouldAutoHideHud(HudMode.AUTO), "auto hides");
        check(!TvReceiverPolicy.shouldAutoHideHud(HudMode.ALWAYS), "always does not hide");

        eq(LatencyPreset.fromKey(null), LatencyPreset.LOW_LATENCY, "preset default");
        eq(LatencyPreset.fromKey("smooth"), LatencyPreset.WIFI_SMOOTH, "preset smooth");
        eq(LatencyPreset.LOW_LATENCY.next(), LatencyPreset.WIFI_SMOOTH, "preset cycle");
        eq(LatencyPreset.WIFI_SMOOTH.next(), LatencyPreset.LOW_LATENCY, "preset wrap");
        eq(LatencyPreset.LOW_LATENCY.videoCushionMs, 10, "low latency cushion ms");
        eq(LatencyPreset.WIFI_SMOOTH.videoCushionMs, 20, "wifi smooth cushion ms");

        // TvFramePacer tests
        testFramePacer();

        eq(DisplayPref.fromKey(null), DisplayPref.NATIVE, "display default");
        eq(DisplayPref.fromKey("1080p60"), DisplayPref.MODE_1080P60, "display 1080p60");
        eq(DisplayPref.NATIVE.next(), DisplayPref.MODE_1080P60, "display cycle");
        eq(DisplayPref.MODE_1080P60.next(), DisplayPref.NATIVE, "display wrap");

        // PCM16 fade-in ramp (5 stereo frames = 20 bytes)
        byte[] pcm = new byte[20];
        for (int i = 0; i < 5; i++) {
            writeLe16(pcm, i * 4, (short) 1000);
            writeLe16(pcm, i * 4 + 2, (short) -1000);
        }
        TvReceiverPolicy.applyFadeInPcm16(pcm, 0, pcm.length);
        eq(readLe16(pcm, 0), (short) 0, "first left sample faded to 0");
        eq(readLe16(pcm, 2), (short) 0, "first right sample faded to 0");
        eq(readLe16(pcm, 8), (short) 500, "middle left sample faded to half");
        eq(readLe16(pcm, 10), (short) -500, "middle right sample faded to -half");
        eq(readLe16(pcm, 16), (short) 1000, "last left sample at full");
        eq(readLe16(pcm, 18), (short) -1000, "last right sample at full");

        // Safe no-ops for edge lengths
        TvReceiverPolicy.applyFadeInPcm16(null, 0, 8);
        TvReceiverPolicy.applyFadeInPcm16(new byte[2], 0, 2);
        TvReceiverPolicy.applyFadeInPcm16(new byte[4], 0, 8);

        // PNRF refresh packet encode/decode round-trip and malformed inputs
        byte[] rf = TvReceiverPolicy.encodeRefreshPacket(16_683_333L);
        eq(rf.length, TvReceiverPolicy.REFRESH_PACKET_BYTES, "pnrf length");
        check(TvReceiverPolicy.isControlMagic(rf, rf.length, TvReceiverPolicy.MAGIC_REFRESH), "pnrf magic");
        eq(TvReceiverPolicy.decodeRefreshPacket(rf, rf.length), 16_683_333L, "pnrf round-trip");
        eq(TvReceiverPolicy.decodeRefreshPacket(rf, 11), 0L, "pnrf short rejected");
        eq(TvReceiverPolicy.decodeRefreshPacket(null, 12), 0L, "pnrf null rejected");
        eq(TvReceiverPolicy.decodeRefreshPacket(TvReceiverPolicy.encodeRefreshPacket(0L), 12), 0L, "pnrf zero rejected");
        eq(TvReceiverPolicy.decodeRefreshPacket(dc, 4), 0L, "pnrf wrong magic rejected");

        // hasFrameGap checks
        check(!TvReceiverPolicy.hasFrameGap(-1, 10), "initial frame has no gap");
        check(!TvReceiverPolicy.hasFrameGap(10, 11), "sequential frame has no gap");
        check(TvReceiverPolicy.hasFrameGap(10, 12), "skipped frame detected as gap");
        check(TvReceiverPolicy.hasFrameGap(10, 15), "multi-frame jump detected as gap");

        // Wi-Fi RF formatting & poor-quality hints
        eq(TvReceiverPolicy.formatWifiSummary(2437, 72, -71, 4), "wifi(2.4GHz/72M/-71dBm/n)", "tv 2.4GHz n");
        eq(TvReceiverPolicy.formatWifiSummary(5180, 433, -60, 5), "wifi(5GHz/433M/-60dBm/ac)", "tv 5GHz ac");
        eq(TvReceiverPolicy.formatWifiSummary(-1, -1, -127, 0), "wifi", "tv unknown wifi");
        check(TvReceiverPolicy.poorQualityHint(LatencyPreset.LOW_LATENCY).contains("Wi-Fi Smooth"), "low hint mentions Wi-Fi Smooth");
        check(TvReceiverPolicy.poorQualityHint(LatencyPreset.WIFI_SMOOTH).contains("Low (720p)"), "smooth hint mentions Low (720p)");
        check(TvReceiverPolicy.poorQualityHint(LatencyPreset.LOW_LATENCY).startsWith("Unstable stream:"), "low hint uses neutral Unstable stream prefix");
        check(!TvReceiverPolicy.poorQualityHint(LatencyPreset.WIFI_SMOOTH).contains("Spotty Wi-Fi"), "smooth hint does not blame Wi-Fi");

        // Bounded PNAU seq staleness, wrap-safe comparison, burst planning, recovery commit, trim rate-limit
        check(!TvReceiverPolicy.isStaleAudioSeq(false, 100, 100), "first packet never stale");
        check(TvReceiverPolicy.isStaleAudioSeq(true, 100, 100), "duplicate seq is stale");
        check(TvReceiverPolicy.isStaleAudioSeq(true, 100, 99), "seq -1 is stale");
        check(TvReceiverPolicy.isStaleAudioSeq(true, 100, 37), "seq -63 is stale");
        check(!TvReceiverPolicy.isStaleAudioSeq(true, 100, 36), "seq -64 treated as restart");
        check(!TvReceiverPolicy.isStaleAudioSeq(true, 120_000, 0), "game switch 120k->0 accepted");
        check(!TvReceiverPolicy.isStaleAudioSeq(true, Integer.MAX_VALUE, Integer.MIN_VALUE), "32-bit wrap accepted");
        check(TvReceiverPolicy.isStaleAudioSeq(true, Integer.MIN_VALUE, Integer.MAX_VALUE), "32-bit wrap duplicate/back stale");
        check(TvReceiverPolicy.compareAudioSeq(11, 12) < 0, "compare 11 < 12");
        check(TvReceiverPolicy.compareAudioSeq(Integer.MAX_VALUE, Integer.MIN_VALUE) < 0, "compare wrap-safe");

        TvReceiverPolicy.AudioBurstPlan pClean = TvReceiverPolicy.planSteadyAudioWrite(1, 6);
        eq(pClean.dropOldest, 0, "steady 1 pkt drops 0");
        eq(pClean.writeCount, 1, "steady 1 pkt writes 1");
        check(!pClean.fadeFirst, "steady 1 pkt no fade");

        TvReceiverPolicy.AudioBurstPlan pTrim = TvReceiverPolicy.planSteadyAudioWrite(10, 4);
        eq(pTrim.dropOldest, 6, "overflow batch trims 6 oldest");
        eq(pTrim.writeCount, 4, "overflow batch writes 4 newest");
        check(pTrim.fadeFirst, "trimmed burst triggers fade-in");

        TvReceiverPolicy.AudioBurstPlan pZero = TvReceiverPolicy.planSteadyAudioWrite(5, 0);
        eq(pZero.dropOldest, 4, "zero avail trims to newest 1");
        eq(pZero.writeCount, 1, "zero avail tries newest 1");

        check(!TvReceiverPolicy.shouldCommitAudioRecovery(5, 6, true, 35L), "under prefill does not commit");
        check(!TvReceiverPolicy.shouldCommitAudioRecovery(6, 6, false, 10L), "prefill waits while burst active");
        check(TvReceiverPolicy.shouldCommitAudioRecovery(6, 6, true, 10L), "prefill commits on quiet timeout");
        check(TvReceiverPolicy.shouldCommitAudioRecovery(6, 6, false, 30L), "prefill commits at max wait cap");

        check(TvReceiverPolicy.shouldEnterAudioRecovery(false, 5L, 64, 1, 6, 0), "stopped track enters recovery");
        check(!TvReceiverPolicy.shouldEnterAudioRecovery(true, 50L, 64, 1, 6, 0), "50ms jitter on 64ms buffer stays steady");
        check(TvReceiverPolicy.shouldEnterAudioRecovery(true, 64L, 64, 1, 6, 0), "64ms stall on 64ms buffer enters recovery");
        check(!TvReceiverPolicy.shouldEnterAudioRecovery(true, 80L, 96, 1, 9, 0), "80ms jitter on 96ms buffer stays steady");
        check(TvReceiverPolicy.shouldEnterAudioRecovery(true, 96L, 96, 1, 9, 0), "96ms stall on 96ms buffer enters recovery");
        check(!TvReceiverPolicy.shouldEnterAudioRecovery(true, 5L, 64, 3, 6, 1), "small packet count on underrun tick stays steady");
        check(TvReceiverPolicy.shouldEnterAudioRecovery(true, 5L, 64, 6, 6, 1), "full prefill burst on underrun tick enters recovery");
        check(!TvReceiverPolicy.shouldEnterAudioRecovery(true, 5L, 64, 8, 6, 0), "healthy burst stays in steady path");

        int trimLogged = 0;
        for (long i = 1; i <= 50; i++) {
            if (TvReceiverPolicy.shouldRecordAudioTrimEvent(i)) trimLogged++;
        }
        eq(trimLogged, 8, "audio_trim event rate-limit (1,2,3,10,20,30,40,50)");

        System.out.println("ok");
    }

    private static void testFramePacer() {
        long period5994 = 16_683_333L;
        long phase = 1_000_000_000L;

        // snapToVsync alignment
        eq(TvFramePacer.snapToVsync(phase + 2 * period5994, phase, period5994),
                phase + 2 * period5994, "snap exact multiple");
        eq(TvFramePacer.snapToVsync(phase + 2 * period5994 + 3_000_000L, phase, period5994),
                phase + 2 * period5994, "snap positive offset");
        eq(TvFramePacer.snapToVsync(phase + 2 * period5994 - 3_000_000L, phase, period5994),
                phase + 2 * period5994, "snap negative offset");
        eq(TvFramePacer.snapToVsync(phase - 1 * period5994 + 1_000_000L, phase, period5994),
                phase - 1 * period5994, "snap before phase");
        eq(TvFramePacer.snapToVsync(123_456L, 0L, period5994), 123_456L, "snap zero phase fallback");

        // Steady 59.94 fps stream with ±7 ms arrival jitter under LOW_LATENCY (10 ms) -> 0 slips, 0 drops, lead <= 38 ms
        TvFramePacer p = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long t0 = phase + 5_000_000L;
        long[] jitter7Ns = {
            0L, 6_500_000L, -6_000_000L, 7_000_000L, -6_500_000L,
            4_500_000L, -5_000_000L, 6_000_000L, -7_000_000L, 2_500_000L
        };
        long prevTs = -1L;
        for (int i = 0; i < 300; i++) {
            long now = t0 + i * period5994 + jitter7Ns[i % jitter7Ns.length];
            long ts = p.schedule(now, phase, period5994);
            check(ts != TvFramePacer.DROP, "steady 7ms jitter should not drop at i=" + i);
            if (prevTs >= 0) {
                eq(ts - prevTs, period5994, "exact 1x vsync spacing at i=" + i);
            }
            long expectedOffset = period5994 - (period5994 / 4L);
            eq(Math.floorMod(ts - phase, period5994), expectedOffset, "aligned to V - T/4 at i=" + i);
            prevTs = ts;
        }
        eq(p.stepVsyncs(), 1, "60 fps stays step=1");
        eq(p.drainSlips(), 0, "steady 7ms jitter slips");
        eq(p.drainDrops(), 0, "steady 7ms jitter drops");
        check(p.lastLeadNs() <= 38_000_000L, "low latency lead stays <= 38 ms: " + p.lastLeadNs());

        // Steady 59.94 fps stream with ±15 ms arrival jitter under WIFI_SMOOTH (20 ms) -> 0 slips, 0 drops
        TvFramePacer smooth = new TvFramePacer(LatencyPreset.WIFI_SMOOTH.videoCushionMs);
        long[] jitter15Ns = {
            0L, 14_000_000L, -13_000_000L, 15_000_000L, -14_000_000L,
            9_000_000L, -10_000_000L, 12_000_000L, -15_000_000L, 5_000_000L
        };
        long prevSmoothTs = -1L;
        for (int i = 0; i < 300; i++) {
            long now = t0 + i * period5994 + jitter15Ns[i % jitter15Ns.length];
            long ts = smooth.schedule(now, phase, period5994);
            check(ts != TvFramePacer.DROP, "wifi smooth 15ms jitter should not drop at i=" + i);
            if (prevSmoothTs >= 0) {
                eq(ts - prevSmoothTs, period5994, "wifi smooth exact 1x spacing at i=" + i);
            }
            prevSmoothTs = ts;
        }
        eq(smooth.drainSlips(), 0, "wifi smooth 15ms jitter slips");
        eq(smooth.drainDrops(), 0, "wifi smooth 15ms jitter drops");

        // Burst-and-gap (23 ms late followed by 10 ms early) -> 0 slips, 0 drops, consecutive VSYNCs
        TvFramePacer burst = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long base = t0;
        long b0 = burst.schedule(base, phase, period5994);
        long b1 = burst.schedule(base + 23_000_000L, phase, period5994);
        long b2 = burst.schedule(base + 33_000_000L, phase, period5994);
        long b3 = burst.schedule(base + 3 * period5994, phase, period5994);
        eq(b1 - b0, period5994, "burst frame 1 consecutive");
        eq(b2 - b1, period5994, "burst frame 2 consecutive");
        eq(b3 - b2, period5994, "burst frame 3 consecutive");
        eq(burst.drainSlips(), 0, "burst slips");
        eq(burst.drainDrops(), 0, "burst drops");

        // 30 fps cadence (2 * period5994) with ±8 ms jitter -> locks stepVsyncs=2 with 0 slips/drops after lock
        TvFramePacer p30 = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long now30 = t0;
        for (int i = 0; i < 30; i++) {
            now30 += (i == 0 ? 0 : 2 * period5994);
            p30.schedule(now30 + jitter7Ns[i % jitter7Ns.length], phase, period5994);
        }
        eq(p30.stepVsyncs(), 2, "30 fps locks to step=2");
        p30.drainSlips();
        p30.drainDrops();
        long prev30 = -1L;
        for (int i = 0; i < 120; i++) {
            now30 += 2 * period5994;
            long ts = p30.schedule(now30 + jitter7Ns[i % jitter7Ns.length], phase, period5994);
            check(ts != TvFramePacer.DROP, "steady 30 fps should not drop at i=" + i);
            if (prev30 >= 0) {
                eq(ts - prev30, 2 * period5994, "30 fps exact 2x vsync spacing at i=" + i);
            }
            prev30 = ts;
        }
        eq(p30.drainSlips(), 0, "steady 30 fps slips after lock");
        eq(p30.drainDrops(), 0, "steady 30 fps drops after lock");

        // 200 ms Wi-Fi stall followed by 6 back-to-back burst frames must not false-drop step=2 to step=1
        now30 += 200_000_000L;
        p30.schedule(now30, phase, period5994);
        eq(p30.stepVsyncs(), 2, "stall frame stays step=2");
        for (int i = 0; i < 6; i++) {
            now30 += 2_000_000L;
            p30.schedule(now30, phase, period5994);
            eq(p30.stepVsyncs(), 2, "burst arrival " + i + " stays step=2");
        }
        for (int i = 0; i < 16; i++) {
            now30 += 2 * period5994;
            p30.schedule(now30, phase, period5994);
            eq(p30.stepVsyncs(), 2, "post-burst steady 30 fps frame " + i + " stays step=2");
        }

        // 350 ms Wi-Fi / IDR recovery gap (> REANCHOR_GAP_NS) preserves step=2 across re-anchor
        now30 += 350_000_000L;
        p30.schedule(now30, phase, period5994);
        eq(p30.stepVsyncs(), 2, "re-anchor stall stays step=2");
        for (int i = 0; i < 4; i++) {
            now30 += 2_000_000L;
            p30.schedule(now30, phase, period5994);
            eq(p30.stepVsyncs(), 2, "re-anchor burst arrival " + i + " stays step=2");
        }
        for (int i = 0; i < 16; i++) {
            now30 += 2 * period5994;
            p30.schedule(now30, phase, period5994);
            eq(p30.stepVsyncs(), 2, "post-re-anchor steady 30 fps frame " + i + " stays step=2");
        }

        // 30 -> 60 fps transition drops back down to step=1 cleanly within 6 frames
        for (int i = 0; i < 6; i++) {
            now30 += period5994;
            p30.schedule(now30, phase, period5994);
        }
        eq(p30.stepVsyncs(), 1, "30->60 transition returns to step=1 within 6 frames");

        // CadenceSnapshot checks: steady 60 fps -> 100% on-cadence, ~16.68 ms p50/p95/p99
        TvFramePacer.CadenceSnapshot s60 = p.cadenceSnapshot();
        eq(s60.samples, 299, "60 fps cadence sample count");
        check(s60.onCadencePct == 100.0, "60 fps 100% on-cadence: " + s60.onCadencePct);
        check(Math.abs(s60.p50Ms - 16.68) < 0.05, "60 fps p50 ~16.68ms: " + s60.p50Ms);
        check(Math.abs(s60.p99Ms - 16.68) < 0.05, "60 fps p99 ~16.68ms: " + s60.p99Ms);
        eq(s60.stepChanges, 0, "60 fps zero step changes");
        eq(s60.reanchors, 0, "60 fps zero reanchors");

        // Steady 30 fps step=2 snapshot
        TvFramePacer p30Clean = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long t30 = t0;
        for (int i = 0; i < 30; i++) {
            t30 += (i == 0 ? 0 : 2 * period5994);
            p30Clean.schedule(t30, phase, period5994);
        }
        for (int i = 0; i < 60; i++) {
            t30 += 2 * period5994;
            p30Clean.schedule(t30, phase, period5994);
        }
        TvFramePacer.CadenceSnapshot s30 = p30Clean.cadenceSnapshot();
        check(Math.abs(s30.p50Ms - 33.37) < 0.05, "30 fps p50 ~33.37ms: " + s30.p50Ms);
        check(s30.stepChanges >= 1, "30 fps records step change");

        // Injected stall/slip lowers onCadencePct and raises p99/maxMs
        TvFramePacer pStall = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long tsBase = t0;
        for (int i = 0; i < 40; i++) {
            tsBase += period5994;
            pStall.schedule(tsBase, phase, period5994);
        }
        tsBase += 80_000_000L; // late frame triggers slip without exceeding REANCHOR_GAP_NS
        pStall.schedule(tsBase, phase, period5994);
        for (int i = 0; i < 10; i++) {
            tsBase += period5994;
            pStall.schedule(tsBase, phase, period5994);
        }
        TvFramePacer.CadenceSnapshot sStall = pStall.cadenceSnapshot();
        check(sStall.onCadencePct < 100.0, "stall lowers onCadencePct: " + sStall.onCadencePct);
        check(sStall.maxMs > 40.0, "stall raises maxMs: " + sStall.maxMs);
        check(sStall.p99Ms > 40.0, "stall raises p99Ms: " + sStall.p99Ms);

        // 60 fps stream with periodic 150 ms IDR stalls stays step=1
        TvFramePacer p60Idr = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long tIdr = t0;
        for (int i = 0; i < 60; i++) {
            tIdr += (i > 0 && i % 10 == 0) ? 150_000_000L : period5994;
            p60Idr.schedule(tIdr, phase, period5994);
            eq(p60Idr.stepVsyncs(), 1, "60 fps IDR stall stays step=1 at i=" + i);
        }

        // 60 fps stream with repeated 65 ms Wi-Fi stalls (<75 ms) stays step=1 via fastInWin guard
        TvFramePacer p60Jitter = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long tJit = t0;
        for (int i = 0; i < 72; i++) {
            tJit += (i > 0 && i % 6 == 0) ? 65_000_000L : period5994;
            p60Jitter.schedule(tJit, phase, period5994);
            eq(p60Jitter.stepVsyncs(), 1, "60 fps repeated 65ms stall stays step=1 at i=" + i);
        }

        // Reanchor count and reset()
        TvFramePacer.CadenceSnapshot sP30Mixed = p30.cadenceSnapshot();
        check(sP30Mixed.reanchors >= 1, "reanchor incremented after >250ms gap");
        p30.reset();
        eq(p30.cadenceSnapshot().samples, 0, "reset clears cadence samples");
        eq(p30.cadenceSnapshot().stepChanges, 0, "reset clears stepChanges");
        eq(p30.cadenceSnapshot().reanchors, 0, "reset clears reanchors");

        // Hardware-decoder heuristic (API 26-28 fallback) and vendor-gated low-latency hints
        check(!TvReceiverPolicy.isLikelyHardwareDecoder(null), "null decoder is not hw");
        check(!TvReceiverPolicy.isLikelyHardwareDecoder(""), "empty decoder is not hw");
        check(!TvReceiverPolicy.isLikelyHardwareDecoder("OMX.google.h264.decoder"), "omx.google is sw");
        check(!TvReceiverPolicy.isLikelyHardwareDecoder("c2.android.avc.decoder"), "c2.android is sw");
        check(!TvReceiverPolicy.isLikelyHardwareDecoder("OMX.ffmpeg.h264.decoder"), "omx.ffmpeg is sw");
        check(TvReceiverPolicy.isLikelyHardwareDecoder("OMX.MTK.VIDEO.DECODER.AVC"), "mtk omx is hw");
        check(TvReceiverPolicy.isLikelyHardwareDecoder("OMX.Nvidia.h264.decode"), "nvidia omx is hw");
        check(TvReceiverPolicy.isLikelyHardwareDecoder("c2.qti.avc.decoder"), "qti c2 is hw");
        check(TvReceiverPolicy.isLikelyHardwareDecoder("OMX.amlogic.avc.decoder.awesome"), "amlogic omx is hw");

        eq(TvReceiverPolicy.vendorLowLatencyHints(null).length, 0, "null hints empty");
        eq(TvReceiverPolicy.vendorLowLatencyHints("OMX.google.h264.decoder").length, 0, "sw hints empty");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("OMX.Nvidia.h264.decode"),
                new String[] {"nv-low-latency"}, new int[] {1}, "nvidia omx hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("OMX.MTK.VIDEO.DECODER.AVC"),
                new String[] {"vdec-lowlatency"}, new int[] {1}, "mtk omx hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("c2.mtk.avc.decoder"),
                new String[] {"vendor.mtk.ext.vdec.low-latency", "vdec-lowlatency"}, new int[] {1, 1}, "mtk c2 hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("c2.qti.avc.decoder"),
                new String[] {"vendor.qti-ext-dec-low-latency.enable", "vendor.qti-ext-dec-picture-order.enable"},
                new int[] {1, 1}, "qti c2 hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("OMX.qcom.video.decoder.avc"),
                new String[] {"vendor.qti-ext-dec-low-latency.enable", "vendor.qti-ext-dec-picture-order.enable"},
                new int[] {1, 1}, "qcom omx hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("OMX.Exynos.avc.dec"),
                new String[] {"vendor.rtc-ext-dec-low-latency.enable"}, new int[] {1}, "exynos omx hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("OMX.hisi.video.decoder.avc"),
                new String[] {
                        "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req",
                        "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy"
                },
                new int[] {1, -1}, "hisi omx hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("OMX.amlogic.avc.decoder.awesome"),
                new String[] {"vdec-lowlatency"}, new int[] {1}, "amlogic omx hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("c2.amlogic.avc.decoder.awesome"),
                new String[] {"vdec-lowlatency"}, new int[] {1}, "amlogic c2 hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("OMX.realtek.video.decoder"),
                new String[] {"vendor.low-latency.enable"}, new int[] {1}, "realtek omx hints");
        checkHints(TvReceiverPolicy.vendorLowLatencyHints("OMX.rk.video_decoder.avc"),
                new String[] {"vendor.low-latency.enable"}, new int[] {1}, "generic hw hints");

        // 0.1.5 additions: grace window regression, AudioBufferTuner, adaptive pacer, crop, beacon, GPU, enum .prev()
        testQualityGraceWindowRegression();
        testAudioBufferTuner();
        testAdaptivePacer();
        testPacerStepUpHysteresis();
        testDisplayCropGpuAndEnumPrev();
    }

    private static void testPacerStepUpHysteresis() {
        long period60 = 16_666_667L;
        long phase = 1_000_000_000L;
        TvFramePacer pVar = new TvFramePacer(LatencyPreset.WIFI_SMOOTH.videoCushionMs);
        long t = phase;
        // Variable 36-48 fps frames (alternating 20 ms / 28 ms / 22 ms) must stay step=1.
        long[] varDts = {20_000_000L, 28_000_000L, 22_000_000L, 24_000_000L};
        for (int i = 0; i < 120; i++) {
            t += varDts[i % varDts.length];
            pVar.schedule(t, phase, period60);
            eq(pVar.stepVsyncs(), 1, "variable 36-48fps stays step=1 at i=" + i);
        }
        // Single dipped 12-frame window (~35 fps, 29 ms avg, ratio=1.74 < 1.75) followed by ~45 fps stays step=1.
        for (int i = 0; i < 12; i++) {
            t += 29_000_000L;
            pVar.schedule(t, phase, period60);
        }
        for (int i = 0; i < 24; i++) {
            t += 22_000_000L;
            pVar.schedule(t, phase, period60);
        }
        eq(pVar.stepVsyncs(), 1, "single ~35fps dip stays step=1");
        // Single genuine 30 fps window (12 frames @ 33.3 ms) does NOT step up yet; 2nd consecutive window locks step=2.
        TvFramePacer p30Hyst = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long t30 = phase;
        p30Hyst.schedule(t30, phase, period60);
        for (int i = 0; i < 12; i++) {
            t30 += 2 * period60;
            p30Hyst.schedule(t30, phase, period60);
        }
        eq(p30Hyst.stepVsyncs(), 1, "single 30fps window holds step=1 pending confirmation");
        for (int i = 0; i < 12; i++) {
            t30 += 2 * period60;
            p30Hyst.schedule(t30, phase, period60);
        }
        eq(p30Hyst.stepVsyncs(), 2, "two consecutive 30fps windows lock step=2");
        // Single slow window interrupted by a normal 45 fps window resets streak.
        TvFramePacer pInterrupt = new TvFramePacer(LatencyPreset.LOW_LATENCY.videoCushionMs);
        long tInt = phase;
        pInterrupt.schedule(tInt, phase, period60);
        for (int i = 0; i < 12; i++) {
            tInt += 2 * period60;
            pInterrupt.schedule(tInt, phase, period60);
        }
        for (int i = 0; i < 12; i++) {
            tInt += 22_000_000L;
            pInterrupt.schedule(tInt, phase, period60);
        }
        for (int i = 0; i < 12; i++) {
            tInt += 2 * period60;
            pInterrupt.schedule(tInt, phase, period60);
        }
        eq(pInterrupt.stepVsyncs(), 1, "interrupted slow window resets step-up streak");

        // Startup-grace-aware adaptWindow overload ignores < QUALITY_GRACE_MS without polluting prevChurn.
        TvFramePacer pGrace = new TvFramePacer(10);
        long start = 10_000L;
        for (int s = 1; s <= 4; s++) {
            eq(pGrace.adaptWindow(60, 10, 0, start + s * 1_000L, start), 0, "adapt grace s=" + s);
        }
        eq(pGrace.effectiveCushionMs(), 10, "cushion unchanged during grace");
        eq(pGrace.adaptWindow(60, 3, 0, start + 5_000L, start), 0, "grace churn did not pollute adaptPrevChurn");
        eq(pGrace.adaptWindow(60, 3, 0, start + 6_000L, start), 5, "post-grace sustained churn widens +5");
        eq(pGrace.effectiveCushionMs(), 15, "cushion now 15 post-grace");
    }

    private static void testQualityGraceWindowRegression() {
        TvReceiverPolicy.QualityMonitor qm = new TvReceiverPolicy.QualityMonitor();
        long start = 10_000L;
        for (int s = 1; s <= 4; s++) {
            eq(qm.recordSecond(start + s * 1_000L, start, 22L, 4L, 6), null, "grace s=" + s);
        }
        // Clean seconds after grace MUST NOT fire from startup drops trapped in ring.
        for (int s = 5; s <= 14; s++) {
            eq(qm.recordSecond(start + s * 1_000L, start, 0L, 0L, 0), null, "clean post-grace s=" + s);
        }
        // Genuine post-grace drops still fire once.
        String hit = qm.recordSecond(start + 15_000L, start, 4L, 0L, 0);
        check(hit != null && hit.contains("drops=4"), "post-grace trigger: " + hit);
        eq(qm.recordSecond(start + 16_000L, start, 10L, 0L, 0), null, "fires once per session");
    }

    private static void testAudioBufferTuner() {
        TvReceiverPolicy.AudioBufferTuner low = new TvReceiverPolicy.AudioBufferTuner(LatencyPreset.LOW_LATENCY);
        eq(low.effectiveBufferMs(), 64, "low base buf");
        eq(low.effectivePrefillPkts(), 6, "low base prefill");
        check(!low.isAdapted(), "low not adapted initially");

        // Grace window samples are ignored.
        long start = 1_000L;
        for (int s = 1; s <= 4; s++) {
            check(!low.recordSecond(start + s * 1_000L, start, 10), "tuner ignores grace s=" + s);
        }
        eq(low.effectiveBufferMs(), 64, "still tier 0 after grace");

        // perf=0 lifts tier 0 -> tier 1 and persists across session reset & setPreset.
        check(low.onTrackPerformanceMode(0), "perf=0 lifts low to tier 1");
        eq(low.effectiveBufferMs(), 96, "perf=0 buf=96");
        eq(low.effectivePrefillPkts(), 9, "perf=0 prefill=9");
        check(low.isAdapted(), "low adapted after perf=0");
        check(low.isFastMixerDenied(), "fastMixerDenied set");
        low.resetForSession();
        eq(low.effectiveBufferMs(), 96, "fastMixerDenied survives resetForSession");
        low.setPreset(LatencyPreset.LOW_LATENCY);
        eq(low.effectiveBufferMs(), 96, "fastMixerDenied survives setPreset(LOW)");

        // WIFI_SMOOTH already at tier 1 -> perf=0 returns false (no redundant rebuild).
        TvReceiverPolicy.AudioBufferTuner smooth = new TvReceiverPolicy.AudioBufferTuner(LatencyPreset.WIFI_SMOOTH);
        eq(smooth.effectiveBufferMs(), 96, "smooth base buf");
        check(!smooth.onTrackPerformanceMode(0), "smooth perf=0 no rebuild");
        check(smooth.isFastMixerDenied(), "smooth tracks fastMixerDenied");

        // Sustained underruns step 64 -> 96 -> 128 with 10s cooldown & ring clear.
        TvReceiverPolicy.AudioBufferTuner tuner = new TvReceiverPolicy.AudioBufferTuner(LatencyPreset.LOW_LATENCY);
        check(!tuner.recordSecond(start + 6_000L, start, 1), "1 underrun sec");
        check(!tuner.recordSecond(start + 7_000L, start, 1), "2 underrun secs");
        check(tuner.recordSecond(start + 8_000L, start, 1), "3rd underrun sec steps up");
        eq(tuner.effectiveBufferMs(), 96, "stepped to tier 1");
        // Cooldown blocks immediate step-up even with a burst of underruns.
        check(!tuner.recordSecond(start + 9_000L, start, 15), "cooldown blocks step-up");
        // After cooldown with clean gap, fresh underruns summing >=10 step up to tier 2.
        TvReceiverPolicy.AudioBufferTuner tuner2 = new TvReceiverPolicy.AudioBufferTuner(LatencyPreset.LOW_LATENCY);
        check(!tuner2.recordSecond(start + 6_000L, start, 1), "t2 1st sec");
        check(!tuner2.recordSecond(start + 7_000L, start, 1), "t2 2nd sec");
        check(tuner2.recordSecond(start + 8_000L, start, 1), "t2 3rd sec steps up");
        eq(tuner2.effectiveBufferMs(), 96, "t2 stepped to tier 1");
        check(!tuner2.recordSecond(start + 19_000L, start, 2), "post-cooldown 2 underruns");
        check(tuner2.recordSecond(start + 20_000L, start, 8), "post-cooldown sum>=10 steps up");
        eq(tuner2.effectiveBufferMs(), 128, "stepped to tier 2");
        eq(tuner2.effectivePrefillPkts(), 12, "tier 2 prefill=12");
        check(!tuner2.recordSecond(start + 35_000L, start, 20), "tier 2 is cap");
    }

    private static void testAdaptivePacer() {
        TvFramePacer p = new TvFramePacer(10);
        eq(p.effectiveCushionMs(), 10, "base cushion 10");
        eq(p.adaptWindow(60, 2, 1), 0, "single churn=3 no step");
        eq(p.adaptWindow(60, 2, 1), 5, "two consecutive churn>=3 steps +5");
        eq(p.effectiveCushionMs(), 15, "cushion now 15");
        eq(p.adaptWindow(60, 4, 4), 0, "cooldown blocks +5");
        eq(p.adaptWindow(60, 0, 0), 0, "cooldown tick 1");
        eq(p.adaptWindow(60, 0, 0), 0, "cooldown tick 2");
        eq(p.adaptWindow(60, 4, 4), 5, "churn>=6 steps +5 after cooldown");
        eq(p.effectiveCushionMs(), 20, "cushion now 20");
        // Cap at 25 ms for 10 ms base
        for (int i = 0; i < 4; i++) p.adaptWindow(60, 0, 0);
        eq(p.adaptWindow(60, 6, 0), 5, "steps to cap 25");
        for (int i = 0; i < 4; i++) p.adaptWindow(60, 0, 0);
        eq(p.adaptWindow(60, 10, 0), 0, "capped at 25");
        eq(p.effectiveCushionMs(), 25, "still 25");

        // Zero-presented clean seconds MUST NOT decay cushion.
        for (int i = 0; i < 25; i++) eq(p.adaptWindow(0, 0, 0), 0, "presented=0 never decays");
        eq(p.effectiveCushionMs(), 25, "still 25 after presented=0");
        // 20 clean presented seconds decay by -5.
        for (int i = 0; i < 19; i++) eq(p.adaptWindow(60, 0, 0), 0, "clean tick " + i);
        eq(p.adaptWindow(60, 0, 0), -5, "20th clean tick decays -5");
        eq(p.effectiveCushionMs(), 20, "cushion now 20");

        // setCushionMs(10) while adapted to 20 resets back to 10.
        p.setCushionMs(10);
        eq(p.effectiveCushionMs(), 10, "setCushionMs restores base from adapted state");

        // resetCadenceAndAdaptation clears adaptation without un-anchoring.
        long ts1 = p.schedule(1_000_000_000L, 1_000_000_000L, 16_666_667L);
        check(ts1 > 0L, "anchored");
        p.adaptWindow(60, 6, 0);
        eq(p.effectiveCushionMs(), 15, "adapted before segment reset");
        p.resetCadenceAndAdaptation();
        eq(p.effectiveCushionMs(), 10, "segment reset clears adaptation");
        long ts2 = p.schedule(1_016_666_667L, 1_000_000_000L, 16_666_667L);
        check(ts2 > ts1, "still anchored after resetCadenceAndAdaptation");
        eq(p.cadenceSnapshot().reanchors, 0, "no reanchor on segment reset");
    }

    private static void testDisplayCropGpuAndEnumPrev() {
        int[] m720 = TvReceiverPolicy.sanitizeBeaconMode(1280, 720, 59.94f);
        eq(m720[0], 1280, "beacon w");
        eq(m720[1], 720, "beacon h");
        eq(m720[2], 60, "beacon fps");
        int[] mBad = TvReceiverPolicy.sanitizeBeaconMode(0, 0, -1f);
        eq(mBad[0], 1920, "bad mode fallback w");
        eq(mBad[1], 1080, "bad mode fallback h");
        eq(mBad[2], 60, "bad mode fallback fps");

        int[] crop = TvReceiverPolicy.resolveOutputSize(1920, 1088, 0, 1919, 0, 1079);
        eq(crop[0], 1920, "cropped w");
        eq(crop[1], 1080, "cropped h");
        int[] noCrop = TvReceiverPolicy.resolveOutputSize(1920, 1088, -1, -1, -1, -1);
        eq(noCrop[0], 1920, "uncropped w");
        eq(noCrop[1], 1088, "uncropped h");

        String gpu = TvReceiverPolicy.formatTvGpuSummary("Mali-G31", "OpenGL ES 3.2 v1.r32p1-01eac0.1234", true, 1536L);
        eq(gpu, "Mali-G31 (ES3.2, pt=1) 1.5GB", "formatted tv_gpu");
        String gpuEmpty = TvReceiverPolicy.formatTvGpuSummary(null, null, false, 0L);
        eq(gpuEmpty, "unknown (ES?, pt=0)", "empty tv_gpu");

        eq(HudMode.AUTO.prev(), HudMode.OFF, "HudMode.AUTO.prev()");
        eq(HudMode.OFF.prev(), HudMode.ALWAYS, "HudMode.OFF.prev()");
        eq(LatencyPreset.LOW_LATENCY.prev(), LatencyPreset.WIFI_SMOOTH, "LatencyPreset.LOW.prev()");
        eq(LatencyPreset.WIFI_SMOOTH.prev(), LatencyPreset.LOW_LATENCY, "LatencyPreset.SMOOTH.prev()");
        eq(DisplayPref.NATIVE.prev(), DisplayPref.MODE_1080P60, "DisplayPref.NATIVE.prev()");
        eq(DisplayPref.MODE_1080P60.prev(), DisplayPref.NATIVE, "DisplayPref.1080.prev()");
    }

    private static void checkHints(TvReceiverPolicy.DecoderHint[] got, String[] keys, int[] vals, String msg) {
        eq(got.length, keys.length, msg + " count");
        for (int i = 0; i < keys.length; i++) {
            eq(got[i].key, keys[i], msg + " key[" + i + "]");
            eq(got[i].value, vals[i], msg + " val[" + i + "]");
        }
    }
}
