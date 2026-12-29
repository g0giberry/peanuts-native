// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;

/**
 * Low-latency sender: feeds Vulkan frames from {@link MediaCodec#createInputSurface()}
 * directly into a hardware H.264/HEVC encoder and sends fragmented UDP datagrams
 * to a Peanuts TV receiver with versioned handshake, BT.709/SPS patching, and Wi-Fi QoS.
 */
public final class TvCastSpike {
    public static final String TAG = "TvCastSpike";
    public static final int DEFAULT_PORT = TvCastTxt.DEFAULT_VIDEO_PORT;
    public static final int CONTROL_PORT = 5005;

    static final int MAGIC_DATA = CastProtocol.MAGIC_DATA;
    static final int MAGIC_IDR = CastProtocol.MAGIC_IDR;
    static final int MAGIC_DISCONNECT = CastProtocol.MAGIC_DISCONNECT;
    static final int MAGIC_REFRESH = CastProtocol.MAGIC_REFRESH;
    private static final long NOMINAL_60HZ_NS = 16_666_667L;
    private static final long MIN_REFRESH_NS = 5_000_000L;
    private static final long MAX_REFRESH_NS = 25_000_000L;
    static final int DISCONNECT_BURST_COUNT = CastProtocol.DISCONNECT_BURST_COUNT;
    static final long DISCONNECT_BURST_SPACING_MS = CastProtocol.DISCONNECT_BURST_SPACING_MS;
    private static final long PACE_FRAG_THRESHOLD = 12;
    private static final long PACE_MAX_FRAME_NS = 5_000_000L;
    private static final long PACE_MAX_CHUNK_NS = 250_000L;
    static final int HEADER_BYTES = CastProtocol.DATA_HEADER_BYTES;
    static final int MAX_PAYLOAD = 1300;

    static final byte FLAG_CONFIG = 1;
    static final byte FLAG_KEYFRAME = 2;

    static final byte CODEC_H264 = 0;
    static final byte CODEC_HEVC = 1;

    public static final class HandshakeResult {
        public enum Status { OK, BUSY, VERSION_MISMATCH, UNREACHABLE }
        public final Status status;
        public final int tvVersion;
        public final long refreshPeriodNs;
        public final String detail;

        private HandshakeResult(Status status, int tvVersion, long refreshPeriodNs, String detail) {
            this.status = status;
            this.tvVersion = tvVersion;
            this.refreshPeriodNs = refreshPeriodNs;
            this.detail = detail;
        }

        static HandshakeResult ok(int tvVersion, long refreshPeriodNs) {
            return new HandshakeResult(Status.OK, tvVersion, refreshPeriodNs, "");
        }

        static HandshakeResult busy(int tvVersion) {
            return new HandshakeResult(Status.BUSY, tvVersion, 0L, "busy");
        }

        static HandshakeResult mismatch(int tvVersion) {
            return new HandshakeResult(Status.VERSION_MISMATCH, tvVersion, 0L, "protocol v" + tvVersion);
        }

        static HandshakeResult unreachable(String detail) {
            return new HandshakeResult(Status.UNREACHABLE, 0, 0L, detail == null ? "timeout" : detail);
        }
    }

    public static final class EncoderInfo {
        public final String name;
        public final boolean hardwareAccelerated;
        public final boolean configured;
        public final int width;
        public final int height;
        public final int profile;
        public final int bitrateMode;
        public final boolean latency0;
        public final boolean qtiLowLatency;
        public final int bitrateMbps;
        public final double fps;
        public final double encMs;
        public final int idrCount;
        public final String lastError;
        public final long txDrops;

        public EncoderInfo(String name, boolean hardwareAccelerated, int profile, int bitrateMode,
                           boolean latency0, boolean qtiLowLatency, int bitrateMbps,
                           double fps, double encMs, int idrCount, String lastError) {
            this(name, hardwareAccelerated, false, 0, 0, profile, bitrateMode,
                    latency0, qtiLowLatency, bitrateMbps, fps, encMs, idrCount, lastError, 0L);
        }

        public EncoderInfo(String name, boolean hardwareAccelerated, boolean configured, int width, int height,
                           int profile, int bitrateMode, boolean latency0, boolean qtiLowLatency,
                           int bitrateMbps, double fps, double encMs, int idrCount, String lastError) {
            this(name, hardwareAccelerated, configured, width, height, profile, bitrateMode,
                    latency0, qtiLowLatency, bitrateMbps, fps, encMs, idrCount, lastError, 0L);
        }

        public EncoderInfo(String name, boolean hardwareAccelerated, boolean configured, int width, int height,
                           int profile, int bitrateMode, boolean latency0, boolean qtiLowLatency,
                           int bitrateMbps, double fps, double encMs, int idrCount, String lastError,
                           long txDrops) {
            this.name = name == null ? "" : name;
            this.hardwareAccelerated = hardwareAccelerated;
            this.configured = configured;
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
            this.profile = profile;
            this.bitrateMode = bitrateMode;
            this.latency0 = latency0;
            this.qtiLowLatency = qtiLowLatency;
            this.bitrateMbps = bitrateMbps;
            this.fps = fps;
            this.encMs = encMs;
            this.idrCount = Math.max(0, idrCount);
            this.lastError = lastError == null ? "" : lastError;
            this.txDrops = Math.max(0L, txDrops);
        }
    }

    public static final class ConnectionTestResult {
        public final boolean reachable;
        public final HandshakeResult.Status status;
        public final int tvVersion;
        public final long refreshPeriodNs;
        public final int sent;
        public final int recv;
        public final double rttAvgMs;
        public final double rttP95Ms;
        public final double lossPct;
        public final String tvStatsJson;
        public final String detail;
        public final long completedAtMs;

        ConnectionTestResult(boolean reachable, HandshakeResult.Status status, int tvVersion,
                             long refreshPeriodNs, int sent, int recv,
                             double rttAvgMs, double rttP95Ms, double lossPct,
                             String tvStatsJson, String detail) {
            this.reachable = reachable;
            this.status = status;
            this.tvVersion = tvVersion;
            this.refreshPeriodNs = refreshPeriodNs;
            this.sent = sent;
            this.recv = recv;
            this.rttAvgMs = rttAvgMs;
            this.rttP95Ms = rttP95Ms;
            this.lossPct = lossPct;
            this.tvStatsJson = tvStatsJson == null ? "" : tvStatsJson;
            this.detail = detail == null ? "" : detail;
            this.completedAtMs = SystemClock.elapsedRealtime();
        }
    }

    public interface Listener {
        void onStats(String summary);
        default void onFirstFrameSent() {}
        default void onError(String detail, boolean recoverable) {}
        default void onRemoteDisconnect() {}
        default void onRemoteRefreshPeriod(long periodNs) {}
        default void onPoorQuality() {}
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Context appContext;
    private final Listener listener;
    private final String host;
    private final int port;
    private final int controlPort;
    private final long sessionId;
    private final boolean hevc;
    private final int width;
    private final int height;
    private final boolean preferCbr;
    private volatile int targetBitrateBps;
    private int appliedBitrateBps; // owned by encThread
    private final CastPolicy.BitrateGovernor bitrateGovernor;
    private final CastPolicy.IdrMonitor idrMonitor = new CastPolicy.IdrMonitor();
    private volatile long expectedIdrUntilMs;
    private long lastGovEventMs;
    private boolean lastGovThrottled;
    private boolean govDisabledLogged;

    // Dedicated single-writer TX thread & bounded queue (prevents sendFrame pacing from stalling encThread)
    private static final int TX_QUEUE_CAP = 6;
    private static final long TX_OVERFLOW_IDR_COOLDOWN_MS = 500L;
    private static final long GOV_EVENT_MIN_INTERVAL_MS = 10_000L;
    private final Object txLock = new Object();
    private final java.util.ArrayDeque<TxItem> txQueue = new java.util.ArrayDeque<>(TX_QUEUE_CAP + 2);
    private boolean txWaitingForIdr;
    private long lastTxOverflowIdrMs;
    private volatile long txDrops;
    private Thread txThread;

    private static final class TxItem {
        final int frameId;
        final byte[] data;
        final byte flags;
        final long ptsUs;
        final boolean isPrewarm;

        TxItem(int frameId, byte[] data, byte flags, long ptsUs, boolean isPrewarm) {
            this.frameId = frameId;
            this.data = data;
            this.flags = flags;
            this.ptsUs = ptsUs;
            this.isPrewarm = isPrewarm;
        }
    }

    private volatile boolean stopped;
    private HandlerThread encThread;
    private Handler encHandler;
    private Thread ctlThread;
    private MediaCodec codec;
    private Surface inputSurface;
    private volatile DatagramSocket dataSocket;
    private DatagramSocket ctlSocket;
    private InetAddress targetAddr;
    private WifiManager.WifiLock wifiLock;

    private byte[] codecConfig;
    private int frameSeq = 1;
    private boolean firstFrameNotified;

    // Encoder thread telemetry
    private long statWindowStartNs;
    private long lastOutputNs;
    private int winFrames;
    private long winBytes;
    private long winMinDeltaNs = Long.MAX_VALUE;
    private long winMaxDeltaNs;
    private int totalFrames;
    private int idrCount;
    private long lastRemoteRefreshNs;
    // Bonus: vkQueuePresentKHR -> MediaCodec encoded output latency tracking
    private int encClockMode; // 0 = unknown, 1 = System.nanoTime, 2 = elapsedRealtimeNanos, -1 = unmatched
    private long winEncSumUs;
    private long winEncMinUs = Long.MAX_VALUE;
    private long winEncMaxUs;
    private int winEncCount;
    private volatile String encoderName = "";
    private volatile boolean encoderHw;
    private volatile int negotiatedProfile = -1;
    private volatile int negotiatedBrMode = -1;
    private volatile boolean negotiatedLatency0;
    private volatile boolean negotiatedQtiLowLat;
    private volatile double lastFps;
    private volatile double lastEncMs;
    private volatile String lastError = "";

    // Rolling 120s sender telemetry trace & discrete events
    private static final int HH_TRACE_MAX = 120;
    private static final int HH_EVENT_MAX = 32;
    private final Object traceLock = new Object();
    private final String[] traceRing = new String[HH_TRACE_MAX];
    private int tracePos;
    private int traceCount;
    private final String[] eventRing = new String[HH_EVENT_MAX];
    private int eventPos;
    private int eventCount;
    private long traceStartMs;

    public TvCastSpike(Context context, String host, int port, int controlPort, long sessionId,
                       boolean hevc, int width, int height, int bitrateMbps, Listener listener) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.host = host;
        this.port = port > 0 ? port : TvCastTxt.DEFAULT_VIDEO_PORT;
        this.controlPort = controlPort > 0 ? controlPort : CONTROL_PORT;
        this.sessionId = sessionId;
        this.hevc = hevc;
        this.width = width;
        this.height = height;
        this.preferCbr = CastPolicy.preferCbr(bitrateMbps);
        int initBps = Math.max(2, bitrateMbps) * 1_000_000;
        this.targetBitrateBps = initBps;
        this.appliedBitrateBps = initBps;
        this.bitrateGovernor = new CastPolicy.BitrateGovernor(initBps);
        this.listener = listener;
    }

    public int width() { return width; }
    public int height() { return height; }
    public boolean preferCbr() { return preferCbr; }

    /** Performs a blocking {@code PNHE}/{@code PNOK} reachability and version handshake. Call off main thread. */
    public static HandshakeResult handshake(String host, int controlPort, boolean hevc,
                                            long sessionId, long timeoutMs) {
        return handshake(host, controlPort, hevc, false, sessionId, timeoutMs);
    }

    /** Performs a blocking {@code PNHE}/{@code PNOK} handshake with optional {@code HELLO_FLAG_AUTO_720P}. */
    public static HandshakeResult handshake(String host, int controlPort, boolean hevc,
                                            boolean auto720p, long sessionId, long timeoutMs) {
        int cp = controlPort > 0 ? controlPort : CONTROL_PORT;
        long deadline = SystemClock.elapsedRealtime() + Math.max(500L, timeoutMs);
        int flags = (hevc ? CastProtocol.HELLO_FLAG_HEVC : 0)
                | (auto720p ? CastProtocol.HELLO_FLAG_AUTO_720P : 0);
        byte[] hello = CastProtocol.encodeHello(CastProtocol.PROTOCOL_VERSION, flags, sessionId);
        byte[] rxBuf = new byte[64];
        try (DatagramSocket sock = new DatagramSocket()) {
            try { sock.setTrafficClass(CastProtocol.IP_TOS_AC_VI); } catch (SocketException ignored) {}
            sock.setSoTimeout((int) CastProtocol.HANDSHAKE_RETRY_MS);
            InetAddress addr = InetAddress.getByName(host);
            DatagramPacket out = new DatagramPacket(hello, hello.length, addr, cp);
            DatagramPacket in = new DatagramPacket(rxBuf, rxBuf.length);
            while (SystemClock.elapsedRealtime() < deadline) {
                sock.send(out);
                try {
                    sock.receive(in);
                    CastProtocol.HelloOkPacket ok = CastProtocol.decodeHelloOk(rxBuf, in.getLength());
                    if (ok != null && ok.sessionId == sessionId) {
                        if (ok.status == CastProtocol.HELLO_STATUS_OK) {
                            return HandshakeResult.ok(ok.tvVersion, ok.refreshPeriodNs);
                        }
                        if (ok.status == CastProtocol.HELLO_STATUS_BUSY) {
                            return HandshakeResult.busy(ok.tvVersion);
                        }
                        if (ok.status == CastProtocol.HELLO_STATUS_VERSION_MISMATCH) {
                            return HandshakeResult.mismatch(ok.tvVersion);
                        }
                    }
                } catch (SocketTimeoutException ignored) {
                    // Retry until deadline.
                }
            }
            return HandshakeResult.unreachable("No response from " + host + ":" + cp);
        } catch (IOException e) {
            return HandshakeResult.unreachable(e.getMessage());
        }
    }

    public Surface inputSurface() {
        return inputSurface;
    }

    public EncoderInfo encoderInfo() {
        boolean isConfigured = !encoderName.isEmpty();
        return new EncoderInfo(encoderName, encoderHw, isConfigured,
                isConfigured ? width : 0, isConfigured ? height : 0,
                negotiatedProfile, negotiatedBrMode,
                negotiatedLatency0, negotiatedQtiLowLat, targetBitrateBps / 1_000_000,
                lastFps, lastEncMs, idrCount, lastError, txDrops);
    }

    /** Lists the default H.264/HEVC encoder via {@link MediaCodecList} without allocating a codec. */
    public static EncoderInfo probeDefaultEncoder(boolean hevc) {
        String mime = hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        String found = "";
        boolean hw = false;
        try {
            MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for (MediaCodecInfo info : infos) {
                if (!info.isEncoder()) continue;
                for (String t : info.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(t)) {
                        boolean isHw = info.isHardwareAccelerated();
                        if (found.isEmpty() || (isHw && !hw)) {
                            found = info.getName();
                            hw = isHw;
                        }
                        if (hw) break;
                    }
                }
                if (hw) break;
            }
        } catch (RuntimeException ignored) {}
        return new EncoderInfo(found, hw, -1, -1, false, false, 0, 0.0, 0.0, 0, "");
    }

    /**
     * Runs a ~2-second probe-only reachability, RTT/loss, and {@code PNST} TV stats test.
     * Uses {@link CastProtocol#HELLO_FLAG_PROBE} so the TV never locks a session or sets {@code busy=1}.
     */
    public static ConnectionTestResult runConnectionTest(String host, int controlPort, boolean hevc) {
        return runProbe(host, controlPort, hevc, 9, 180L, 160);
    }

    /** Runs a ~350 ms probe-only RTT/loss and {@code PNST} check for diagnostics export. */
    public static ConnectionTestResult runQuickProbe(String host, int controlPort, boolean hevc) {
        return runProbe(host, controlPort, hevc, 5, 60L, 120);
    }

    private static ConnectionTestResult runProbe(String host, int controlPort, boolean hevc,
                                                 int probeCount, long spacingMs, int sockTimeoutMs) {
        int cp = controlPort > 0 ? controlPort : CONTROL_PORT;
        int sent = 0;
        int recv = 0;
        double[] rtts = new double[probeCount];
        HandshakeResult.Status status = HandshakeResult.Status.UNREACHABLE;
        int tvVersion = 0;
        long refreshNs = 0L;
        String detail = "";
        String tvStatsJson = "";
        int baseFlags = (hevc ? CastProtocol.HELLO_FLAG_HEVC : 0) | CastProtocol.HELLO_FLAG_PROBE;
        long baseSid = SystemClock.elapsedRealtimeNanos() ^ 0x504E544553540001L;
        byte[] rxBuf = new byte[CastProtocol.STATS_HEADER_BYTES + CastProtocol.STATS_MAX_PAYLOAD_BYTES + 32];

        try (DatagramSocket sock = new DatagramSocket()) {
            try { sock.setTrafficClass(CastProtocol.IP_TOS_AC_VI); } catch (SocketException ignored) {}
            sock.setSoTimeout(sockTimeoutMs);
            InetAddress addr = InetAddress.getByName(host);
            DatagramPacket in = new DatagramPacket(rxBuf, rxBuf.length);
            for (int i = 0; i < probeCount; i++) {
                long sid = baseSid + i;
                byte[] hello = CastProtocol.encodeHello(CastProtocol.PROTOCOL_VERSION, baseFlags, sid);
                long t0 = SystemClock.elapsedRealtimeNanos();
                sent++;
                sock.send(new DatagramPacket(hello, hello.length, addr, cp));
                try {
                    sock.receive(in);
                    CastProtocol.HelloOkPacket ok = CastProtocol.decodeHelloOk(rxBuf, in.getLength());
                    if (ok != null && ok.sessionId == sid) {
                        double ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6;
                        rtts[recv++] = ms;
                        tvVersion = ok.tvVersion;
                        refreshNs = ok.refreshPeriodNs;
                        if (ok.status == CastProtocol.HELLO_STATUS_OK) {
                            status = HandshakeResult.Status.OK;
                        } else if (ok.status == CastProtocol.HELLO_STATUS_BUSY) {
                            status = HandshakeResult.Status.BUSY;
                        } else if (ok.status == CastProtocol.HELLO_STATUS_VERSION_MISMATCH) {
                            status = HandshakeResult.Status.VERSION_MISMATCH;
                        }
                    }
                } catch (SocketTimeoutException ignored) {}
                if (i + 1 < probeCount) {
                    long elapsedMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L;
                    long sleepMs = spacingMs - elapsedMs;
                    if (sleepMs > 0) {
                        try { Thread.sleep(sleepMs); } catch (InterruptedException ignored) { break; }
                    }
                }
            }
            tvStatsJson = requestTvStatsOverSocket(sock, addr, cp, 2, 220);
        } catch (IOException e) {
            detail = e.getMessage() == null ? "network error" : e.getMessage();
        }

        double avg = -1.0;
        double p95 = -1.0;
        if (recv > 0) {
            double sum = 0.0;
            double[] copy = java.util.Arrays.copyOf(rtts, recv);
            java.util.Arrays.sort(copy);
            for (double v : copy) sum += v;
            avg = sum / recv;
            int idx = Math.min(recv - 1, Math.max(0, (int) Math.ceil(recv * 0.95) - 1));
            p95 = copy[idx];
        }
        double loss = sent > 0 ? ((sent - recv) * 100.0) / sent : 100.0;
        boolean reachable = recv > 0;
        if (!reachable && detail.isEmpty()) detail = "no response";
        return new ConnectionTestResult(reachable, status, tvVersion, refreshNs,
                sent, recv, avg, p95, loss, tvStatsJson, detail);
    }

    /** Sends a quick {@code PNST} diagnostics request to the TV receiver off the main thread. */
    public static String fetchTvStats(String host, int controlPort, long timeoutMs) {
        if (host == null || host.isEmpty()) return "";
        int cp = controlPort > 0 ? controlPort : CONTROL_PORT;
        int perTryMs = (int) Math.max(120L, Math.min(350L, timeoutMs / 2));
        try (DatagramSocket sock = new DatagramSocket()) {
            try { sock.setTrafficClass(CastProtocol.IP_TOS_AC_VI); } catch (SocketException ignored) {}
            InetAddress addr = InetAddress.getByName(host);
            return requestTvStatsOverSocket(sock, addr, cp, 2, perTryMs);
        } catch (IOException e) {
            return "";
        }
    }

    private static String requestTvStatsOverSocket(DatagramSocket sock, InetAddress addr, int cp,
                                                   int attempts, int timeoutMs) {
        byte[] rxBuf = new byte[CastProtocol.STATS_HEADER_BYTES + CastProtocol.STATS_MAX_PAYLOAD_BYTES + 32];
        DatagramPacket in = new DatagramPacket(rxBuf, rxBuf.length);
        try {
            sock.setSoTimeout(timeoutMs);
        } catch (SocketException ignored) {}
        for (int i = 0; i < attempts; i++) {
            long nonce = SystemClock.elapsedRealtimeNanos() ^ (0x504E5354L + i);
            byte[] req = CastProtocol.encodeStatsRequest(nonce);
            try {
                sock.send(new DatagramPacket(req, req.length, addr, cp));
                sock.receive(in);
                CastProtocol.StatsPacket resp = CastProtocol.decodeStatsResponse(rxBuf, in.getLength());
                if (resp != null && resp.nonce == nonce) {
                    return resp.jsonPayload;
                }
            } catch (IOException ignored) {}
        }
        return "";
    }

    /** Fetches and reassembles the TV receiver's gzipped rolling trace over paged {@code PNST}. */
    public static String fetchTvTrace(String host, int controlPort, long timeoutMs) {
        if (host == null || host.isEmpty()) return "";
        int cp = controlPort > 0 ? controlPort : CONTROL_PORT;
        long deadline = SystemClock.elapsedRealtime() + Math.max(250L, timeoutMs);
        int page0Timeout = (int) Math.max(120L, Math.min(200L, timeoutMs / 3));
        int pageTimeout = 120;
        byte[] rxBuf = new byte[CastProtocol.STATS_TRACE_RESP_HEADER_BYTES
                + CastProtocol.STATS_TRACE_CHUNK_MAX_BYTES + 32];
        try (DatagramSocket sock = new DatagramSocket()) {
            try { sock.setTrafficClass(CastProtocol.IP_TOS_AC_VI); } catch (SocketException ignored) {}
            InetAddress addr = InetAddress.getByName(host);
            DatagramPacket in = new DatagramPacket(rxBuf, rxBuf.length);

            // Page 0 triggers snapshot creation on the TV (or times out fast on 0.1.0 TVs).
            CastProtocol.StatsTracePage p0 = requestTracePage(sock, addr, cp, in, rxBuf, 0, 0, 2, page0Timeout);
            if (p0 == null || p0.pageCount == 0) return "";
            byte[][] pages = new byte[p0.pageCount][];
            pages[0] = p0.data;
            int snapId = p0.snapshotId;

            for (int idx = 1; idx < p0.pageCount; idx++) {
                if (SystemClock.elapsedRealtime() >= deadline) return "";
                CastProtocol.StatsTracePage p = requestTracePage(
                        sock, addr, cp, in, rxBuf, snapId, idx, 2, pageTimeout);
                if (p == null || p.snapshotId != snapId || p.pageCount != p0.pageCount || p.pageIdx != idx) {
                    return "";
                }
                pages[idx] = p.data;
            }
            byte[] gz = CastProtocol.reassembleTracePages(pages);
            return gz == null ? "" : CastProtocol.gunzipUtf8(gz, CastProtocol.STATS_TRACE_MAX_RAW_BYTES);
        } catch (IOException e) {
            return "";
        }
    }

    private static CastProtocol.StatsTracePage requestTracePage(DatagramSocket sock, InetAddress addr, int cp,
                                                                DatagramPacket in, byte[] rxBuf,
                                                                int snapshotId, int pageIdx,
                                                                int attempts, int timeoutMs) {
        try { sock.setSoTimeout(timeoutMs); } catch (SocketException ignored) {}
        for (int i = 0; i < attempts; i++) {
            long nonce = SystemClock.elapsedRealtimeNanos() ^ (0x545241434500L + (pageIdx * 16L) + i);
            byte[] req = CastProtocol.encodeStatsTraceRequest(nonce, snapshotId, pageIdx);
            try {
                sock.send(new DatagramPacket(req, req.length, addr, cp));
                sock.receive(in);
                CastProtocol.StatsTracePage resp = CastProtocol.decodeStatsTracePage(rxBuf, in.getLength());
                if (resp != null && resp.nonce == nonce) {
                    return resp;
                }
            } catch (IOException ignored) {}
        }
        return null;
    }

    /** Records a discrete session event into the rolling handheld diagnostics ring. */
    public void recordEvent(String kind, String detail) {
        String safeKind = kind == null ? "" : kind;
        String safeDetail = detail == null ? "" : detail;
        if (safeDetail.length() > 64) safeDetail = safeDetail.substring(0, 64);
        synchronized (traceLock) {
            long start = traceStartMs;
            double tSec = start > 0L ? Math.max(0.0, (SystemClock.elapsedRealtime() - start) / 1000.0) : 0.0;
            String entry = String.format(java.util.Locale.ROOT, "[%.1f,\"%s\",\"%s\"]",
                    tSec, CastDiagnostics.jsonEscape(safeKind), CastDiagnostics.jsonEscape(safeDetail));
            eventRing[eventPos] = entry;
            eventPos = (eventPos + 1) % HH_EVENT_MAX;
            if (eventCount < HH_EVENT_MAX) eventCount++;
        }
    }

    private void recordTraceSample(double fps, double encAvgMs, double encMaxMs, double kbps,
                                   double dMinMs, double dMaxMs, int idr) {
        synchronized (traceLock) {
            long start = traceStartMs;
            double tSec = start > 0L ? Math.max(0.0, (SystemClock.elapsedRealtime() - start) / 1000.0) : 0.0;
            String entry = String.format(java.util.Locale.ROOT,
                    "[%.1f,%.1f,%.2f,%.2f,%.0f,%.1f,%.1f,%d]",
                    tSec, fps, encAvgMs, encMaxMs, kbps, dMinMs, dMaxMs, idr);
            traceRing[tracePos] = entry;
            tracePos = (tracePos + 1) % HH_TRACE_MAX;
            if (traceCount < HH_TRACE_MAX) traceCount++;
        }
    }

    /** Returns the rolling 120s handheld encoder trace and discrete events as compact JSON. */
    public String buildTraceJson() {
        StringBuilder sb = new StringBuilder(2048);
        synchronized (traceLock) {
            long start = traceStartMs;
            double sessionSec = start > 0L ? Math.max(0.0, (SystemClock.elapsedRealtime() - start) / 1000.0) : 0.0;
            sb.append('{');
            sb.append("\"session_s\":").append(String.format(java.util.Locale.ROOT, "%.1f", sessionSec)).append(',');
            sb.append("\"fields\":[\"t_s\",\"enc_fps\",\"enc_avg\",\"enc_max\",\"kbps\",\"d_min\",\"d_max\",\"idr\"],");
            sb.append("\"samples\":[");
            appendRing(sb, traceRing, tracePos, traceCount, HH_TRACE_MAX);
            sb.append("],\"events\":[");
            appendRing(sb, eventRing, eventPos, eventCount, HH_EVENT_MAX);
            sb.append("]}");
        }
        return sb.toString();
    }

    private static void appendRing(StringBuilder sb, String[] ring, int pos, int count, int cap) {
        int start = count < cap ? 0 : pos;
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append(ring[(start + i) % cap]);
        }
    }

    public String targetLabel() {
        return host + ":" + port + " (" + (hevc ? "HEVC" : "H264") + " " + width + "x" + height + " " + (targetBitrateBps / 1_000_000) + " Mbps)";
    }

    public void start() throws IOException {
        targetAddr = InetAddress.getByName(host);
        dataSocket = new DatagramSocket();
        dataSocket.setSendBufferSize(2 * 1024 * 1024);
        try { dataSocket.setTrafficClass(CastProtocol.IP_TOS_AC_VI); } catch (SocketException ignored) {}
        wifiLock = acquireWifiLock(appContext);

        encThread = new HandlerThread("pn-cast-enc");
        encThread.start();
        encHandler = new Handler(encThread.getLooper());

        String mime = hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        codec = createAndConfigure(mime);

        codec.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec mc, int index) {
                // Unused in Surface input mode.
            }

            @Override public void onOutputBufferAvailable(MediaCodec mc, int index, MediaCodec.BufferInfo info) {
                if (stopped) return;
                try {
                    ByteBuffer buf = mc.getOutputBuffer(index);
                    if (buf != null && info.size > 0) {
                        handleEncodedBuffer(buf, info);
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "output handling error", e);
                } finally {
                    try { mc.releaseOutputBuffer(index, false); } catch (RuntimeException ignored) {}
                }
            }

            @Override public void onError(MediaCodec mc, MediaCodec.CodecException e) {
                String info = e.getDiagnosticInfo();
                boolean recoverable = e.isRecoverable() || e.isTransient();
                lastError = e.getMessage() == null ? "encoder error" : e.getMessage();
                recordEvent("error", lastError);
                Log.e(TAG, "[RED] encoder error (recoverable=" + recoverable + "): " + info, e);
                postStats("Encoder error: " + e.getMessage());
                if (listener != null) {
                    mainHandler.post(() -> { if (!stopped) listener.onError(info, recoverable); });
                }
            }

            @Override public void onOutputFormatChanged(MediaCodec mc, MediaFormat format) {
                Log.i(TAG, "encoder output format: " + format);
                ByteBuffer csd0 = format.getByteBuffer("csd-0");
                ByteBuffer csd1 = format.getByteBuffer("csd-1");
                if (csd0 != null) {
                    int s0 = csd0.remaining();
                    int s1 = csd1 != null ? csd1.remaining() : 0;
                    byte[] cfg = new byte[s0 + s1];
                    csd0.duplicate().get(cfg, 0, s0);
                    if (csd1 != null) csd1.duplicate().get(cfg, s0, s1);
                    if (!hevc) {
                        cfg = patchSpsAndLog(cfg, "format");
                        recordEvent("sps_patch", "format " + cfg.length + "B");
                    }
                    codecConfig = cfg;
                    Log.i(TAG, "cached csd config from format change: " + cfg.length + " bytes hex=" + hexHead(cfg, 16));
                    enqueueFrame(0, cfg, FLAG_CONFIG, nowUs());
                }
            }
        }, encHandler);

        inputSurface = codec.createInputSurface();
        statWindowStartNs = SystemClock.elapsedRealtimeNanos();
        synchronized (traceLock) {
            traceStartMs = SystemClock.elapsedRealtime();
            tracePos = 0;
            traceCount = 0;
            eventPos = 0;
            eventCount = 0;
        }
        idrMonitor.reset();
        appliedBitrateBps = targetBitrateBps;
        bitrateGovernor.reset(targetBitrateBps);
        expectedIdrUntilMs = SystemClock.elapsedRealtime() + 2000L;
        lastGovEventMs = 0L;
        lastGovThrottled = false;
        govDisabledLogged = false;
        synchronized (txLock) {
            txQueue.clear();
            txWaitingForIdr = false;
            lastTxOverflowIdrMs = 0L;
        }
        txDrops = 0L;
        txThread = new Thread(this::txLoop, "pn-cast-tx");
        txThread.setDaemon(true);
        txThread.start();
        codec.start();

        startControlListener();
        recordEvent("start", (hevc ? "HEVC " : "H264 ") + width + "x" + height + " " + (targetBitrateBps / 1_000_000) + "Mbps");
        Log.i(TAG, "started casting to " + targetLabel() + " surface=" + inputSurface);
        postStats("Started -> " + targetLabel() + "\nWaiting for first encoded frame...");
    }

    private MediaCodec createAndConfigure(String mime) throws IOException {
        int[] profiles = hevc
                ? new int[] {-1}
                : new int[] {
                        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
                        -1
                };
        int[] bitrateModes = preferCbr
                ? new int[] {
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                        -1
                }
                : new int[] {
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                        -1
                };
        boolean[] tryLatency = {true, false};
        String loggedVendorFor = "";
        RuntimeException last = null;
        for (int profile : profiles) {
            for (int brMode : bitrateModes) {
                for (boolean lat : tryLatency) {
                    MediaCodec mc = MediaCodec.createEncoderByType(mime);
                    MediaFormat fmt = MediaFormat.createVideoFormat(mime, width, height);
                    fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                    fmt.setInteger(MediaFormat.KEY_BIT_RATE, targetBitrateBps);
                    fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
                    fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3600);
                    fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
                    fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
                    fmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                    if (profile >= 0) {
                        fmt.setInteger(MediaFormat.KEY_PROFILE, profile);
                        fmt.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
                    }
                    if (brMode >= 0) {
                        fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, brMode);
                    }
                    if (lat && Build.VERSION.SDK_INT >= 29) {
                        fmt.setInteger(MediaFormat.KEY_LATENCY, 0);
                    }
                    boolean setQtiLowLat = false;
                    if (Build.VERSION.SDK_INT >= 31) {
                        try {
                            java.util.List<String> vp = mc.getSupportedVendorParameters();
                            StringBuilder sb = new StringBuilder();
                            boolean logThis = !mc.getName().equals(loggedVendorFor);
                            for (String p : vp) {
                                if (logThis) {
                                    String pl = p.toLowerCase(java.util.Locale.ROOT);
                                    if (pl.contains("low") || pl.contains("lat") || pl.contains("delay")
                                            || pl.contains("intra") || pl.contains("slice")
                                            || pl.contains("bitrate") || pl.contains("vbv")
                                            || pl.contains("qp") || pl.contains("rc")
                                            || pl.contains("peak") || pl.contains("max")
                                            || pl.contains("cap") || pl.contains("cbr")
                                            || pl.contains("vbr")) {
                                        if (sb.length() > 0) sb.append(", ");
                                        sb.append(p);
                                    }
                                }
                                if (p.equals("vendor.qti-ext-enc-low-latency.enable")) {
                                    fmt.setInteger(p, 1);
                                    setQtiLowLat = true;
                                }
                            }
                            if (logThis) {
                                loggedVendorFor = mc.getName();
                                if (sb.length() > 0) {
                                    Log.i(TAG, mc.getName() + " vendor params: [" + sb + "] setQtiLowLat=" + setQtiLowLat);
                                }
                            }
                        } catch (RuntimeException ignored) {}
                    }
                    try {
                        mc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                        encoderName = mc.getName();
                        encoderHw = mc.getCodecInfo().isHardwareAccelerated();
                        negotiatedProfile = profile;
                        negotiatedBrMode = brMode;
                        negotiatedLatency0 = lat;
                        negotiatedQtiLowLat = setQtiLowLat;
                        lastError = "";
                        Log.i(TAG, "configured " + mc.getName() + " mime=" + mime + " " + width + "x" + height
                                + " hw=" + encoderHw + " profile=" + profile + " gop=3600 brMode=" + brMode + " latency0=" + lat);
                        return mc;
                    } catch (RuntimeException e) {
                        last = e;
                        Log.w(TAG, "configure failed (profile=" + profile + ", brMode=" + brMode + ", latency0=" + lat + "): " + e.getMessage());
                        try { mc.release(); } catch (RuntimeException ignored) {}
                    }
                }
            }
        }
        throw new IOException("failed to configure encoder for " + mime, last);
    }

    private void startControlListener() {
        ctlThread = new Thread(() -> {
            try {
                try {
                    ctlSocket = new DatagramSocket(controlPort);
                } catch (SocketException bindErr) {
                    Log.w(TAG, "control port " + controlPort + " busy, falling back to ephemeral: " + bindErr.getMessage());
                    ctlSocket = new DatagramSocket();
                }
                try { ctlSocket.setTrafficClass(CastProtocol.IP_TOS_AC_VI); } catch (SocketException ignored) {}
                byte[] buf = new byte[64];
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                while (!stopped) {
                    ctlSocket.receive(pkt);
                    if (pkt.getLength() >= 4) {
                        int magic = ((buf[0] & 0xFF) << 24) | ((buf[1] & 0xFF) << 16)
                                | ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
                        if (magic == MAGIC_IDR) {
                            long nowMs = SystemClock.elapsedRealtime();
                            int res = idrMonitor.onTvIdrRequest(nowMs, traceStartMs);
                            if (res > 0) {
                                boolean record = idrMonitor.shouldRecordIdrEvent();
                                int n = idrMonitor.acceptedCount();
                                requestSyncFrame("tv-request", record, record && n > 3 ? "tv-request #" + n : "tv-request");
                                if (res == 2) {
                                    recordEvent("poor_quality", "pnid_burst");
                                    if (listener != null) {
                                        mainHandler.post(() -> { if (!stopped) listener.onPoorQuality(); });
                                    }
                                }
                            }
                        } else if (magic == MAGIC_DISCONNECT) {
                            InetAddress expected = targetAddr;
                            if (expected == null || pkt.getAddress().equals(expected)) {
                                recordEvent("remote_disconnect", "PNDC from TV");
                                Log.i(TAG, "received PNDC disconnect from TV " + pkt.getAddress().getHostAddress());
                                if (listener != null) {
                                    mainHandler.post(() -> { if (!stopped) listener.onRemoteDisconnect(); });
                                }
                            }
                        } else if (magic == MAGIC_REFRESH && pkt.getLength() >= 12) {
                            InetAddress expected = targetAddr;
                            if (expected == null || pkt.getAddress().equals(expected)) {
                                long rawNs = 0L;
                                for (int i = 0; i < 8; i++) {
                                    rawNs = (rawNs << 8) | (buf[4 + i] & 0xFFL);
                                }
                                long effNs = (rawNs >= MIN_REFRESH_NS && rawNs <= MAX_REFRESH_NS)
                                        ? rawNs
                                        : NOMINAL_60HZ_NS;
                                if (effNs != lastRemoteRefreshNs) {
                                    lastRemoteRefreshNs = effNs;
                                    recordEvent("pnrf", String.format(java.util.Locale.ROOT, "%.2fHz", 1e9 / effNs));
                                    Log.i(TAG, String.format(java.util.Locale.ROOT,
                                            "received PNRF refresh %.3f ms (%.2f Hz) from TV %s (raw=%.3f ms)",
                                            effNs / 1e6, 1e9 / effNs, pkt.getAddress().getHostAddress(), rawNs / 1e6));
                                    if (listener != null) {
                                        final long sendNs = effNs;
                                        mainHandler.post(() -> { if (!stopped) listener.onRemoteRefreshPeriod(sendNs); });
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (IOException e) {
                if (!stopped) Log.w(TAG, "control listener ended: " + e.getMessage());
            }
        }, "pn-cast-ctl");
        ctlThread.setDaemon(true);
        ctlThread.start();
    }

    /** Updates the live hardware encoder bitrate without restarting the stream. */
    public void setBitrateMbps(int mbps) {
        int br = CastPolicy.sanitizeBitrate(mbps);
        int nextBps = br * 1_000_000;
        int prevTarget = targetBitrateBps;
        boolean steppingUp = nextBps > prevTarget;
        targetBitrateBps = nextBps;
        Handler h = encHandler;
        if (stopped || h == null) return;
        h.post(() -> {
            MediaCodec mc = codec;
            if (stopped || mc == null) return;
            bitrateGovernor.reset(nextBps);
            appliedBitrateBps = nextBps;
            lastGovThrottled = false;
            govDisabledLogged = false;
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, nextBps);
                mc.setParameters(b);
                recordEvent("bitrate", br + "Mbps");
                Log.i(TAG, "updated encoder bitrate live to " + br + " Mbps");
                if (steppingUp) requestSyncFrame("bitrate-up");
            } catch (RuntimeException e) {
                Log.w(TAG, "setBitrateMbps failed: " + e.getMessage());
            }
        });
    }

    public void requestSyncFrame(String reason) {
        requestSyncFrame(reason, true, reason);
    }

    private void requestSyncFrame(String reason, boolean record, String eventDetail) {
        MediaCodec mc = codec;
        if (stopped || mc == null) return;
        expectedIdrUntilMs = SystemClock.elapsedRealtime() + 1000L;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            mc.setParameters(b);
            if (record) recordEvent("idr_req", eventDetail);
            Log.i(TAG, "requested IDR sync frame (" + reason + ")");
        } catch (RuntimeException e) {
            Log.w(TAG, "requestSyncFrame failed: " + e.getMessage());
        }
    }

    private void handleEncodedBuffer(ByteBuffer buf, MediaCodec.BufferInfo info) {
        buf.position(info.offset);
        buf.limit(info.offset + info.size);
        byte[] payload = new byte[info.size];
        buf.get(payload);

        long ptsUs = nowUs();
        boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
        boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

        if (isConfig) {
            if (!hevc) {
                payload = patchSpsAndLog(payload, "frame");
                recordEvent("sps_patch", "frame " + payload.length + "B");
            }
            codecConfig = payload;
            Log.i(TAG, "received CODEC_CONFIG frame: " + payload.length + " bytes hex=" + hexHead(payload, 16));
            enqueueFrame(0, payload, FLAG_CONFIG, ptsUs);
            return;
        }

        byte[] sendBuf = payload;
        byte flags = 0;
        if (isKey) {
            flags = FLAG_KEYFRAME;
            idrCount++;
            byte[] cfg = codecConfig;
            if (cfg != null && cfg.length > 0) {
                sendBuf = new byte[cfg.length + payload.length];
                System.arraycopy(cfg, 0, sendBuf, 0, cfg.length);
                System.arraycopy(payload, 0, sendBuf, cfg.length, payload.length);
            }
        }

        // Sample true encoder latency BEFORE enqueuing onto pn-cast-tx.
        long nowNs = SystemClock.elapsedRealtimeNanos();
        long monoUs = System.nanoTime() / 1000L;
        long bootUs = nowNs / 1000L;
        if (encClockMode == 0) {
            long dMono = monoUs - info.presentationTimeUs;
            long dBoot = bootUs - info.presentationTimeUs;
            if (Math.abs(dMono) < 5_000_000L) {
                encClockMode = 1;
                Log.i(TAG, String.format(java.util.Locale.ROOT,
                        "encoder timestamp clock=mono infoPtsUs=%d encLatencyMs=%.2f",
                        info.presentationTimeUs, dMono / 1000.0));
            } else if (Math.abs(dBoot) < 5_000_000L) {
                encClockMode = 2;
                Log.i(TAG, String.format(java.util.Locale.ROOT,
                        "encoder timestamp clock=boot infoPtsUs=%d encLatencyMs=%.2f",
                        info.presentationTimeUs, dBoot / 1000.0));
            } else {
                encClockMode = -1;
                Log.i(TAG, "encoder timestamp clock=unmatched infoPtsUs=" + info.presentationTimeUs
                        + " monoUs=" + monoUs + " bootUs=" + bootUs);
            }
        }
        if (encClockMode == 1 || encClockMode == 2) {
            long encUs = (encClockMode == 1 ? monoUs : bootUs) - info.presentationTimeUs;
            if (encUs >= 0 && encUs < 500_000L) {
                winEncSumUs += encUs;
                if (encUs < winEncMinUs) winEncMinUs = encUs;
                if (encUs > winEncMaxUs) winEncMaxUs = encUs;
                winEncCount++;
            }
        }

        int id = frameSeq++;
        enqueueFrame(id, sendBuf, flags, ptsUs);

        long nowMs = SystemClock.elapsedRealtime();
        boolean expectedKey = isKey && nowMs <= expectedIdrUntilMs;
        if (expectedKey) {
            expectedIdrUntilMs = 0L;
        }
        int nextGovBps = bitrateGovernor.onFrame(nowNs, sendBuf.length, isKey, expectedKey);
        if (nextGovBps > 0 && nextGovBps != appliedBitrateBps) {
            MediaCodec mc = codec;
            if (mc != null && !stopped) {
                try {
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, nextGovBps);
                    mc.setParameters(b);
                    appliedBitrateBps = nextGovBps;
                } catch (RuntimeException e) {
                    Log.w(TAG, "governor bitrate update failed: " + e.getMessage());
                }
            }
            if (bitrateGovernor.isDisabled() && !govDisabledLogged) {
                govDisabledLogged = true;
                recordEvent("gov_disabled", "unexpected_idr");
                Log.w(TAG, "bitrate governor auto-disabled after unexpected IDRs");
            } else {
                boolean throttled = bitrateGovernor.isThrottled();
                boolean transition = throttled != lastGovThrottled;
                lastGovThrottled = throttled;
                if (transition || nowMs - lastGovEventMs >= GOV_EVENT_MIN_INTERVAL_MS) {
                    lastGovEventMs = nowMs;
                    recordEvent("gov_bitrate", String.format(java.util.Locale.ROOT, "%.1fM", nextGovBps / 1e6));
                }
            }
        } else if (bitrateGovernor.isDisabled() && !govDisabledLogged) {
            govDisabledLogged = true;
            recordEvent("gov_disabled", "unexpected_idr");
            Log.w(TAG, "bitrate governor auto-disabled after unexpected IDRs");
        }

        totalFrames++;
        if (!firstFrameNotified) {
            firstFrameNotified = true;
            recordEvent("first_frame", sendBuf.length + "B");
            if (listener != null) {
                mainHandler.post(() -> { if (!stopped) listener.onFirstFrameSent(); });
            }
        }
        winFrames++;
        winBytes += sendBuf.length;
        if (lastOutputNs != 0) {
            long d = nowNs - lastOutputNs;
            if (d < winMinDeltaNs) winMinDeltaNs = d;
            if (d > winMaxDeltaNs) winMaxDeltaNs = d;
        }
        lastOutputNs = nowNs;

        long elapsedNs = nowNs - statWindowStartNs;
        if (elapsedNs >= 1_000_000_000L) {
            double secs = elapsedNs / 1e9;
            double fps = winFrames / secs;
            double kbps = (winBytes * 8.0) / 1000.0 / secs;
            double minMs = winMinDeltaNs == Long.MAX_VALUE ? 0.0 : winMinDeltaNs / 1e6;
            double maxMs = winMaxDeltaNs / 1e6;
            int avgBytes = winFrames > 0 ? (int) (winBytes / winFrames) : 0;
            double avgEncMs = winEncCount > 0 ? (winEncSumUs / (double) winEncCount) / 1000.0 : 0.0;
            double maxEncMs = winEncCount > 0 ? winEncMaxUs / 1000.0 : 0.0;
            lastFps = fps;
            lastEncMs = avgEncMs;
            recordTraceSample(fps, avgEncMs, maxEncMs, kbps, minMs, maxMs, idrCount);
            String encPart = winEncCount > 0
                    ? String.format(java.util.Locale.ROOT, "  enc=%.2fms (%.2f-%.2f)",
                            avgEncMs, winEncMinUs / 1000.0, winEncMaxUs / 1000.0)
                    : "";
            String govPart = appliedBitrateBps != targetBitrateBps
                    ? String.format(java.util.Locale.ROOT, "  gov=%.1fM", appliedBitrateBps / 1e6)
                    : "";
            long dropsNow = txDrops;
            String txDropPart = dropsNow > 0 ? "  txdrop=" + dropsNow : "";
            String summary = String.format(java.util.Locale.ROOT,
                    "fps=%.1f  kbps=%.0f  avg=%dB  delta=%.1f/%.1fms%s%s%s  total=%d  idr=%d",
                    fps, kbps, avgBytes, minMs, maxMs, encPart, govPart, txDropPart, totalFrames, idrCount);
            Log.i(TAG, "stats " + summary);
            postStats(summary);

            statWindowStartNs = nowNs;
            winFrames = 0;
            winBytes = 0;
            winMinDeltaNs = Long.MAX_VALUE;
            winMaxDeltaNs = 0;
            winEncSumUs = 0;
            winEncMinUs = Long.MAX_VALUE;
            winEncMaxUs = 0;
            winEncCount = 0;
        }
    }

    private void enqueueFrame(int frameId, byte[] data, byte flags, long ptsUs) {
        if (stopped || data == null || data.length == 0) return;
        boolean isConfig = (flags & FLAG_CONFIG) != 0;
        boolean isKey = (flags & FLAG_KEYFRAME) != 0;
        boolean needIdr = false;
        synchronized (txLock) {
            if (stopped) return;
            if (isConfig) {
                if (txQueue.size() >= TX_QUEUE_CAP) {
                    purgeOldestNonConfigLocked();
                }
                txQueue.addLast(new TxItem(frameId, data, flags, ptsUs, false));
                txLock.notifyAll();
                return;
            }
            if (isKey) {
                txWaitingForIdr = false;
                txDrops += purgeAllNonConfigLocked();
                txQueue.addLast(new TxItem(frameId, data, flags, ptsUs, false));
                txLock.notifyAll();
                return;
            }
            if (txWaitingForIdr) {
                txDrops++;
                return;
            }
            if (txQueue.size() >= TX_QUEUE_CAP) {
                int purged = purgeAllNonConfigLocked();
                txDrops += purged + 1;
                txWaitingForIdr = true;
                long nowMs = SystemClock.elapsedRealtime();
                if (nowMs - lastTxOverflowIdrMs >= TX_OVERFLOW_IDR_COOLDOWN_MS) {
                    lastTxOverflowIdrMs = nowMs;
                    needIdr = true;
                }
            } else {
                txQueue.addLast(new TxItem(frameId, data, flags, ptsUs, false));
                txLock.notifyAll();
            }
        }
        if (needIdr) {
            requestSyncFrame("tx-overflow");
        }
    }

    private void enqueuePrewarm(byte[] data) {
        if (stopped || data == null || data.length == 0) return;
        synchronized (txLock) {
            if (stopped || txQueue.size() >= TX_QUEUE_CAP) return;
            txQueue.addLast(new TxItem(0, data, (byte) 0, 0L, true));
            txLock.notifyAll();
        }
    }

    private int purgeAllNonConfigLocked() {
        int removed = 0;
        java.util.Iterator<TxItem> it = txQueue.iterator();
        while (it.hasNext()) {
            TxItem item = it.next();
            if (!item.isPrewarm && (item.flags & FLAG_CONFIG) == 0) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    private void purgeOldestNonConfigLocked() {
        java.util.Iterator<TxItem> it = txQueue.iterator();
        while (it.hasNext()) {
            TxItem item = it.next();
            if (!item.isPrewarm && (item.flags & FLAG_CONFIG) == 0) {
                it.remove();
                txDrops++;
                return;
            }
        }
    }

    private boolean txQueueHasMore() {
        synchronized (txLock) {
            return !txQueue.isEmpty();
        }
    }

    private void txLoop() {
        byte[] pktBuf = new byte[HEADER_BYTES + MAX_PAYLOAD];
        DatagramPacket reusedPkt = new DatagramPacket(pktBuf, 0);
        while (!stopped) {
            TxItem item;
            boolean backlog;
            synchronized (txLock) {
                while (!stopped && txQueue.isEmpty()) {
                    try {
                        txLock.wait();
                    } catch (InterruptedException e) {
                        if (stopped) return;
                    }
                }
                if (stopped) return;
                item = txQueue.pollFirst();
                backlog = !txQueue.isEmpty();
            }
            if (item == null) continue;
            if (item.isPrewarm) {
                DatagramSocket sock = dataSocket;
                InetAddress addr = targetAddr;
                if (stopped || sock == null || addr == null || sock.isClosed()) continue;
                try {
                    sock.send(new DatagramPacket(item.data, item.data.length, addr, controlPort));
                } catch (IOException ignored) {}
            } else {
                sendFrameOnTxThread(item.frameId, item.data, item.flags, item.ptsUs,
                        pktBuf, reusedPkt, backlog);
            }
        }
    }

    private void sendFrameOnTxThread(int frameId, byte[] data, byte flags, long ptsUs,
                                     byte[] pktBuf, DatagramPacket reusedPkt, boolean backlog) {
        DatagramSocket sock = dataSocket;
        InetAddress addr = targetAddr;
        if (stopped || sock == null || addr == null || data.length == 0) return;

        int fragCnt = (data.length + MAX_PAYLOAD - 1) / MAX_PAYLOAD;
        if (fragCnt > 65535) {
            Log.w(TAG, "frame too large to fragment: " + data.length + " bytes");
            return;
        }
        byte codecId = hevc ? CODEC_HEVC : CODEC_H264;
        boolean pace = !backlog && fragCnt > PACE_FRAG_THRESHOLD;
        long paceChunkNs = 0L;
        long frameStartNs = 0L;
        if (pace) {
            int chunks = Math.max(1, (fragCnt - 1) / 4);
            paceChunkNs = Math.min(PACE_MAX_CHUNK_NS, PACE_MAX_FRAME_NS / chunks);
            frameStartNs = System.nanoTime();
        }
        reusedPkt.setAddress(addr);
        reusedPkt.setPort(port);

        for (int i = 0; i < fragCnt; i++) {
            int off = i * MAX_PAYLOAD;
            int len = Math.min(MAX_PAYLOAD, data.length - off);
            putInt(pktBuf, 0, MAGIC_DATA);
            putInt(pktBuf, 4, frameId);
            putShort(pktBuf, 8, (short) i);
            putShort(pktBuf, 10, (short) fragCnt);
            pktBuf[12] = flags;
            pktBuf[13] = codecId;
            pktBuf[14] = 0;
            pktBuf[15] = 0;
            putLong(pktBuf, 16, ptsUs);
            System.arraycopy(data, off, pktBuf, HEADER_BYTES, len);
            reusedPkt.setLength(HEADER_BYTES + len);
            try {
                sock.send(reusedPkt);
            } catch (IOException e) {
                if (!stopped) Log.w(TAG, "udp send failed: " + e.getMessage());
                return;
            }
            if (pace && (i & 3) == 3 && i + 1 < fragCnt) {
                if (stopped) return;
                if (txQueueHasMore()) {
                    pace = false;
                } else {
                    long targetNs = frameStartNs + ((i / 4) + 1L) * paceChunkNs;
                    long waitNs = targetNs - System.nanoTime();
                    if (waitNs > 0L) {
                        java.util.concurrent.locks.LockSupport.parkNanos(waitNs);
                    }
                }
            }
        }
    }

    private void postStats(String summary) {
        if (listener == null) return;
        mainHandler.post(() -> { if (!stopped) listener.onStats(summary); });
    }

    private static long nowUs() {
        return SystemClock.elapsedRealtimeNanos() / 1000L;
    }

    private static String hexHead(byte[] b, int max) {
        int n = Math.min(b.length, max);
        StringBuilder sb = new StringBuilder(n * 3);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(java.util.Locale.ROOT, "%02x", b[i] & 0xFF));
        }
        return sb.toString();
    }

    private static void putShort(byte[] b, int o, short v) {
        b[o] = (byte) ((v >>> 8) & 0xFF);
        b[o + 1] = (byte) (v & 0xFF);
    }

    private static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) ((v >>> 24) & 0xFF);
        b[o + 1] = (byte) ((v >>> 16) & 0xFF);
        b[o + 2] = (byte) ((v >>> 8) & 0xFF);
        b[o + 3] = (byte) (v & 0xFF);
    }

    private static void putLong(byte[] b, int o, long v) {
        for (int i = 0; i < 8; i++) b[o + i] = (byte) ((v >>> (56 - 8 * i)) & 0xFF);
    }

    /** Sends a {@code PNPR} cold shader-prewarm heartbeat via the single-writer TX thread. */
    public void sendPrewarmHeartbeat(int done, int total, String gameTitle) {
        if (stopped || targetAddr == null) return;
        byte[] pkt = CastProtocol.encodePrewarm(done, total, gameTitle);
        enqueuePrewarm(pkt);
    }

    private static byte[] patchSpsAndLog(byte[] cfg, String source) {
        byte[] patched = H264SpsPatcher.patchAnnexB(cfg);
        if (patched != cfg) {
            H264SpsPatcher.SpsInfo info = H264SpsPatcher.inspectSps(patched);
            Log.i(TAG, "patched SPS VUI (" + source + "): " + cfg.length + "->" + patched.length
                    + "B bt709=" + (info.colorPrimaries == 1 && info.matrixCoefficients == 1)
                    + " fullRange=" + info.fullRange
                    + " reorder=" + info.maxNumReorderFrames
                    + " decBuf=" + info.maxDecFrameBuffering);
        }
        return patched;
    }

    private static WifiManager.WifiLock acquireWifiLock(Context app) {
        if (app == null) return null;
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm == null) return null;
            WifiManager.WifiLock lock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, TAG);
            lock.setReferenceCounted(false);
            lock.acquire();
            return lock;
        } catch (RuntimeException e) {
            Log.w(TAG, "no wifi low-latency lock: " + e.getMessage());
            return null;
        }
    }

    /**
     * Call ONLY after {@code Native.setSurface(...)} has detached Vulkan from {@link #inputSurface()}.
     */
    public void stop() {
        stop(true);
    }

    /**
     * Stops the encoder and sockets. When {@code sendDisconnect} is true, sends a 3-packet
     * {@code PNDC} burst asynchronously so the TV receiver immediately returns to its idle screen
     * without triggering {@code NetworkOnMainThreadException}.
     */
    public void stop(boolean sendDisconnect) {
        if (stopped) return;
        stopped = true;
        recordEvent("stop", "frames=" + totalFrames + " idr=" + idrCount);
        InetAddress dcAddr = sendDisconnect ? targetAddr : null;
        int dcPort = controlPort;
        Log.i(TAG, "stopping cast (totalFrames=" + totalFrames + ", idrCount=" + idrCount + ", sendDc=" + (dcAddr != null) + ")");
        if (dcAddr != null) {
            sendDisconnectBurst(dcAddr, dcPort);
        }
        if (wifiLock != null) {
            try { wifiLock.release(); } catch (RuntimeException ignored) {}
            wifiLock = null;
        }
        synchronized (txLock) {
            txQueue.clear();
            txLock.notifyAll();
        }
        if (txThread != null) {
            txThread.interrupt();
            txThread = null;
        }
        if (ctlSocket != null) { ctlSocket.close(); ctlSocket = null; }
        if (dataSocket != null) { dataSocket.close(); dataSocket = null; }
        if (codec != null) {
            try { codec.stop(); } catch (RuntimeException ignored) {}
            try { codec.release(); } catch (RuntimeException ignored) {}
            codec = null;
        }
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (RuntimeException ignored) {}
            inputSurface = null;
        }
        if (encThread != null) {
            encThread.quitSafely();
            encThread = null;
        }
    }

    private static void sendDisconnectBurst(InetAddress addr, int controlPort) {
        Thread t = new Thread(() -> {
            byte[] payload = CastProtocol.encodeControlPacket(MAGIC_DISCONNECT);
            try (DatagramSocket sock = new DatagramSocket()) {
                try { sock.setTrafficClass(CastProtocol.IP_TOS_AC_VI); } catch (SocketException ignored) {}
                for (int i = 0; i < DISCONNECT_BURST_COUNT; i++) {
                    sock.send(new DatagramPacket(payload, payload.length, addr, controlPort));
                    if (i + 1 < DISCONNECT_BURST_COUNT) {
                        try { Thread.sleep(DISCONNECT_BURST_SPACING_MS); } catch (InterruptedException ignored) { break; }
                    }
                }
                Log.i(TAG, "sent PNDC disconnect burst to " + addr.getHostAddress() + ":" + controlPort);
            } catch (IOException e) {
                Log.w(TAG, "PNDC disconnect burst failed: " + e.getMessage());
            }
        }, "pn-cast-dc");
        t.setDaemon(true);
        t.start();
    }
}
