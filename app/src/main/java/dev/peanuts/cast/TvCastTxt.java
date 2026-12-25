// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Peanuts TV Cast: DNS-SD TXT record contract ({@code _peanuts-tv._udp}) advertised by {@code tv-app}
 * and parsed by {@link TvCastBrowser}. Plain Java (no Android classes) so {@code TvCastTxtJvmTest}
 * runs directly on the JVM.
 *
 * <pre>
 * type  _peanuts-tv._udp         name  PeanutsTV-&lt;8 hex&gt;          port  video UDP port (default 5004)
 * v=1                            TV Cast protocol version
 * n=&lt;UTF-8, 1..32 bytes&gt;         receiver display name (e.g. SHIELD Android TV)
 * vp=&lt;1..65535&gt;                  video UDP port (default 5004)
 * cp=&lt;1..65535&gt;                  control/IDR UDP port (default 5005)
 * ap=&lt;1..65535&gt;                  audio PCM16 UDP port (default 5006)
 * c=&lt;codecs&gt;                     comma-separated supported codecs (e.g. h264 or h264,hevc)
 * w=&lt;width&gt;                      preferred video width (default 1920)
 * h=&lt;height&gt;                     preferred video height (default 1080)
 * fps=&lt;hz&gt;                       preferred refresh rate (default 60)
 * busy=&lt;0|1&gt;                     1 when a handheld session is active
 * </pre>
 */
public final class TvCastTxt {
    public static final String TYPE = "_peanuts-tv._udp";
    public static final int VERSION = CastProtocol.PROTOCOL_VERSION;
    public static final int DEFAULT_VIDEO_PORT = 5004;
    public static final int DEFAULT_CONTROL_PORT = 5005;
    public static final int DEFAULT_AUDIO_PORT = 5006;
    public static final int NAME_MAX = 32;

    public final int version;
    public final String name;
    public final int videoPort;
    public final int controlPort;
    public final int audioPort;
    public final String codecs;
    public final int width;
    public final int height;
    public final int fps;
    public final boolean busy;

    private TvCastTxt(int version, String name, int videoPort, int controlPort, int audioPort,
                      String codecs, int width, int height, int fps, boolean busy) {
        this.version = version;
        this.name = name;
        this.videoPort = videoPort;
        this.controlPort = controlPort;
        this.audioPort = audioPort;
        this.codecs = codecs;
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.busy = busy;
    }

    public boolean isCompatible() {
        return version == VERSION;
    }

    public boolean supportsHevc() {
        if (codecs == null) return false;
        for (String part : codecs.split(",")) {
            if ("hevc".equalsIgnoreCase(part.trim())) return true;
        }
        return false;
    }

    public String modeSummary() {
        return width + "x" + height + "@" + fps;
    }

    public static String newServiceName() {
        return String.format(Locale.ROOT, "PeanutsTV-%08x", new SecureRandom().nextInt());
    }

    /** Encodes TXT key/value strings for NSD registration. */
    public static Map<String, String> encode(String receiverName, int videoPort, int controlPort,
                                             int audioPort, int width, int height, int fps, String codecs) {
        return encode(receiverName, videoPort, controlPort, audioPort, width, height, fps, codecs, false);
    }

    /** Encodes TXT key/value strings for NSD registration, including active session busy state. */
    public static Map<String, String> encode(String receiverName, int videoPort, int controlPort,
                                             int audioPort, int width, int height, int fps, String codecs,
                                             boolean busy) {
        String safeName = cut(clean(receiverName == null ? "" : receiverName).trim(), NAME_MAX);
        if (safeName.isEmpty()) safeName = "Peanuts TV";
        if (videoPort < 1 || videoPort > 65535) throw new IllegalArgumentException("bad video port: " + videoPort);
        if (controlPort < 1 || controlPort > 65535) throw new IllegalArgumentException("bad control port: " + controlPort);
        if (audioPort < 1 || audioPort > 65535) throw new IllegalArgumentException("bad audio port: " + audioPort);
        int w = width > 0 && width <= 7680 ? width : 1920;
        int h = height > 0 && height <= 4320 ? height : 1080;
        int r = fps > 0 && fps <= 240 ? fps : 60;
        String safeCodecs = sanitizeCodecs(codecs);
        Map<String, String> m = new LinkedHashMap<>();
        m.put("v", String.valueOf(VERSION));
        m.put("n", safeName);
        m.put("vp", String.valueOf(videoPort));
        m.put("cp", String.valueOf(controlPort));
        m.put("ap", String.valueOf(audioPort));
        m.put("c", safeCodecs);
        m.put("w", String.valueOf(w));
        m.put("h", String.valueOf(h));
        m.put("fps", String.valueOf(r));
        m.put("busy", busy ? "1" : "0");
        return m;
    }

    /**
     * Decodes untrusted DNS-SD TXT attributes (with SRV {@code srvPort} fallback for {@code vp}).
     * Returns {@code null} when the record is malformed or missing required fields.
     */
    public static TvCastTxt decode(Map<String, byte[]> attrs, int srvPort) {
        if (attrs == null) return null;
        Map<String, String> a = new HashMap<>();
        for (Map.Entry<String, byte[]> e : attrs.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            String v = utf8(e.getValue());
            if (v != null) a.put(e.getKey().toLowerCase(Locale.ROOT), v);
        }
        int version = number(a.get("v"), 1, 9999);
        String name = validName(a.get("n"));
        if (version < 0 || name == null) return null;
        int vp = a.containsKey("vp") ? number(a.get("vp"), 1, 65535)
                : (srvPort >= 1 && srvPort <= 65535 ? srvPort : -1);
        String busyRaw = a.get("busy");
        boolean busy = "1".equals(busyRaw) || "true".equalsIgnoreCase(busyRaw);
        if (version != VERSION) {
            return new TvCastTxt(version, name, vp > 0 ? vp : DEFAULT_VIDEO_PORT,
                    DEFAULT_CONTROL_PORT, DEFAULT_AUDIO_PORT, "h264", 1920, 1080, 60, busy);
        }
        if (vp < 0) return null;
        int cp = a.containsKey("cp") ? number(a.get("cp"), 1, 65535) : DEFAULT_CONTROL_PORT;
        int ap = a.containsKey("ap") ? number(a.get("ap"), 1, 65535) : DEFAULT_AUDIO_PORT;
        if (cp < 0 || ap < 0) return null;
        int w = optNumber(a.get("w"), 320, 7680, 1920);
        int h = optNumber(a.get("h"), 240, 4320, 1080);
        int fps = optNumber(a.get("fps"), 24, 240, 60);
        String codecs = sanitizeCodecs(a.get("c"));
        return new TvCastTxt(version, name, vp, cp, ap, codecs, w, h, fps, busy);
    }

    /** Parsed manual host[:port] entry. */
    public static final class Target {
        public final String host;
        public final int port;

        Target(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    /** Parses a manual target specification ("host" or "host:port"), returning null if invalid. */
    public static Target parseManualTarget(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 255) return null;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch <= 0x20 || ch == 0x7F || ch == '/' || ch == '\\') return null;
        }
        int port = DEFAULT_VIDEO_PORT;
        int colon = s.lastIndexOf(':');
        if (colon == 0) return null;
        if (colon > 0) {
            int p = number(s.substring(colon + 1), 1, 65535);
            if (p < 0) return null;
            port = p;
            s = s.substring(0, colon);
        }
        if (s.isEmpty() || s.indexOf(':') >= 0) return null;
        return new Target(s, port);
    }

    /** Whether NSD needs a Wi-Fi MulticastLock (Android 12, and Android 13 before T ext 7). */
    public static boolean needsMulticastLock(int sdk, int tExtension) {
        return sdk < 33 || tExtension < 7;
    }

    /** LAN-scoped IPv4 address string, or null for IPv6 / public / non-LAN addresses. */
    public static String lanHost(InetAddress a) {
        if (!(a instanceof Inet4Address)) return null;
        return a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()
                ? a.getHostAddress() : null;
    }

    static String clean(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            b.append(ch < 0x20 || ch == 0x7F ? ' ' : ch);
        }
        return b.toString();
    }

    static String cut(String s, int maxBytes) {
        int bytes = 0, i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int n = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + n > maxBytes) break;
            bytes += n;
            i += Character.charCount(cp);
        }
        return s.substring(0, i);
    }

    private static String sanitizeCodecs(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "h264";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return lower.matches("[a-z0-9]{2,8}(,[a-z0-9]{2,8}){0,3}") ? lower : "h264";
    }

    private static String utf8(byte[] b) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static String validName(String s) {
        if (s == null || s.getBytes(StandardCharsets.UTF_8).length > NAME_MAX) return null;
        String n = clean(s).trim();
        return n.isEmpty() ? null : n;
    }

    private static int number(String s, int lo, int hi) {
        if (s == null || !s.matches("[0-9]{1,5}")) return -1;
        int v = Integer.parseInt(s);
        return v < lo || v > hi ? -1 : v;
    }

    private static int optNumber(String s, int lo, int hi, int def) {
        if (s == null) return def;
        int v = number(s, lo, hi);
        return v < 0 ? def : v;
    }
}
