// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** TvCastTxt on the JVM (no arguments; prints "ok" or throws). */
public final class TvCastTxtJvmTest {
    private static void eq(Object got, Object want, String what) {
        if (got == null ? want != null : !got.equals(want)) {
            throw new AssertionError(what + ": got " + got + ", want " + want);
        }
    }

    private static void throwsIae(Runnable r, String what) {
        try { r.run(); } catch (IllegalArgumentException e) { return; }
        throw new AssertionError(what + ": no IllegalArgumentException");
    }

    private static Map<String, byte[]> wire(String... kv) {
        Map<String, byte[]> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1] == null ? null : kv[i + 1].getBytes(StandardCharsets.UTF_8));
        }
        return m;
    }

    private static Map<String, byte[]> wire(Map<String, String> m) {
        Map<String, byte[]> w = new HashMap<>();
        for (Map.Entry<String, String> e : m.entrySet()) {
            w.put(e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8));
        }
        return w;
    }

    private static InetAddress ip(int a, int b, int c, int d) throws Exception {
        return InetAddress.getByAddress(new byte[] {(byte) a, (byte) b, (byte) c, (byte) d});
    }

    private static String dotted(int a, int b, int c, int d) {
        return a + "." + b + "." + c + "." + d;
    }

    private static String repeat(String s, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(s);
        return b.toString();
    }

    public static void main(String[] args) throws Exception {
        // Encode round-trip
        Map<String, String> m = TvCastTxt.encode("SHIELD Android TV", 5004, 5005, 5006, 1920, 1080, 60, "h264");
        eq(String.join(",", m.keySet()), "v,n,vp,cp,ap,c,w,h,fps,busy", "key order");
        eq(m.get("v"), "1", "v");
        eq(m.get("n"), "SHIELD Android TV", "n");
        eq(m.get("vp"), "5004", "vp");
        eq(m.get("cp"), "5005", "cp");
        eq(m.get("ap"), "5006", "ap");
        eq(m.get("c"), "h264", "c");
        eq(m.get("w"), "1920", "w");
        eq(m.get("h"), "1080", "h");
        eq(m.get("fps"), "60", "fps");
        eq(m.get("busy"), "0", "busy default 0");

        TvCastTxt d = TvCastTxt.decode(wire(m), 5004);
        eq(d != null, true, "decode round-trip");
        eq(d.version, 1, "decoded version");
        eq(d.isCompatible(), true, "compatible");
        eq(d.busy, false, "decoded busy false");
        eq(d.name, "SHIELD Android TV", "decoded name");
        eq(d.videoPort, 5004, "decoded vp");
        eq(d.controlPort, 5005, "decoded cp");
        eq(d.audioPort, 5006, "decoded ap");
        eq(d.supportsHevc(), false, "h264 only");
        eq(d.modeSummary(), "1920x1080@60", "modeSummary");

        Map<String, String> busyMap = TvCastTxt.encode("SHIELD Android TV", 5004, 5005, 5006, 1920, 1080, 60, "h264", true);
        eq(busyMap.get("busy"), "1", "busy encoded 1");
        TvCastTxt busyDecoded = TvCastTxt.decode(wire(busyMap), 5004);
        eq(busyDecoded != null && busyDecoded.busy, true, "busy decoded true");

        // HEVC codec list + case-insensitive DNS-SD keys + SRV port fallback
        TvCastTxt hevc = TvCastTxt.decode(wire("V", "1", "N", "Living Room", "C", "h264,hevc"), 5104);
        eq(hevc != null, true, "case-insensitive decode");
        eq(hevc.videoPort, 5104, "srvPort fallback");
        eq(hevc.controlPort, 5005, "default cp");
        eq(hevc.audioPort, 5006, "default ap");
        eq(hevc.supportsHevc(), true, "supportsHevc");

        // Name sanitization & UTF-8 boundary cutting
        eq(TvCastTxt.encode("  \t\n ", 5004, 5005, 5006, 1920, 1080, 60, null).get("n"), "Peanuts TV", "blank name fallback");
        eq(TvCastTxt.encode("TV\tRoom\n1", 5004, 5005, 5006, 1920, 1080, 60, null).get("n"), "TV Room 1", "control chars");
        eq(TvCastTxt.encode(repeat("a", 31) + "é", 5004, 5005, 5006, 1920, 1080, 60, null).get("n"), repeat("a", 31), "utf-8 cut 2B");
        eq(TvCastTxt.encode(repeat("a", 30) + "😀", 5004, 5005, 5006, 1920, 1080, 60, null).get("n"), repeat("a", 30), "utf-8 cut 4B");

        // Port bounds checks
        throwsIae(() -> TvCastTxt.encode("TV", 0, 5005, 5006, 1920, 1080, 60, "h264"), "vp=0");
        throwsIae(() -> TvCastTxt.encode("TV", 5004, 70000, 5006, 1920, 1080, 60, "h264"), "cp>65535");
        throwsIae(() -> TvCastTxt.encode("TV", 5004, 5005, -1, 1920, 1080, 60, "h264"), "ap<1");

        // Untrusted / malformed decode rejections
        eq(TvCastTxt.decode(null, 5004), null, "null attrs");
        eq(TvCastTxt.decode(wire("v", "1"), 5004), null, "missing name");
        eq(TvCastTxt.decode(wire("n", "TV"), 5004), null, "missing version");
        eq(TvCastTxt.decode(wire("v", "1", "n", "TV", "vp", "0"), 5004), null, "bad vp");
        eq(TvCastTxt.decode(wire("v", "1", "n", "TV"), 0), null, "missing vp and srvPort=0");
        eq(TvCastTxt.decode(wire("v", "1", "n", repeat("x", 33)), 5004), null, "name > 32 bytes");
        Map<String, byte[]> badUtf8 = wire("v", "1", "vp", "5004");
        badUtf8.put("n", new byte[] {(byte) 0xFF, (byte) 0xFE});
        eq(TvCastTxt.decode(badUtf8, 5004), null, "malformed utf-8");

        // Unknown future protocol version preserves version & name
        TvCastTxt future = TvCastTxt.decode(wire("v", "2", "n", "NextTV"), 5004);
        eq(future != null, true, "future version decoded");
        eq(future.version, 2, "future version");
        eq(future.isCompatible(), false, "future version incompatible");
        eq(future.name, "NextTV", "future name");

        // LAN IPv4 filtering
        eq(TvCastTxt.lanHost(ip(192, 168, 4, 20)), dotted(192, 168, 4, 20), "RFC1918 192.168");
        eq(TvCastTxt.lanHost(ip(10, 0, 0, 5)), dotted(10, 0, 0, 5), "RFC1918 10.x");
        eq(TvCastTxt.lanHost(ip(169, 254, 1, 2)), dotted(169, 254, 1, 2), "link-local");
        eq(TvCastTxt.lanHost(ip(8, 8, 8, 8)), null, "public IPv4 rejected");
        eq(TvCastTxt.lanHost(InetAddress.getByName("fe80::1")), null, "IPv6 rejected");
        eq(TvCastTxt.lanHost(null), null, "null addr rejected");

        // Multicast lock gating
        eq(TvCastTxt.needsMulticastLock(30, 0), true, "API 30 needs lock");
        eq(TvCastTxt.needsMulticastLock(31, 0), true, "API 31 needs lock");
        eq(TvCastTxt.needsMulticastLock(33, 6), true, "API 33 ext 6 needs lock");
        eq(TvCastTxt.needsMulticastLock(33, 7), false, "API 33 ext 7 no lock");
        eq(TvCastTxt.needsMulticastLock(35, 14), false, "API 35 no lock");

        // Manual target parsing
        String lan = dotted(192, 168, 4, 20);
        TvCastTxt.Target t1 = TvCastTxt.parseManualTarget(" " + lan + " ");
        eq(t1 != null && t1.host.equals(lan) && t1.port == 5004, true, "host default port");
        TvCastTxt.Target t2 = TvCastTxt.parseManualTarget(lan + ":5100");
        eq(t2 != null && t2.host.equals(lan) && t2.port == 5100, true, "host explicit port");
        eq(TvCastTxt.parseManualTarget(""), null, "empty target");
        eq(TvCastTxt.parseManualTarget(":5004"), null, "missing host");
        eq(TvCastTxt.parseManualTarget(lan + ":99999"), null, "port out of range");
        eq(TvCastTxt.parseManualTarget(lan + "/bad"), null, "slash rejected");

        System.out.println("ok");
    }
}
