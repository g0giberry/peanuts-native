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

        System.out.println("ok");
    }
}
