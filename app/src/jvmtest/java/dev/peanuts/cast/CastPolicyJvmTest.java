// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import java.util.Arrays;
import java.util.Collections;

public final class CastPolicyJvmTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void eq(Object a, Object b, String msg) {
        if (a == null ? b != null : !a.equals(b)) {
            throw new AssertionError(msg + ": expected=" + b + " got=" + a);
        }
    }

    public static void main(String[] args) {
        // nearbyBannerText
        eq(CastPolicy.nearbyBannerText(null), null, "null list");
        eq(CastPolicy.nearbyBannerText(Collections.emptyList()), null, "empty list");
        eq(CastPolicy.nearbyBannerText(Collections.singletonList("SHIELD")),
                "SHIELD nearby: Tap to cast", "single TV");
        eq(CastPolicy.nearbyBannerText(Collections.singletonList("   ")),
                "Peanuts TV nearby: Tap to cast", "blank TV name fallback");
        eq(CastPolicy.nearbyBannerText(Arrays.asList("SHIELD", "Living Room")),
                "2 TVs nearby: Tap to cast", "two TVs");
        eq(CastPolicy.nearbyBannerText(Arrays.asList("A", "B", "C")),
                "3 TVs nearby: Tap to cast", "three TVs");

        // sanitizeBitrate, resolution/CBR policy & quality labels
        eq(CastPolicy.sanitizeBitrate(8), 8, "8 Mbps");
        eq(CastPolicy.sanitizeBitrate(15), 8, "legacy 15 -> 8 Mbps");
        eq(CastPolicy.sanitizeBitrate(20), 20, "20 Mbps");
        eq(CastPolicy.sanitizeBitrate(30), 30, "30 Mbps");
        eq(CastPolicy.sanitizeBitrate(40), 40, "40 Mbps");
        eq(CastPolicy.sanitizeBitrate(0), 20, "invalid 0 -> 20");
        eq(CastPolicy.sanitizeBitrate(50), 20, "invalid 50 -> 20");
        eq(CastPolicy.streamWidth(8), 1280, "Low width 720p");
        eq(CastPolicy.streamHeight(8), 720, "Low height 720p");
        eq(CastPolicy.streamWidth(20), 1920, "Balanced width 1080p");
        eq(CastPolicy.streamHeight(20), 1080, "Balanced height 1080p");
        check(!CastPolicy.preferCbr(8), "Low prefers VBR to avoid padding quiet scenes");
        check(!CastPolicy.preferCbr(15), "legacy 15 prefers VBR via migration");
        check(!CastPolicy.preferCbr(20), "Balanced prefers VBR");
        eq(CastPolicy.qualityLabel(8), "Low", "label 8");
        eq(CastPolicy.qualityLabel(15), "Low", "label legacy 15 -> Low");
        eq(CastPolicy.qualityLabel(20), "Balanced", "label 20");
        eq(CastPolicy.qualityLabel(30), "High", "label 30");
        eq(CastPolicy.qualityLabel(40), "Max", "label 40");
        eq(CastPolicy.qualityLabel(99), "Balanced", "label invalid -> Balanced");
        eq(CastPolicy.qualityValueLabel(8), "720p, 8 Mbps", "value label 8");
        eq(CastPolicy.qualityValueLabel(20), "1080p, 20 Mbps", "value label 20");
        eq(CastPolicy.qualitySummary(8), "Low (720p, 8 Mbps)", "summary 8");
        eq(CastPolicy.qualitySummary(30), "High (1080p, 30 Mbps)", "summary 30");
        eq(CastPolicy.nextLowerBitrate(40), 30, "next lower 40 -> 30");
        eq(CastPolicy.nextLowerBitrate(30), 20, "next lower 30 -> 20");
        eq(CastPolicy.nextLowerBitrate(20), 8, "next lower 20 -> 8");
        eq(CastPolicy.nextLowerBitrate(8), -1, "next lower 8 -> none");
        eq(CastPolicy.poorQualityNotice(8), null, "no drop notice at Low");
        check(CastPolicy.poorQualityNotice(20).contains("Low (720p, 8 Mbps)"), "Balanced notice suggests Low");
        check(CastPolicy.poorQualityNotice(30).contains("Balanced (1080p, 20 Mbps)"), "High notice suggests Balanced");
        check(CastPolicy.poorQualityNotice(20).startsWith("Unstable stream:"), "Balanced notice uses neutral Unstable stream prefix");
        check(!CastPolicy.poorQualityNotice(30).contains("Spotty Wi-Fi"), "High notice does not blame Wi-Fi");

        // defaultHandheldMode
        eq(CastPolicy.defaultHandheldMode(true, false, true),
                CastPolicy.DefaultHandheldMode.COMPANION, "single-screen companion + pad -> COMPANION");
        eq(CastPolicy.defaultHandheldMode(true, false, false),
                CastPolicy.DefaultHandheldMode.COMPANION, "single-screen companion no pad -> COMPANION");
        eq(CastPolicy.defaultHandheldMode(true, true, true),
                CastPolicy.DefaultHandheldMode.OLED, "dual-screen companion on other + pad -> OLED");
        eq(CastPolicy.defaultHandheldMode(true, true, false),
                CastPolicy.DefaultHandheldMode.TOUCH, "dual-screen companion on other no pad -> TOUCH");
        eq(CastPolicy.defaultHandheldMode(false, false, true),
                CastPolicy.DefaultHandheldMode.OLED, "no companion + pad -> OLED");
        eq(CastPolicy.defaultHandheldMode(false, false, false),
                CastPolicy.DefaultHandheldMode.TOUCH, "no companion no pad -> TOUCH");

        // wakeAction
        eq(CastPolicy.wakeAction(false, 2000L, false, true),
                CastPolicy.WakeAction.RESUME_SILENT, "brief app switch mDNS");
        eq(CastPolicy.wakeAction(false, 2000L, true, false),
                CastPolicy.WakeAction.RESUME_SILENT, "brief app switch with stopOnSleep");
        eq(CastPolicy.wakeAction(true, 1000L, true, true),
                CastPolicy.WakeAction.STOP_NOW, "sleep with stopOnSleep");
        eq(CastPolicy.wakeAction(true, 5000L, false, true),
                CastPolicy.WakeAction.PROBE_THEN_PROMPT, "sleep mDNS probe");
        eq(CastPolicy.wakeAction(true, 5000L, false, false),
                CastPolicy.WakeAction.PROMPT_NOW, "sleep manual IP prompt");
        eq(CastPolicy.wakeAction(false, CastPolicy.WAKE_BACKGROUND_THRESHOLD_MS, false, true),
                CastPolicy.WakeAction.PROBE_THEN_PROMPT, "long background mDNS probe");
        eq(CastPolicy.wakeAction(false, CastPolicy.WAKE_BACKGROUND_THRESHOLD_MS, false, false),
                CastPolicy.WakeAction.PROMPT_NOW, "long background manual IP prompt");

        // shouldRetryCodecError
        check(!CastPolicy.shouldRetryCodecError(false, 0, 1000L, 0L), "fatal never retries");
        check(CastPolicy.shouldRetryCodecError(true, 0, 1000L, 0L), "first recoverable retries");
        check(!CastPolicy.shouldRetryCodecError(true, 1, 5000L, 1000L), "second within window denied");
        check(CastPolicy.shouldRetryCodecError(true, 1, 11_000L, 1000L), "retry allowed after window");

        // directional version mismatch copy
        eq(CastPolicy.versionMismatchRowSub(1, 2),
                "Update Peanuts TV (protocol v1)", "older TV row sub");
        eq(CastPolicy.versionMismatchRowSub(2, 1),
                "Update Peanuts Native (TV protocol v2)", "newer TV row sub");
        eq(CastPolicy.versionMismatchRowSub(0, 1),
                "Update Peanuts TV / Peanuts Native", "unknown TV row sub");
        eq(CastPolicy.versionMismatchRowSub(1, 1),
                "Update Peanuts TV / Peanuts Native", "equal TV row sub");

        eq(CastPolicy.versionMismatchNotice("SHIELD", 1, 2),
                "Update Peanuts TV on SHIELD to cast", "older TV notice");
        eq(CastPolicy.versionMismatchNotice("SHIELD", 2, 1),
                "Update Peanuts Native to cast to SHIELD", "newer TV notice");
        eq(CastPolicy.versionMismatchNotice("  ", 0, 1),
                "Update Peanuts TV / Peanuts Native to cast to TV", "unknown/blank TV notice");

        // Audio output routing (Auto / TV / Handheld)
        eq(CastPolicy.AudioRoute.fromKey(null), CastPolicy.AudioRoute.AUTO, "audio route null -> AUTO");
        eq(CastPolicy.AudioRoute.fromKey("tv"), CastPolicy.AudioRoute.TV, "audio route tv");
        eq(CastPolicy.AudioRoute.fromKey("HANDHELD"), CastPolicy.AudioRoute.HANDHELD, "audio route handheld case-insensitive");
        eq(CastPolicy.AudioRoute.fromKey("bogus"), CastPolicy.AudioRoute.AUTO, "audio route unknown -> AUTO");

        check(CastPolicy.isPrivateAudioDeviceType(CastPolicy.AUDIO_TYPE_WIRED_HEADSET), "wired headset is private");
        check(CastPolicy.isPrivateAudioDeviceType(CastPolicy.AUDIO_TYPE_WIRED_HEADPHONES), "wired headphones is private");
        check(CastPolicy.isPrivateAudioDeviceType(CastPolicy.AUDIO_TYPE_BLUETOOTH_A2DP), "BT A2DP is private");
        check(CastPolicy.isPrivateAudioDeviceType(CastPolicy.AUDIO_TYPE_USB_DEVICE), "USB DAC is private");
        check(CastPolicy.isPrivateAudioDeviceType(CastPolicy.AUDIO_TYPE_USB_HEADSET), "USB headset is private");
        check(CastPolicy.isPrivateAudioDeviceType(CastPolicy.AUDIO_TYPE_BLE_HEADSET), "BLE headset is private");
        check(!CastPolicy.isPrivateAudioDeviceType(1), "earpiece excluded");
        check(!CastPolicy.isPrivateAudioDeviceType(2), "built-in speaker excluded");
        check(!CastPolicy.isPrivateAudioDeviceType(7), "BT SCO excluded");
        check(!CastPolicy.isPrivateAudioDeviceType(9), "HDMI excluded");
        check(!CastPolicy.isPrivateAudioDeviceType(10), "HDMI ARC excluded");
        check(!CastPolicy.isPrivateAudioDeviceType(29), "HDMI eARC excluded");

        check(!CastPolicy.hasPrivateAudioOutput(null), "null device list");
        check(!CastPolicy.hasPrivateAudioOutput(new int[0]), "empty device list");
        check(!CastPolicy.hasPrivateAudioOutput(new int[] {2, 9, 10}), "speaker + HDMI only");
        check(CastPolicy.hasPrivateAudioOutput(new int[] {2, CastPolicy.AUDIO_TYPE_BLUETOOTH_A2DP}), "speaker + A2DP");
        check(CastPolicy.hasPrivateAudioOutput(new int[] {CastPolicy.AUDIO_TYPE_USB_DEVICE}), "USB DAC");
        check(CastPolicy.hasPrivateAudioOutput(new int[] {CastPolicy.AUDIO_TYPE_BLE_HEADSET}), "BLE headset");

        check(CastPolicy.shouldRouteAudioToTv(CastPolicy.AudioRoute.AUTO, false), "auto without headphones -> TV");
        check(!CastPolicy.shouldRouteAudioToTv(CastPolicy.AudioRoute.AUTO, true), "auto with headphones -> handheld");
        check(CastPolicy.shouldRouteAudioToTv(null, true) == false, "null pref behaves as auto");
        check(CastPolicy.shouldRouteAudioToTv(CastPolicy.AudioRoute.TV, true), "TV override ignores headphones");
        check(!CastPolicy.shouldRouteAudioToTv(CastPolicy.AudioRoute.HANDHELD, false), "handheld override mutes TV");

        eq(CastPolicy.audioRouteSummary(CastPolicy.AudioRoute.AUTO, false), "auto->tv", "summary auto->tv");
        eq(CastPolicy.audioRouteSummary(CastPolicy.AudioRoute.AUTO, true), "auto->handheld", "summary auto->handheld");
        eq(CastPolicy.audioRouteSummary(CastPolicy.AudioRoute.TV, true), "tv->tv", "summary tv->tv");
        eq(CastPolicy.audioRouteSummary(CastPolicy.AudioRoute.HANDHELD, false), "handheld->handheld", "summary hh->hh");
        check(CastPolicy.audioRouteSubtitle(CastPolicy.AudioRoute.AUTO, true).contains("muted"), "auto+hp subtitle");
        check(CastPolicy.audioRouteSubtitle(CastPolicy.AudioRoute.TV, true).contains("TV"), "tv subtitle");
        check(CastPolicy.audioRouteSubtitle(CastPolicy.AudioRoute.HANDHELD, false).contains("handheld"), "hh subtitle");

        // BitrateGovernor: MK8D-style 75 Mbps spike on 40 Mbps Max preset -> fast attack, 50% floor
        CastPolicy.BitrateGovernor gov = new CastPolicy.BitrateGovernor(40_000_000);
        long tNs = 1_000_000_000L;
        int frameBytes75M = 156_250; // ~75 Mbps at 60 fps
        int firstCut = -1;
        for (int i = 0; i < 40; i++) {
            tNs += 16_666_667L;
            int out = gov.onFrame(tNs, frameBytes75M, false, false);
            if (firstCut < 0 && out > 0) firstCut = out;
        }
        check(firstCut > 0 && firstCut < 40_000_000, "governor attacks 75 Mbps spike: " + firstCut);
        check(gov.appliedBps() >= 20_000_000 && gov.appliedBps() < 40_000_000,
                "governor respects 50% floor (20 Mbps): " + gov.appliedBps());
        check(gov.isThrottled(), "governor reports throttled");

        // Slow release: hold below 0.85x target for 1.5s+ -> steps back up toward 40 Mbps
        int lowBytes = 20_000; // ~9.6 Mbps at 60 fps
        int prevApplied = gov.appliedBps();
        boolean steppedUp = false;
        for (int i = 0; i < 240; i++) { // 4 s
            tNs += 16_666_667L;
            int out = gov.onFrame(tNs, lowBytes, false, false);
            if (out > prevApplied) {
                steppedUp = true;
                prevApplied = out;
            }
        }
        check(steppedUp, "governor releases upward after sustained low motion");
        check(gov.appliedBps() <= 40_000_000, "governor never exceeds target");

        // Quiet scene never triggers attack
        CastPolicy.BitrateGovernor govQuiet = new CastPolicy.BitrateGovernor(8_000_000);
        long qtNs = 1_000_000_000L;
        for (int i = 0; i < 120; i++) {
            qtNs += 16_666_667L;
            eq(govQuiet.onFrame(qtNs, 6_000, false, false), -1, "quiet 2.9 Mbps never attacks");
        }
        eq(govQuiet.appliedBps(), 8_000_000, "quiet scene stays at target");

        // Sparse/paused 2-frame burst must NOT trigger false attack (window denominator + MIN_FRAMES)
        CastPolicy.BitrateGovernor govSparse = new CastPolicy.BitrateGovernor(20_000_000);
        eq(govSparse.onFrame(1_000_000_000L, 200_000, false, false), -1, "sparse frame 1");
        eq(govSparse.onFrame(1_002_000_000L, 200_000, false, false), -1, "sparse frame 2");
        eq(govSparse.appliedBps(), 20_000_000, "sparse burst does not throttle");

        // Reset restores target and clears state on live preset change
        gov.reset(30_000_000);
        eq(gov.targetBps(), 30_000_000, "reset sets targetBps");
        eq(gov.appliedBps(), 30_000_000, "reset sets appliedBps");
        check(!gov.isDisabled(), "reset clears disabled");

        // Implicit-IDR self-disable guard: 2 unexpected IDRs within 3 frames of governor updates
        CastPolicy.BitrateGovernor govIdr = new CastPolicy.BitrateGovernor(30_000_000);
        long idrNs = 1_000_000_000L;
        int govUpdates = 0;
        int restored = -1;
        for (int i = 0; i < 120 && !govIdr.isDisabled(); i++) {
            idrNs += 16_666_667L;
            int out = govIdr.onFrame(idrNs, 130_000, false, false);
            if (out > 0) {
                govUpdates++;
                // Simulate HAL emitting an unsolicited IDR on the very next frame
                idrNs += 16_666_667L;
                int guardOut = govIdr.onFrame(idrNs, 130_000, true, false);
                if (guardOut > 0) restored = guardOut;
            }
        }
        check(govUpdates >= 2, "governor issued updates before disabling: " + govUpdates);
        check(govIdr.isDisabled(), "governor auto-disables after 2 unexpected IDRs");
        eq(restored, 30_000_000, "governor restores target bps when disabling");
        eq(govIdr.appliedBps(), 30_000_000, "disabled governor stays at target");

        // All-presets contract: every preset in QUALITY_MBPS must stay VBR, have valid geometry/labels,
        // stay untouched on quiet scenes, attack 1.8x spikes within [50%, 100%), and release upward.
        for (int mbps : CastPolicy.QUALITY_MBPS) {
            eq(CastPolicy.sanitizeBitrate(mbps), mbps, "sanitize identity for " + mbps);
            int expW = mbps <= 8 ? 1280 : 1920;
            int expH = mbps <= 8 ? 720 : 1080;
            eq(CastPolicy.streamWidth(mbps), expW, "width for " + mbps);
            eq(CastPolicy.streamHeight(mbps), expH, "height for " + mbps);
            check(!CastPolicy.preferCbr(mbps), "VBR-first for " + mbps);
            check(!CastPolicy.qualityLabel(mbps).isEmpty(), "label for " + mbps);
            check(!CastPolicy.qualityValueLabel(mbps).isEmpty(), "value label for " + mbps);
            check(!CastPolicy.qualitySummary(mbps).isEmpty(), "summary for " + mbps);

            int targetBps = mbps * 1_000_000;
            CastPolicy.BitrateGovernor g = new CastPolicy.BitrateGovernor(targetBps);
            long gNs = 1_000_000_000L;
            int quietBytes = (int) Math.round((targetBps * 0.30) / 8.0 / 60.0);
            for (int i = 0; i < 60; i++) {
                gNs += 16_666_667L;
                eq(g.onFrame(gNs, quietBytes, false, false), -1, "quiet untouched for " + mbps);
            }
            int spikeBytes = (int) Math.round((targetBps * 1.80) / 8.0 / 60.0);
            int cut = -1;
            for (int i = 0; i < 40; i++) {
                gNs += 16_666_667L;
                int out = g.onFrame(gNs, spikeBytes, false, false);
                if (cut < 0 && out > 0) cut = out;
            }
            int floorBps = Math.max(2_000_000, (int) Math.round(targetBps * 0.50));
            check(cut > 0 && cut < targetBps, "spike attack for " + mbps + ": " + cut);
            check(g.appliedBps() >= floorBps && g.appliedBps() < targetBps,
                    "floor bound for " + mbps + ": " + g.appliedBps());
            int prev = g.appliedBps();
            boolean released = false;
            for (int i = 0; i < 210; i++) { // 3.5 s < 0.85x
                gNs += 16_666_667L;
                int out = g.onFrame(gNs, quietBytes, false, false);
                if (out > prev) { released = true; prev = out; }
            }
            check(released, "slow release for " + mbps);
            check(g.appliedBps() <= targetBps, "never exceeds target for " + mbps);
        }

        // 720p-class TV auto-cap policy (0.1.5)
        check(CastPolicy.shouldAutoCap720p(720, 20), "720p TV caps 20 Mbps");
        check(CastPolicy.shouldAutoCap720p(768, 40), "1366x768 TV caps 40 Mbps");
        check(!CastPolicy.shouldAutoCap720p(720, 8), "720p TV already at Low");
        check(!CastPolicy.shouldAutoCap720p(1080, 20), "1080p TV not capped");
        check(!CastPolicy.shouldAutoCap720p(0, 20), "unknown height 0 not capped");
        check(!CastPolicy.shouldAutoCap720p(-1, 20), "unknown height -1 not capped");

        // 0.1.6: highBitrateCaution + PoorQualityBanner auto-clear
        check(CastPolicy.highBitrateCaution(40) != null, "Max 40 Mbps shows caution");
        eq(CastPolicy.highBitrateCaution(30), null, "High 30 Mbps no caution");
        eq(CastPolicy.highBitrateCaution(20), null, "Balanced 20 Mbps no caution");
        eq(CastPolicy.highBitrateCaution(8), null, "Low 8 Mbps no caution");

        CastPolicy.PoorQualityBanner banner = new CastPolicy.PoorQualityBanner();
        check(!banner.isActive(), "banner inactive initially");
        eq(banner.message(40), null, "inactive banner message null");
        banner.onTriggered(10_000L);
        check(banner.isActive(), "banner active after trigger");
        check(banner.message(40).contains("High (1080p, 30 Mbps)"), "banner suggests next lower preset");
        check(banner.message(8).contains("Wi-Fi Smooth"), "banner fallback at Low");
        check(!banner.onCleanSecond(69_000L), "banner stays active at 59s");
        check(banner.isActive(), "still active at 59s");
        check(banner.onCleanSecond(70_000L), "banner clears at 60s");
        check(!banner.isActive(), "inactive after 60s clear");
        banner.onTriggered(80_000L);
        check(!banner.onBitrateChanged(20, 30), "raising bitrate keeps banner");
        check(banner.isActive(), "still active after raise");
        check(banner.onBitrateChanged(40, 20), "lowering bitrate clears banner");
        check(!banner.isActive(), "inactive after lower");
        banner.onTriggered(90_000L);
        banner.reset();
        check(!banner.isActive(), "reset clears banner");

        System.out.println("ok");
    }
}
