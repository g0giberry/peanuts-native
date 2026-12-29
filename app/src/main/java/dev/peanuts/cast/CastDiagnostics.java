// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java {@code PNST} diagnostics JSON formatter, flat JSON parser, and PII scrubber.
 * Contains no Android dependencies so JVM tests can verify scrubbing and schema directly.
 */
public final class CastDiagnostics {
    private static final String REDACTED = "<redacted>";

    private static final Pattern KV_SECRET = Pattern.compile(
            "(?i)\\b(ssid|bssid|serial|serialno|ro\\.serialno|device_name|username|user)\\s*([:=])\\s*(\"[^\"]*\"|'[^']*'|[^\\s,;}]+)");
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern MAC = Pattern.compile(
            "(?i)\\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\\b");
    private static final Pattern IPV4_PRIVATE = Pattern.compile(
            "\\b(?:10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|192\\.168\\.\\d{1,3}\\.\\d{1,3}|172\\.(?:1[6-9]|2\\d|3[01])\\.\\d{1,3}\\.\\d{1,3}|169\\.254\\.\\d{1,3}\\.\\d{1,3}|100\\.(?:6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\.\\d{1,3}\\.\\d{1,3}|127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})\\b");
    private static final Pattern IPV4_WITH_PORT = Pattern.compile(
            "\\b[1-9]\\d{0,2}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}:\\d{1,5}\\b");
    private static final Pattern IPV4_GENERIC = Pattern.compile(
            "(?<![vV@\\d.])(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]\\d?)\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.(?:25[0-5]|2[0-4]\\d|1?\\d?\\d)(?![\\d.])");
    private static final Pattern IPV6_DOUBLE_COLON = Pattern.compile(
            "(?i)(?<![0-9a-z:])(?:[0-9a-f]{1,4}:){0,6}[0-9a-f]{0,4}::[0-9a-f:]{0,39}(?![0-9a-z:])");
    private static final Pattern IPV6_FULL = Pattern.compile(
            "(?i)(?<![0-9a-z:])(?:[0-9a-f]{1,4}:){3,7}[0-9a-f]{1,4}(?![0-9a-z:])");
    private static final Pattern UNIX_PATH = Pattern.compile(
            "(?:/(?:Users|home|sdcard|storage|data|mnt|Volumes)/[^\\s\"',;)]+)");
    private static final Pattern WIN_PATH = Pattern.compile(
            "\\b[A-Za-z]:\\\\[^\\s\"',;)]+");
    private static final Pattern SENSITIVE_FILE = Pattern.compile(
            "(?i)\\b[\\w.-]+\\.(?:keys|nsp|xci|nup|nca|nro|save|sav)\\b");
    private static final Pattern LONG_HEX = Pattern.compile(
            "(?i)\\b[0-9a-f]{32,}\\b");

    public static final class ReportInput {
        public String handheldBuild = "";
        public String tvBuild = "";
        public int protocolV = CastProtocol.PROTOCOL_VERSION;
        public String game = "";
        public double gameFps = -1.0;
        public String gameFpsCap = "";
        public String handheldSoc = "";
        public String tvSoc = "";
        public String tvAbi = "";
        public String tvGpu = "";
        public String gpuDriver = "";
        public String network = "";
        public String encoder = "";
        public boolean encoderHw;
        public String decoder = "";
        public boolean decoderHw;
        public String negotiated = "";
        public String audioRoute = "";
        public double encFps;
        public double encMs;
        public int idrCount;
        public long txDrops;
        public double fps;
        public double decodeMs;
        public long drops;
        public long netDrops = -1L;
        public long decDrops = -1L;
        public String tvPacer = "";
        public String tvColor = "";
        public int audioUnderruns;
        public String tvAudio = "";
        public double rttMs = -1.0;
        public double rttP95Ms = -1.0;
        public double lossPct = -1.0;
        public String lastError = "";
        public String[] sensitiveTokens = new String[0];
        public String[] nameTokens = new String[0];
        public boolean includeTraces;
        public String handheldTraceJson = "";
        public String tvTraceJson = "";
        public String[] hostTail = new String[0];
    }

    private CastDiagnostics() {}

    /**
     * Strips LAN/public IPv4, IPv6, MAC/BSSID, SSID/serial/device_name/user key-values, emails,
     * local paths, key/save/ROM filenames, 32+ hex secrets, and caller-supplied private tokens.
     */
    public static String scrubPii(String raw, String... sensitiveTokens) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw;
        if (sensitiveTokens != null) {
            for (String tok : sensitiveTokens) {
                if (tok == null) continue;
                String trimmed = tok.trim();
                if (trimmed.length() < 3) continue;
                s = Pattern.compile(Pattern.quote(trimmed), Pattern.CASE_INSENSITIVE)
                        .matcher(s)
                        .replaceAll(Matcher.quoteReplacement(REDACTED));
            }
        }
        s = KV_SECRET.matcher(s).replaceAll("$1$2" + REDACTED);
        s = EMAIL.matcher(s).replaceAll(REDACTED);
        s = MAC.matcher(s).replaceAll(REDACTED);
        s = IPV4_PRIVATE.matcher(s).replaceAll(REDACTED);
        s = IPV4_WITH_PORT.matcher(s).replaceAll(REDACTED);
        s = IPV4_GENERIC.matcher(s).replaceAll(REDACTED);
        s = IPV6_DOUBLE_COLON.matcher(s).replaceAll(REDACTED);
        s = IPV6_FULL.matcher(s).replaceAll(REDACTED);
        s = UNIX_PATH.matcher(s).replaceAll(REDACTED);
        s = WIN_PATH.matcher(s).replaceAll(REDACTED);
        s = SENSITIVE_FILE.matcher(s).replaceAll(REDACTED);
        s = LONG_HEX.matcher(s).replaceAll(REDACTED);
        return s;
    }

    /** Returns true when a Wi-Fi frequency in MHz falls in the 2.4 GHz band. */
    public static boolean isWifi24Ghz(int freqMhz) {
        return freqMhz >= 2400 && freqMhz <= 2500;
    }

    /**
     * Formats non-location Wi-Fi RF link telemetry for diagnostics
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

    private static String[] mergeTokens(String[] a, String[] b) {
        int la = a == null ? 0 : a.length;
        int lb = b == null ? 0 : b.length;
        if (la == 0) return b == null ? new String[0] : b;
        if (lb == 0) return a;
        String[] out = new String[la + lb];
        System.arraycopy(a, 0, out, 0, la);
        System.arraycopy(b, 0, out, la, lb);
        return out;
    }

    /** Formats a scrubbed, deterministic, pretty-printed JSON diagnostics report. */
    public static String buildReportJson(ReportInput in) {
        ReportInput r = in == null ? new ReportInput() : in;
        String[] tokens = r.sensitiveTokens;
        String[] freeTextTokens = mergeTokens(r.sensitiveTokens, r.nameTokens);
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n");
        appendString(sb, "handheld_build", sanitizeBuild(r.handheldBuild, tokens), true);
        appendString(sb, "tv_build", sanitizeBuild(r.tvBuild, tokens), true);
        appendInt(sb, "protocol_v", r.protocolV, true);
        appendString(sb, "game", scrubPii(r.game, tokens), true);
        appendNullableNumber(sb, "game_fps", r.gameFps, 1, true);
        appendString(sb, "game_fps_cap", scrubPii(r.gameFpsCap, tokens), true);
        appendString(sb, "handheld_soc", scrubPii(r.handheldSoc, tokens), true);
        appendString(sb, "tv_soc", scrubPii(r.tvSoc, tokens), true);
        appendString(sb, "tv_abi", scrubPii(r.tvAbi, tokens), true);
        appendString(sb, "tv_gpu", scrubPii(r.tvGpu, tokens), true);
        appendString(sb, "gpu_driver", scrubPii(r.gpuDriver, tokens), true);
        appendString(sb, "network", scrubPii(r.network, tokens), true);
        appendString(sb, "encoder", scrubPii(r.encoder, tokens), true);
        appendBool(sb, "encoder_hw", r.encoderHw, true);
        appendString(sb, "decoder", scrubPii(r.decoder, tokens), true);
        appendBool(sb, "decoder_hw", r.decoderHw, true);
        appendString(sb, "negotiated", scrubPii(r.negotiated, tokens), true);
        appendString(sb, "audio_route", scrubPii(r.audioRoute, tokens), true);
        appendNumber(sb, "enc_fps", r.encFps, 1, true);
        appendNumber(sb, "enc_ms", r.encMs, 2, true);
        appendInt(sb, "idr_count", Math.max(0, r.idrCount), true);
        appendLong(sb, "tx_drops", Math.max(0L, r.txDrops), true);
        appendNumber(sb, "fps", r.fps, 1, true);
        appendNumber(sb, "decode_ms", r.decodeMs, 2, true);
        appendLong(sb, "drops", Math.max(0L, r.drops), true);
        if (r.netDrops >= 0L) appendLong(sb, "net_drops", r.netDrops, true);
        if (r.decDrops >= 0L) appendLong(sb, "dec_drops", r.decDrops, true);
        appendString(sb, "tv_pacer", scrubPii(r.tvPacer, tokens), true);
        appendString(sb, "tv_color", scrubPii(r.tvColor, tokens), true);
        appendInt(sb, "audio_underruns", Math.max(0, r.audioUnderruns), true);
        appendString(sb, "tv_audio", scrubPii(r.tvAudio, tokens), true);
        appendNullableNumber(sb, "rtt_ms", r.rttMs, 2, true);
        appendNullableNumber(sb, "rtt_p95_ms", r.rttP95Ms, 2, true);
        appendNullableNumber(sb, "loss_pct", r.lossPct, 1, true);
        appendString(sb, "last_error", scrubPii(r.lastError, freeTextTokens), r.includeTraces);
        if (r.includeTraces) {
            appendRawJsonOrNull(sb, "handheld_trace", r.handheldTraceJson, tokens, true);
            appendRawJsonOrNull(sb, "tv_trace", r.tvTraceJson, tokens, true);
            appendStringArray(sb, "host_tail", r.hostTail, freeTextTokens, false);
        }
        sb.append("}\n");
        return sb.toString();
    }

    private static final String[] HOST_TAIL_MARKERS = {
            "[vk] pace",
            "[vk] panel",
            "[vk] cast",
            "[vk] swapchain",
            "[dm] audio",
            "cast_audio",
            "TvCastSpike",
            "[RED]"
    };
    private static final int HOST_TAIL_MAX_LINE_LEN = 220;

    /**
     * Filters relevant streaming/pacing/audio lines from a game host log tail, keeping the last
     * {@code maxLines} matches trimmed to {@link #HOST_TAIL_MAX_LINE_LEN} characters.
     */
    public static String[] extractHostTail(List<String> lines, int maxLines) {
        if (lines == null || lines.isEmpty() || maxLines <= 0) return new String[0];
        List<String> matched = new ArrayList<>();
        for (String line : lines) {
            if (line == null || line.isEmpty()) continue;
            boolean hit = false;
            for (String m : HOST_TAIL_MARKERS) {
                if (line.contains(m)) {
                    hit = true;
                    break;
                }
            }
            if (!hit) continue;
            String trimmed = line.replace('\r', ' ').replace('\n', ' ').trim();
            if (trimmed.length() > HOST_TAIL_MAX_LINE_LEN) {
                trimmed = trimmed.substring(0, HOST_TAIL_MAX_LINE_LEN);
            }
            matched.add(trimmed);
        }
        if (matched.isEmpty()) return new String[0];
        int start = Math.max(0, matched.size() - maxLines);
        return matched.subList(start, matched.size()).toArray(new String[0]);
    }

    /** Escapes a string safely for embedding inside JSON double quotes. */
    public static String jsonEscape(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }

    /**
     * Parses a flat JSON object ({@code {"key":"val","num":1.5,"flag":true}}) into string values.
     * Returns an empty map on null, blank, or malformed input.
     */
    public static Map<String, String> parseFlatJson(String json) {
        Map<String, String> out = new LinkedHashMap<>();
        if (json == null) return out;
        int n = json.length();
        int i = skipWs(json, 0);
        if (i >= n || json.charAt(i) != '{') return out;
        i = skipWs(json, i + 1);
        if (i < n && json.charAt(i) == '}') return out;
        while (i < n) {
            if (json.charAt(i) != '"') return new LinkedHashMap<>();
            StringBuilder key = new StringBuilder();
            i = readJsonString(json, i, key);
            if (i < 0) return new LinkedHashMap<>();
            i = skipWs(json, i);
            if (i >= n || json.charAt(i) != ':') return new LinkedHashMap<>();
            i = skipWs(json, i + 1);
            if (i >= n) return new LinkedHashMap<>();
            String value;
            if (json.charAt(i) == '"') {
                StringBuilder val = new StringBuilder();
                i = readJsonString(json, i, val);
                if (i < 0) return new LinkedHashMap<>();
                value = val.toString();
            } else {
                int start = i;
                while (i < n) {
                    char ch = json.charAt(i);
                    if (ch == ',' || ch == '}' || Character.isWhitespace(ch)) break;
                    i++;
                }
                value = json.substring(start, i);
                if (value.isEmpty()) return new LinkedHashMap<>();
            }
            out.put(key.toString(), value);
            i = skipWs(json, i);
            if (i >= n) return new LinkedHashMap<>();
            char sep = json.charAt(i);
            if (sep == '}') return out;
            if (sep != ',') return new LinkedHashMap<>();
            i = skipWs(json, i + 1);
        }
        return new LinkedHashMap<>();
    }

    private static String sanitizeBuild(String raw, String[] tokens) {
        if (raw == null || raw.isEmpty()) return "";
        String cleaned = raw.replaceAll("[\\r\\n\\t]+", " ").trim();
        return scrubPii(cleaned, tokens);
    }

    private static int skipWs(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    private static int readJsonString(String s, int quotePos, StringBuilder out) {
        int i = quotePos + 1;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') return i;
            if (c == '\\') {
                if (i >= s.length()) return -1;
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"': out.append('"'); break;
                    case '\\': out.append('\\'); break;
                    case '/': out.append('/'); break;
                    case 'b': out.append('\b'); break;
                    case 'f': out.append('\f'); break;
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case 'u':
                        if (i + 4 > s.length()) return -1;
                        try {
                            out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        } catch (NumberFormatException e) {
                            return -1;
                        }
                        i += 4;
                        break;
                    default:
                        return -1;
                }
            } else {
                out.append(c);
            }
        }
        return -1;
    }

    private static void appendString(StringBuilder sb, String key, String value, boolean comma) {
        sb.append("  \"").append(key).append("\": \"").append(jsonEscape(value)).append('"');
        sb.append(comma ? ",\n" : "\n");
    }

    private static void appendInt(StringBuilder sb, String key, int value, boolean comma) {
        sb.append("  \"").append(key).append("\": ").append(value);
        sb.append(comma ? ",\n" : "\n");
    }

    private static void appendLong(StringBuilder sb, String key, long value, boolean comma) {
        sb.append("  \"").append(key).append("\": ").append(value);
        sb.append(comma ? ",\n" : "\n");
    }

    private static void appendBool(StringBuilder sb, String key, boolean value, boolean comma) {
        sb.append("  \"").append(key).append("\": ").append(value ? "true" : "false");
        sb.append(comma ? ",\n" : "\n");
    }

    private static void appendNumber(StringBuilder sb, String key, double value, int decimals, boolean comma) {
        String fmt = "%." + decimals + "f";
        double safe = Double.isFinite(value) && value >= 0.0 ? value : 0.0;
        sb.append("  \"").append(key).append("\": ").append(String.format(Locale.ROOT, fmt, safe));
        sb.append(comma ? ",\n" : "\n");
    }

    private static void appendNullableNumber(StringBuilder sb, String key, double value, int decimals, boolean comma) {
        if (!Double.isFinite(value) || value < 0.0) {
            sb.append("  \"").append(key).append("\": null");
        } else {
            String fmt = "%." + decimals + "f";
            sb.append("  \"").append(key).append("\": ").append(String.format(Locale.ROOT, fmt, value));
        }
        sb.append(comma ? ",\n" : "\n");
    }

    private static void appendRawJsonOrNull(StringBuilder sb, String key, String rawJson,
                                            String[] tokens, boolean comma) {
        String trimmed = rawJson == null ? "" : rawJson.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("{") && trimmed.endsWith("}")) {
            String clean = scrubPii(trimmed, tokens);
            sb.append("  \"").append(key).append("\": ").append(clean);
        } else {
            sb.append("  \"").append(key).append("\": null");
        }
        sb.append(comma ? ",\n" : "\n");
    }

    private static void appendStringArray(StringBuilder sb, String key, String[] items,
                                          String[] tokens, boolean comma) {
        sb.append("  \"").append(key).append("\": [");
        if (items != null && items.length > 0) {
            for (int i = 0; i < items.length; i++) {
                if (i > 0) sb.append(", ");
                sb.append('"').append(jsonEscape(scrubPii(items[i], tokens))).append('"');
            }
        }
        sb.append(']').append(comma ? ",\n" : "\n");
    }
}
