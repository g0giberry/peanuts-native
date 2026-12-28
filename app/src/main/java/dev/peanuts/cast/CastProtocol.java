// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Shared pure-Java wire protocol constants and packet helpers for Peanuts TV Cast.
 * Contains no Android dependencies so golden cross-side JVM tests can validate both
 * handheld and TV receiver codecs directly.
 */
public final class CastProtocol {
    public static final int PROTOCOL_VERSION = 1;

    public static final int MAGIC_DATA = 0x504E5456;       // "PNTV"
    public static final int DATA_HEADER_BYTES = 24;

    public static final int MAGIC_IDR = 0x504E4944;        // "PNID"
    public static final int MAGIC_DISCONNECT = 0x504E4443; // "PNDC"

    public static final int MAGIC_REFRESH = 0x504E5246;    // "PNRF"
    public static final int REFRESH_PACKET_BYTES = 12;

    public static final int MAGIC_AUDIO = 0x504E4155;      // "PNAU"
    public static final int AUDIO_HEADER_BYTES = 16;

    public static final int MAGIC_HELLO = 0x504E4845;      // "PNHE"
    public static final int HELLO_PACKET_BYTES = 16;       // magic(4) ver(2) flags(2) sessionId(8)
    public static final int HELLO_FLAG_HEVC = 1;
    public static final int HELLO_FLAG_PROBE = 2;          // reachability/RTT probe; does not lock session or busy=1
    public static final int HELLO_FLAG_AUTO_720P = 4;      // sender started at Low (720p) due to 720p-class TV display

    public static final int MAGIC_HELLO_OK = 0x504E4F4B;   // "PNOK"
    public static final int HELLO_OK_PACKET_BYTES = 24;    // magic(4) tvVer(2) status(1) rsv(1) sessionId(8) refreshNs(8)

    public static final int HELLO_STATUS_OK = 0;
    public static final int HELLO_STATUS_BUSY = 1;
    public static final int HELLO_STATUS_VERSION_MISMATCH = 2;

    public static final int MAGIC_PREWARM = 0x504E5052;    // "PNPR"
    public static final int PREWARM_HEADER_BYTES = 14;     // magic(4) done(4) total(4) nameLen(2) + utf8Name
    public static final int PREWARM_NAME_MAX_BYTES = 96;

    public static final int MAGIC_STATS = 0x504E5354;      // "PNST"
    public static final int STATS_HEADER_BYTES = 16;       // magic(4) flags(2) payloadLen(2) nonce(8)
    public static final int STATS_FLAG_REQUEST = 0;
    public static final int STATS_FLAG_RESPONSE = 1;
    public static final int STATS_FLAG_TRACE_REQ = 2;
    public static final int STATS_FLAG_TRACE_RESP = 3;
    public static final int STATS_MAX_PAYLOAD_BYTES = 1100;
    public static final int STATS_TRACE_REQ_BYTES = 20;
    public static final int STATS_TRACE_RESP_HEADER_BYTES = 24;
    public static final int STATS_TRACE_CHUNK_MAX_BYTES = 1080;
    public static final int STATS_TRACE_MAX_PAGES = 32;
    public static final int STATS_TRACE_MAX_RAW_BYTES = 131072;

    /** WMM AC_VI / DSCP CS5 traffic class hint for low-latency video/audio/control UDP sockets. */
    public static final int IP_TOS_AC_VI = 0xA0;

    public static final int DISCONNECT_BURST_COUNT = 3;
    public static final long DISCONNECT_BURST_SPACING_MS = 20L;
    public static final long HANDSHAKE_TIMEOUT_MS = 4000L;
    public static final long HANDSHAKE_RETRY_MS = 400L;
    public static final long PREWARM_HEARTBEAT_MS = 300L;

    public static final class HelloPacket {
        public final int version;
        public final int flags;
        public final long sessionId;

        public HelloPacket(int version, int flags, long sessionId) {
            this.version = version;
            this.flags = flags;
            this.sessionId = sessionId;
        }
    }

    public static final class HelloOkPacket {
        public final int tvVersion;
        public final int status;
        public final long sessionId;
        public final long refreshPeriodNs;

        public HelloOkPacket(int tvVersion, int status, long sessionId, long refreshPeriodNs) {
            this.tvVersion = tvVersion;
            this.status = status;
            this.sessionId = sessionId;
            this.refreshPeriodNs = refreshPeriodNs;
        }
    }

    public static final class PrewarmPacket {
        public final int done;
        public final int total;
        public final String title;

        public PrewarmPacket(int done, int total, String title) {
            this.done = done;
            this.total = total;
            this.title = title;
        }
    }

    public static final class StatsPacket {
        public final int flags;
        public final long nonce;
        public final String jsonPayload;

        public StatsPacket(int flags, long nonce, String jsonPayload) {
            this.flags = flags;
            this.nonce = nonce;
            this.jsonPayload = jsonPayload;
        }
    }

    public static final class StatsTraceReq {
        public final long nonce;
        public final int snapshotId;
        public final int pageIdx;

        public StatsTraceReq(long nonce, int snapshotId, int pageIdx) {
            this.nonce = nonce;
            this.snapshotId = snapshotId;
            this.pageIdx = pageIdx;
        }
    }

    public static final class StatsTracePage {
        public final long nonce;
        public final int snapshotId;
        public final int pageIdx;
        public final int pageCount;
        public final byte[] data;

        public StatsTracePage(long nonce, int snapshotId, int pageIdx, int pageCount, byte[] data) {
            this.nonce = nonce;
            this.snapshotId = snapshotId;
            this.pageIdx = pageIdx;
            this.pageCount = pageCount;
            this.data = data == null ? new byte[0] : data;
        }
    }

    private CastProtocol() {}

    public static boolean isControlMagic(byte[] buf, int len, int expectedMagic) {
        if (buf == null || len < 4 || buf.length < 4) return false;
        return getInt(buf, 0) == expectedMagic;
    }

    public static byte[] encodeControlPacket(int magic) {
        byte[] b = new byte[4];
        putInt(b, 0, magic);
        return b;
    }

    public static byte[] encodeRefreshPacket(long refreshPeriodNs) {
        byte[] b = new byte[REFRESH_PACKET_BYTES];
        putInt(b, 0, MAGIC_REFRESH);
        putLong(b, 4, refreshPeriodNs);
        return b;
    }

    public static long decodeRefreshPacket(byte[] buf, int len) {
        if (buf == null || len < REFRESH_PACKET_BYTES || buf.length < REFRESH_PACKET_BYTES) return 0L;
        if (!isControlMagic(buf, len, MAGIC_REFRESH)) return 0L;
        long v = getLong(buf, 4);
        return v > 0L ? v : 0L;
    }

    public static byte[] encodeHello(int version, int flags, long sessionId) {
        byte[] b = new byte[HELLO_PACKET_BYTES];
        putInt(b, 0, MAGIC_HELLO);
        putShort(b, 4, version & 0xFFFF);
        putShort(b, 6, flags & 0xFFFF);
        putLong(b, 8, sessionId);
        return b;
    }

    public static HelloPacket decodeHello(byte[] buf, int len) {
        if (buf == null || len < HELLO_PACKET_BYTES || buf.length < HELLO_PACKET_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_HELLO)) return null;
        return new HelloPacket(getShort(buf, 4) & 0xFFFF, getShort(buf, 6) & 0xFFFF, getLong(buf, 8));
    }

    public static byte[] encodeHelloOk(int tvVersion, int status, long sessionId, long refreshPeriodNs) {
        byte[] b = new byte[HELLO_OK_PACKET_BYTES];
        putInt(b, 0, MAGIC_HELLO_OK);
        putShort(b, 4, tvVersion & 0xFFFF);
        b[6] = (byte) (status & 0xFF);
        b[7] = 0;
        putLong(b, 8, sessionId);
        putLong(b, 16, Math.max(0L, refreshPeriodNs));
        return b;
    }

    public static HelloOkPacket decodeHelloOk(byte[] buf, int len) {
        if (buf == null || len < HELLO_OK_PACKET_BYTES || buf.length < HELLO_OK_PACKET_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_HELLO_OK)) return null;
        return new HelloOkPacket(getShort(buf, 4) & 0xFFFF, buf[6] & 0xFF, getLong(buf, 8), getLong(buf, 16));
    }

    /** Encodes a {@code PNPR} prewarm progress heartbeat with UTF-8 boundary-safe title truncation. */
    public static byte[] encodePrewarm(int done, int total, String gameTitle) {
        String safeTitle = truncateUtf8(cleanTitle(gameTitle), PREWARM_NAME_MAX_BYTES);
        byte[] nameBytes = safeTitle.getBytes(StandardCharsets.UTF_8);
        byte[] b = new byte[PREWARM_HEADER_BYTES + nameBytes.length];
        putInt(b, 0, MAGIC_PREWARM);
        putInt(b, 4, Math.max(0, done));
        putInt(b, 8, Math.max(0, total));
        putShort(b, 12, nameBytes.length);
        if (nameBytes.length > 0) {
            System.arraycopy(nameBytes, 0, b, PREWARM_HEADER_BYTES, nameBytes.length);
        }
        return b;
    }

    public static PrewarmPacket decodePrewarm(byte[] buf, int len) {
        if (buf == null || len < PREWARM_HEADER_BYTES || buf.length < PREWARM_HEADER_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_PREWARM)) return null;
        int done = getInt(buf, 4);
        int total = getInt(buf, 8);
        int nameLen = getShort(buf, 12) & 0xFFFF;
        if (nameLen > PREWARM_NAME_MAX_BYTES || PREWARM_HEADER_BYTES + nameLen > len
                || PREWARM_HEADER_BYTES + nameLen > buf.length) {
            return null;
        }
        String title = nameLen > 0
                ? new String(Arrays.copyOfRange(buf, PREWARM_HEADER_BYTES, PREWARM_HEADER_BYTES + nameLen),
                        StandardCharsets.UTF_8)
                : "";
        return new PrewarmPacket(Math.max(0, done), Math.max(0, total), title);
    }

    /** Encodes a 16-byte {@code PNST} diagnostics request packet. */
    public static byte[] encodeStatsRequest(long nonce) {
        byte[] b = new byte[STATS_HEADER_BYTES];
        putInt(b, 0, MAGIC_STATS);
        putShort(b, 4, STATS_FLAG_REQUEST);
        putShort(b, 6, 0);
        putLong(b, 8, nonce);
        return b;
    }

    /** Decodes a {@code PNST} diagnostics request packet, or null if malformed. */
    public static StatsPacket decodeStatsRequest(byte[] buf, int len) {
        if (buf == null || len < STATS_HEADER_BYTES || buf.length < STATS_HEADER_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_STATS)) return null;
        int flags = getShort(buf, 4) & 0xFFFF;
        if (flags != STATS_FLAG_REQUEST) return null;
        return new StatsPacket(flags, getLong(buf, 8), "");
    }

    /** Encodes a {@code PNST} diagnostics response packet with UTF-8 boundary-safe truncation. */
    public static byte[] encodeStatsResponse(long nonce, String jsonPayload) {
        String safe = truncateUtf8(jsonPayload == null ? "{}" : jsonPayload, STATS_MAX_PAYLOAD_BYTES);
        byte[] body = safe.getBytes(StandardCharsets.UTF_8);
        byte[] b = new byte[STATS_HEADER_BYTES + body.length];
        putInt(b, 0, MAGIC_STATS);
        putShort(b, 4, STATS_FLAG_RESPONSE);
        putShort(b, 6, body.length);
        putLong(b, 8, nonce);
        if (body.length > 0) {
            System.arraycopy(body, 0, b, STATS_HEADER_BYTES, body.length);
        }
        return b;
    }

    /** Decodes a {@code PNST} diagnostics response packet, or null if malformed. */
    public static StatsPacket decodeStatsResponse(byte[] buf, int len) {
        if (buf == null || len < STATS_HEADER_BYTES || buf.length < STATS_HEADER_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_STATS)) return null;
        int flags = getShort(buf, 4) & 0xFFFF;
        if (flags != STATS_FLAG_RESPONSE) return null;
        int bodyLen = getShort(buf, 6) & 0xFFFF;
        if (bodyLen > STATS_MAX_PAYLOAD_BYTES || STATS_HEADER_BYTES + bodyLen > len
                || STATS_HEADER_BYTES + bodyLen > buf.length) {
            return null;
        }
        String json = bodyLen > 0
                ? new String(Arrays.copyOfRange(buf, STATS_HEADER_BYTES, STATS_HEADER_BYTES + bodyLen),
                        StandardCharsets.UTF_8)
                : "";
        return new StatsPacket(flags, getLong(buf, 8), json);
    }

    /** Encodes a 20-byte {@code PNST} paged trace request packet. */
    public static byte[] encodeStatsTraceRequest(long nonce, int snapshotId, int pageIdx) {
        byte[] b = new byte[STATS_TRACE_REQ_BYTES];
        putInt(b, 0, MAGIC_STATS);
        putShort(b, 4, STATS_FLAG_TRACE_REQ);
        putShort(b, 6, pageIdx & 0xFFFF);
        putLong(b, 8, nonce);
        putInt(b, 16, snapshotId);
        return b;
    }

    /** Decodes a {@code PNST} paged trace request packet, or null if malformed. */
    public static StatsTraceReq decodeStatsTraceRequest(byte[] buf, int len) {
        if (buf == null || len < STATS_TRACE_REQ_BYTES || buf.length < STATS_TRACE_REQ_BYTES) return null;
        if (!isControlMagic(buf, len, MAGIC_STATS)) return null;
        int flags = getShort(buf, 4) & 0xFFFF;
        if (flags != STATS_FLAG_TRACE_REQ) return null;
        int pageIdx = getShort(buf, 6) & 0xFFFF;
        if (pageIdx >= STATS_TRACE_MAX_PAGES) return null;
        return new StatsTraceReq(getLong(buf, 8), getInt(buf, 16), pageIdx);
    }

    /** Encodes a {@code PNST} paged trace response chunk packet. */
    public static byte[] encodeStatsTracePage(long nonce, int snapshotId, int pageIdx, int pageCount, byte[] chunk) {
        int n = chunk == null ? 0 : Math.min(chunk.length, STATS_TRACE_CHUNK_MAX_BYTES);
        byte[] b = new byte[STATS_TRACE_RESP_HEADER_BYTES + n];
        putInt(b, 0, MAGIC_STATS);
        putShort(b, 4, STATS_FLAG_TRACE_RESP);
        putShort(b, 6, n);
        putLong(b, 8, nonce);
        putInt(b, 16, snapshotId);
        putShort(b, 20, pageIdx & 0xFFFF);
        putShort(b, 22, pageCount & 0xFFFF);
        if (n > 0) {
            System.arraycopy(chunk, 0, b, STATS_TRACE_RESP_HEADER_BYTES, n);
        }
        return b;
    }

    /** Decodes a {@code PNST} paged trace response packet, or null if malformed. */
    public static StatsTracePage decodeStatsTracePage(byte[] buf, int len) {
        if (buf == null || len < STATS_TRACE_RESP_HEADER_BYTES || buf.length < STATS_TRACE_RESP_HEADER_BYTES) {
            return null;
        }
        if (!isControlMagic(buf, len, MAGIC_STATS)) return null;
        int flags = getShort(buf, 4) & 0xFFFF;
        if (flags != STATS_FLAG_TRACE_RESP) return null;
        int bodyLen = getShort(buf, 6) & 0xFFFF;
        if (bodyLen > STATS_TRACE_CHUNK_MAX_BYTES
                || STATS_TRACE_RESP_HEADER_BYTES + bodyLen > len
                || STATS_TRACE_RESP_HEADER_BYTES + bodyLen > buf.length) {
            return null;
        }
        int snapshotId = getInt(buf, 16);
        int pageIdx = getShort(buf, 20) & 0xFFFF;
        int pageCount = getShort(buf, 22) & 0xFFFF;
        if (pageCount > STATS_TRACE_MAX_PAGES) return null;
        if (pageCount > 0 && pageIdx >= pageCount) return null;
        if (pageCount == 0 && (pageIdx != 0 || bodyLen != 0)) return null;
        byte[] data = bodyLen > 0
                ? Arrays.copyOfRange(buf, STATS_TRACE_RESP_HEADER_BYTES, STATS_TRACE_RESP_HEADER_BYTES + bodyLen)
                : new byte[0];
        return new StatsTracePage(getLong(buf, 8), snapshotId, pageIdx, pageCount, data);
    }

    /** GZIP-compresses a UTF-8 string; returns empty array on empty input or error. */
    public static byte[] gzipUtf8(String text) {
        if (text == null || text.isEmpty()) return new byte[0];
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(raw.length, 4096));
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(raw);
        } catch (IOException e) {
            return new byte[0];
        }
        return baos.toByteArray();
    }

    /** GZIP-decompresses a UTF-8 string with a strict output cap; returns "" on corrupt/oversized data. */
    public static String gunzipUtf8(byte[] gzBytes, int maxRawBytes) {
        if (gzBytes == null || gzBytes.length == 0 || maxRawBytes <= 0) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(gzBytes.length * 4, maxRawBytes));
        byte[] tmp = new byte[1024];
        int total = 0;
        try (GZIPInputStream gzi = new GZIPInputStream(new ByteArrayInputStream(gzBytes))) {
            int n;
            while ((n = gzi.read(tmp)) != -1) {
                total += n;
                if (total > maxRawBytes) return "";
                out.write(tmp, 0, n);
            }
        } catch (IOException | RuntimeException e) {
            return "";
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Splits compressed bytes into fixed chunks of at most {@link #STATS_TRACE_CHUNK_MAX_BYTES}. */
    public static byte[][] splitTracePages(byte[] compressed) {
        if (compressed == null || compressed.length == 0) return new byte[0][];
        int count = (compressed.length + STATS_TRACE_CHUNK_MAX_BYTES - 1) / STATS_TRACE_CHUNK_MAX_BYTES;
        if (count > STATS_TRACE_MAX_PAGES) return new byte[0][];
        byte[][] pages = new byte[count][];
        for (int i = 0; i < count; i++) {
            int off = i * STATS_TRACE_CHUNK_MAX_BYTES;
            int n = Math.min(STATS_TRACE_CHUNK_MAX_BYTES, compressed.length - off);
            pages[i] = Arrays.copyOfRange(compressed, off, off + n);
        }
        return pages;
    }

    /** Concatenates ordered trace chunks, or returns null if any page is missing. */
    public static byte[] reassembleTracePages(byte[][] pages) {
        if (pages == null || pages.length == 0) return null;
        int total = 0;
        for (byte[] p : pages) {
            if (p == null) return null;
            total += p.length;
        }
        byte[] out = new byte[total];
        int off = 0;
        for (byte[] p : pages) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    static String cleanTitle(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            sb.append(ch < 0x20 || ch == 0x7F ? ' ' : ch);
        }
        return sb.toString().trim();
    }

    public static String truncateUtf8(String s, int maxBytes) {
        if (s == null || s.isEmpty() || maxBytes <= 0) return "";
        int bytes = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int n = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + n > maxBytes) break;
            bytes += n;
            i += Character.charCount(cp);
        }
        return s.substring(0, i);
    }

    public static int getShort(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    public static int getInt(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16)
                | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    public static long getLong(byte[] b, int o) {
        long v = 0L;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[o + i] & 0xFFL);
        return v;
    }

    public static void putShort(byte[] b, int o, int v) {
        b[o] = (byte) ((v >>> 8) & 0xFF);
        b[o + 1] = (byte) (v & 0xFF);
    }

    public static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) ((v >>> 24) & 0xFF);
        b[o + 1] = (byte) ((v >>> 16) & 0xFF);
        b[o + 2] = (byte) ((v >>> 8) & 0xFF);
        b[o + 3] = (byte) (v & 0xFF);
    }

    public static void putLong(byte[] b, int o, long v) {
        for (int i = 0; i < 8; i++) b[o + i] = (byte) ((v >>> (56 - 8 * i)) & 0xFF);
    }
}
