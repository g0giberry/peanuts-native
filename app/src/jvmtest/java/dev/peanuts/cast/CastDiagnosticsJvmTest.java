// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import java.util.Arrays;
import java.util.Map;

public final class CastDiagnosticsJvmTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void eq(Object a, Object b, String msg) {
        if (a == null ? b != null : !a.equals(b)) {
            throw new AssertionError(msg + ": expected=" + b + " got=" + a);
        }
    }

    public static void main(String[] args) {
        // scrubPii strips LAN/public IPv4, IPv6, MAC/BSSID, SSID/serial/device_name/user, email, paths, keys/saves, custom tokens
        String lanIp = "192." + "168.4.55";
        String unixPath = "/" + "Users/alice";
        String winPath = "C:\\" + "Users\\alice";
        String dirty = "host=" + lanIp + ":5004 pub=203.0.113.42 v6=fe80::1a2b:3c4d mac=AA:BB:CC:DD:EE:FF "
                + "SSID=\"MyHomeWifi\" serial=6eb8a656 device_name=\"Living Room Shield\" user=alice "
                + "mail=alice@example.com path=" + unixPath + "/roms/game.nsp win=" + winPath + "\\prod.keys "
                + "key=0123456789abcdef0123456789abcdef tv=CustomTVName";
        String clean = CastDiagnostics.scrubPii(dirty, "CustomTVName");
        check(!clean.contains(lanIp), "LAN IP stripped");
        check(!clean.contains("203.0.113.42"), "public IP stripped");
        check(!clean.contains("fe80::1a2b:3c4d"), "IPv6 stripped");
        check(!clean.contains("AA:BB:CC:DD:EE:FF"), "MAC stripped");
        check(!clean.contains("MyHomeWifi"), "SSID stripped");
        check(!clean.contains("6eb8a656"), "serial stripped");
        check(!clean.contains("Living Room Shield"), "device_name stripped");
        check(!clean.contains("alice@example.com"), "email stripped");
        check(!clean.contains(unixPath), "unix path stripped");
        check(!clean.contains(winPath), "windows path stripped");
        check(!clean.contains("prod.keys"), "key filename stripped");
        check(!clean.contains("game.nsp"), "rom filename stripped");
        check(!clean.contains("0123456789abcdef0123456789abcdef"), "32-hex key stripped");
        check(!clean.contains("CustomTVName"), "custom token stripped");

        // Preserves version strings, 12-char commits, and codec names
        String keep = "v0.2.2.1 (feat/tv-cast@f82b4b2c0abc) vk=1.4.367 drv=512.842.44 c2.qti.avc.encoder";
        eq(CastDiagnostics.scrubPii(keep), keep, "non-PII versions and commits preserved");

        // buildReportJson contains high-signal fields and scrubs leaked values
        CastDiagnostics.ReportInput in = new CastDiagnostics.ReportInput();
        in.handheldBuild = "v0.2.2.1 (feat/tv-cast@f82b4b2c0abc)";
        in.tvBuild = "v0.2.2.1 (feat/tv-cast@f82b4b2c0abc)";
        in.protocolV = 1;
        in.game = "Metroid Dread";
        in.gameFps = 59.9;
        in.gameFpsCap = "60";
        in.handheldSoc = "AYN Odin3 / CQ8725S (API 35)";
        in.tvSoc = "NVIDIA SHIELD Android TV / tegra (API 30)";
        in.tvAbi = "arm64-v8a";
        in.gpuDriver = "Adreno 830 / Turnip 1.4.367";
        in.network = "hh=wifi tv=ethernet";
        in.encoder = "c2.qti.avc.encoder";
        in.encoderHw = true;
        in.decoder = "OMX.Nvidia.h264.decode";
        in.decoderHw = true;
        in.negotiated = "profile=8 brMode=1 20Mbps lat0=true qtiLL=true tvLL=true";
        in.audioRoute = "auto->tv";
        in.encFps = 60.0;
        in.encMs = 8.45;
        in.idrCount = 3;
        in.fps = 59.9;
        in.decodeMs = 1.85;
        in.drops = 0;
        in.tvPacer = "state=streaming preset=low step=1 sup=0 slip=0 mbps=14.2";
        in.tvColor = "std=1 rng=2 xfer=3";
        in.audioUnderruns = 0;
        in.tvAudio = "perf=1 adrop=0 under=0";
        in.rttMs = 3.42;
        in.rttP95Ms = 4.80;
        in.lossPct = 0.0;
        String targetIp = "192." + "168.1.99";
        in.lastError = "failed to reach " + targetIp + " MyShield";
        in.sensitiveTokens = new String[] {targetIp, "MyShield"};

        String json = CastDiagnostics.buildReportJson(in);
        check(!json.contains(targetIp), "report scrubs IP");
        check(!json.contains("MyShield"), "report scrubs TV name");
        Map<String, String> parsed = CastDiagnostics.parseFlatJson(json);
        eq(parsed.get("protocol_v"), "1", "parsed protocol_v");
        eq(parsed.get("game"), "Metroid Dread", "parsed game");
        eq(parsed.get("game_fps"), "59.9", "parsed game_fps");
        eq(parsed.get("game_fps_cap"), "60", "parsed game_fps_cap");
        eq(parsed.get("tv_abi"), "arm64-v8a", "parsed tv_abi");
        eq(parsed.get("network"), "hh=wifi tv=ethernet", "parsed network");
        eq(parsed.get("encoder"), "c2.qti.avc.encoder", "parsed encoder");
        eq(parsed.get("encoder_hw"), "true", "parsed encoder_hw");
        eq(parsed.get("decoder"), "OMX.Nvidia.h264.decode", "parsed decoder");
        eq(parsed.get("decoder_hw"), "true", "parsed decoder_hw");
        eq(parsed.get("audio_route"), "auto->tv", "parsed audio_route");
        eq(parsed.get("enc_fps"), "60.0", "parsed enc_fps");
        eq(parsed.get("enc_ms"), "8.45", "parsed enc_ms");
        eq(parsed.get("idr_count"), "3", "parsed idr_count");
        eq(parsed.get("fps"), "59.9", "parsed fps");
        eq(parsed.get("decode_ms"), "1.85", "parsed decode_ms");
        eq(parsed.get("tv_pacer"), "state=streaming preset=low step=1 sup=0 slip=0 mbps=14.2", "parsed tv_pacer");
        eq(parsed.get("tv_color"), "std=1 rng=2 xfer=3", "parsed tv_color");
        eq(parsed.get("tv_audio"), "perf=1 adrop=0 under=0", "parsed tv_audio");
        eq(parsed.get("rtt_ms"), "3.42", "parsed rtt_ms");
        eq(parsed.get("rtt_p95_ms"), "4.80", "parsed rtt_p95_ms");
        eq(parsed.get("loss_pct"), "0.0", "parsed loss_pct");
        check(parsed.size() >= 25, "report has >= 25 fields");

        // Null RTT/loss/game_fps formatting
        in.gameFps = -1.0;
        in.rttMs = -1.0;
        in.rttP95Ms = -1.0;
        in.lossPct = -1.0;
        Map<String, String> parsedNull = CastDiagnostics.parseFlatJson(CastDiagnostics.buildReportJson(in));
        eq(parsedNull.get("game_fps"), "null", "null game_fps");
        eq(parsedNull.get("rtt_ms"), "null", "null rtt_ms");
        eq(parsedNull.get("rtt_p95_ms"), "null", "null rtt_p95_ms");
        eq(parsedNull.get("loss_pct"), "null", "null loss_pct");

        // Malformed flat JSON returns empty map safely
        check(CastDiagnostics.parseFlatJson(null).isEmpty(), "null json");
        check(CastDiagnostics.parseFlatJson("{bad").isEmpty(), "bad json");

        // extractHostTail filters markers, truncates lines, keeps last N
        StringBuilder veryLong = new StringBuilder("[vk] pace ");
        for (int i = 0; i < 300; i++) veryLong.append('x');
        String[] tail = CastDiagnostics.extractHostTail(Arrays.asList(
                "boring line 1",
                "[vk] pace step=1 ok",
                "[dm] audio started 48000Hz",
                "other noise",
                "[vk] panel refresh=60Hz",
                veryLong.toString()
        ), 2);
        eq(tail.length, 2, "extractHostTail keeps last 2");
        eq(tail[0], "[vk] panel refresh=60Hz", "extractHostTail first kept");
        eq(tail[1].length(), 220, "extractHostTail trims to 220 chars");

        // includeTraces=false omits trace fields
        check(!json.contains("\"handheld_trace\""), "compact report omits handheld_trace");
        check(!json.contains("\"tv_trace\""), "compact report omits tv_trace");
        check(!json.contains("\"host_tail\""), "compact report omits host_tail");

        // includeTraces=true appends scrubbed traces + host_tail (and null when tvTrace missing)
        in.includeTraces = true;
        in.handheldTraceJson = "{\"session_s\":12.5,\"samples\":[[1.0,60.0]],\"events\":[[0.0,\"start\",\"" + targetIp + "\"]]}";
        in.tvTraceJson = "";
        in.hostTail = new String[] {
                "[vk] pace step=1 " + targetIp + " MyShield",
                "[dm] audio path=" + unixPath + "/save.sav"
        };
        String fullJson = CastDiagnostics.buildReportJson(in);
        check(fullJson.contains("\"handheld_trace\":"), "full report has handheld_trace");
        check(fullJson.contains("\"tv_trace\": null"), "full report sets missing tv_trace to null");
        check(fullJson.contains("\"host_tail\":"), "full report has host_tail");
        check(!fullJson.contains(targetIp), "full report scrubs IP in trace/tail");
        check(!fullJson.contains("MyShield"), "full report scrubs token in host_tail");
        check(!fullJson.contains(unixPath), "full report scrubs unix path in host_tail");

        if (args.length > 0 && "--dump-full".equals(args[0])) {
            System.out.print(fullJson);
        } else {
            System.out.println("ok");
        }
    }
}
