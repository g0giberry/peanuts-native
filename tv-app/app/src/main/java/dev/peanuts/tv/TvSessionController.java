// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TransportInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.util.LongSparseArray;
import android.view.Surface;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.peanuts.tv.TvReceiverPolicy.LatencyPreset;
import dev.peanuts.tv.TvReceiverPolicy.StreamState;

/**
 * Headless transport, session-lock, decoder, frame-pacer, and AudioTrack controller for Peanuts TV.
 * Separated from {@link MainActivity} so UI stays lean ahead of Phase 5 diagnostics and Phase 6a Rust transport.
 */
final class TvSessionController {
    private static final String TAG = "PeanutsTv";
    static final int DATA_PORT = 5004;
    static final int CONTROL_PORT = 5005;
    static final int AUDIO_PORT = 5006;

    private static final int HEADER_BYTES = TvReceiverPolicy.DATA_HEADER_BYTES;
    private static final int AUDIO_HEADER_BYTES = TvReceiverPolicy.AUDIO_HEADER_BYTES;
    private static final byte FLAG_CONFIG = 1;
    private static final byte FLAG_KEYFRAME = 2;
    private static final byte CODEC_HEVC = 1;

    interface Listener {
        void onBeaconState(boolean active, String displayName);
        void onStateChanged(StreamState state);
        void onPrewarmProgress(int done, int total, String gameTitle);
        void onVideoLocked();
        void onPausedCountdown(int remainSec, String sender);
        void onHudStats(String hudText);
        void onTopToast(String message);
        void onResetToIdle();
    }

    private final Context app;
    private final Listener listener;
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pn-tv-reset");
        t.setDaemon(true);
        return t;
    });

    private volatile LatencyPreset latencyPreset;
    private final TvReceiverPolicy.AudioBufferTuner audioTuner;
    private final TvFramePacer framePacer;
    private volatile int beaconW = 1920;
    private volatile int beaconH = 1080;
    private volatile int beaconFps = 60;
    private volatile String tvGpuSummary = "";
    private final AtomicBoolean gpuProbeStarted = new AtomicBoolean(false);
    private final AtomicBoolean pendingAuto720pHint = new AtomicBoolean(false);

    private volatile Surface surface;
    private volatile boolean running;
    private volatile StreamState streamState = StreamState.IDLE;
    private volatile int sessionEpoch;
    private volatile long activeSessionId;
    private volatile long lastVideoPacketMs;
    private volatile long lastPrewarmMs;
    private volatile InetAddress lastSenderAddr;
    private volatile String lastSender = "none";
    private volatile InetAddress lastDisconnectedSender;
    private volatile long lastDisconnectMs;

    private TvCastBeacon beacon;
    private WifiManager.WifiLock wifiLock;
    private Thread rxThread;
    private Thread ctlThread;
    private Thread audThread;
    private Thread drainThread;
    private DatagramSocket rxSocket;
    private DatagramSocket ctlSocket;
    private volatile DatagramChannel audChannel;
    private volatile Selector audSelector;
    private volatile int audioSessionEpoch;

    // Dedicated lifecycle lock (never synchronize on Activity.this)
    private final Object resetLock = new Object();
    // Serializes 1 Hz stats/trace/notice emission between drainLoop and watchdog tick
    private final Object reportLock = new Object();

    // Audio state guarded by audioLock (leaf lock; never acquire statsLock inside)
    private final Object audioLock = new Object();
    private AudioTrack audioTrack;
    private int audioRate;
    private int audioBufMs;
    private String audioPresetKey = "";
    private boolean audioPlaying;
    private int audioPrefillPkts;
    private boolean audioFadeInNeeded = true;
    private long lastAudioPktMs;
    private long audioWrittenFrames;
    private long audioPlayedFrames;
    private int audioLastHead;
    private int audioUnderrunAccum;
    private int audioTrackUnderrunBase;
    private int lastAudLoopUnderruns;
    private long lastAudRecoveryMs;

    // Decoder state guarded by codecLock
    private final Object codecLock = new Object();
    private MediaCodec codec;
    private int activeCodecId = -1;
    private byte[] activeConfig;
    private byte[] cachedConfig;
    private int videoW = 1920;
    private int videoH = 1080;

    // Telemetry guarded by statsLock
    private final LongSparseArray<Long> submitTimesNs = new LongSparseArray<>();
    private final Object statsLock = new Object();
    private long winStartNs;
    private int winPresented;
    private int winSuperseded;
    private long winBytes;
    private long winDrops;
    private long winNetDrops;
    private long winDecDrops;
    private long winDecodeSumNs;
    private long winDecodeMinNs = Long.MAX_VALUE;
    private long winDecodeMaxNs;
    private long winAudPkts;
    private long winAudBytes;
    private long winAudDrops;
    private long lastIdrReqMs;
    private boolean presentedInEpoch;

    private volatile long vsyncPhaseNs;
    private volatile long vsyncPeriodNs = TvFramePacer.DEFAULT_VSYNC_PERIOD_NS;
    private volatile long lastSentRefreshNs;
    private volatile long lastRefreshSendMs;

    // Non-PII diagnostics snapshot for PNST replies
    private volatile String decoderName = "";
    private volatile boolean decoderHw;
    private volatile boolean decoderLowLatency;
    private volatile boolean decoderVendorHints;
    private volatile int decoderOpRate;
    private volatile int decoderCap1080p60 = -1;
    private volatile double lastWinFps;
    private volatile double lastWinDecodeMs;
    private volatile double lastWinMbps;
    private volatile long totalDrops;
    private volatile long totalNetDrops;
    private volatile long totalDecDrops;
    private volatile long totalSuperseded;
    private volatile long totalSlips;
    private volatile long totalAudDrops;
    private volatile long totalAudTrims;
    private long totalAudTrimEvents;
    private volatile long totalIdrReqs;
    private volatile int lastAudUnderruns;
    private volatile int lastAudPerfMode = -1;
    private volatile String decoderColorSummary = "";
    private volatile String lastError = "";
    private volatile String displayModeSummary = "";
    private volatile String probedDecoderName;
    private volatile boolean probedDecoderHw;

    private static final class LastSessionSnapshot {
        final boolean valid;
        final double fps;
        final double decodeMs;
        final double mbps;
        final long drops;
        final long netDrops;
        final long decDrops;
        final long sup;
        final long slips;
        final int step;
        final long audDrops;
        final long audTrims;
        final int audUnderruns;
        final int audPerfMode;
        final int audBufMs;
        final int pacerCushionMs;
        final String color;
        final long idrReqs;

        LastSessionSnapshot(boolean valid, double fps, double decodeMs, double mbps,
                            long drops, long netDrops, long decDrops, long sup, long slips, int step,
                            long audDrops, long audTrims, int audUnderruns, int audPerfMode,
                            int audBufMs, int pacerCushionMs,
                            String color, long idrReqs) {
            this.valid = valid;
            this.fps = fps;
            this.decodeMs = decodeMs;
            this.mbps = mbps;
            this.drops = drops;
            this.netDrops = netDrops;
            this.decDrops = decDrops;
            this.sup = sup;
            this.slips = slips;
            this.step = step;
            this.audDrops = audDrops;
            this.audTrims = audTrims;
            this.audUnderruns = audUnderruns;
            this.audPerfMode = audPerfMode;
            this.audBufMs = audBufMs;
            this.pacerCushionMs = pacerCushionMs;
            this.color = color == null ? "" : color;
            this.idrReqs = idrReqs;
        }
    }

    private LastSessionSnapshot lastSessionSnapshot =
            new LastSessionSnapshot(false, 0.0, 0.0, 0.0, 0L, 0L, 0L, 0L, 0L, 1, 0L, 0L, 0, -1, 64, 10, "", 0L);

    // Rolling 120s streaming-health trace & discrete events (retained across resetToIdle for post-session Share)
    private static final int TV_TRACE_MAX = 120;
    private static final int TV_EVENT_MAX = 32;
    private static final long TRACE_SNAPSHOT_TTL_MS = 10_000L;
    private final Object traceLock = new Object();
    private final String[] traceRing = new String[TV_TRACE_MAX];
    private int tracePos;
    private int traceCount;
    private final String[] eventRing = new String[TV_EVENT_MAX];
    private int eventPos;
    private int eventCount;
    private volatile long traceSessionStartMs;
    private boolean traceActiveForSession;
    private TvFramePacer.CadenceSnapshot lastCadenceSnapshot =
            new TvFramePacer.CadenceSnapshot(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0);
    private int prevReportedStep = -1;
    private int prevReportedUnderruns;
    private long prevReportedIdrReqs;
    private final TvReceiverPolicy.QualityMonitor qualityMonitor = new TvReceiverPolicy.QualityMonitor();
    private final Object traceSnapLock = new Object();
    private int traceSnapshotSeq;
    private int traceSnapshotId;
    private byte[][] tracePages;
    private long traceSnapshotMs;

    TvSessionController(Context context, LatencyPreset initialPreset, Listener listener) {
        this.app = context.getApplicationContext();
        this.latencyPreset = initialPreset;
        this.audioTuner = new TvReceiverPolicy.AudioBufferTuner(initialPreset);
        this.framePacer = new TvFramePacer(initialPreset.videoCushionMs);
        this.listener = listener;
    }

    StreamState state() { return streamState; }
    String lastSender() { return lastSender; }
    boolean isRunning() { return running; }

    void setLatencyPreset(LatencyPreset preset) {
        this.latencyPreset = preset;
        this.audioTuner.setPreset(preset);
        this.framePacer.setCushionMs(preset.videoCushionMs);
    }

    void updateDisplaySummary(String summary) {
        this.displayModeSummary = summary == null ? "" : summary;
    }

    void updateDisplayMode(int width, int height, float refreshHz) {
        if (width <= 0 || height <= 0) return;
        int[] mode = TvReceiverPolicy.sanitizeBeaconMode(width, height, refreshHz);
        beaconW = mode[0];
        beaconH = mode[1];
        beaconFps = mode[2];
        TvCastBeacon b = beacon;
        if (b != null) b.updateMode(mode[0], mode[1], mode[2]);
    }

    void updateVsync(long frameTimeNanos, float refreshHz) {
        vsyncPhaseNs = frameTimeNanos;
        if (refreshHz >= 20f && refreshHz <= 240f) {
            vsyncPeriodNs = Math.round(1_000_000_000.0 / refreshHz);
        }
    }

    void setSurface(Surface s) {
        this.surface = s;
    }

    void start() {
        stop();
        running = true;
        winStartNs = SystemClock.elapsedRealtimeNanos();
        beacon = new TvCastBeacon(app, DATA_PORT, CONTROL_PORT, AUDIO_PORT, beaconW, beaconH, beaconFps, "h264",
                (active, displayName, serviceName) -> listener.onBeaconState(active, displayName));
        beacon.start();
        if (gpuProbeStarted.compareAndSet(false, true)) {
            bgExec.execute(() -> tvGpuSummary = TvGpuProbe.probe(app));
        }

        rxThread = new Thread(this::receiveLoop, "pn-tv-rx");
        rxThread.start();
        ctlThread = new Thread(this::controlReceiveLoop, "pn-tv-ctl");
        ctlThread.start();
        audThread = new Thread(this::audioReceiveLoop, "pn-tv-aud");
        audThread.start();
    }

    void stop() {
        running = false;
        releaseWifiLock();
        if (beacon != null) {
            beacon.stop();
            beacon = null;
        }
        if (rxSocket != null) { rxSocket.close(); rxSocket = null; }
        if (ctlSocket != null) { ctlSocket.close(); ctlSocket = null; }
        Selector sel = audSelector;
        if (sel != null) sel.wakeup();
        joinQuietly(rxThread); rxThread = null;
        joinQuietly(ctlThread); ctlThread = null;
        joinQuietly(audThread); audThread = null;
        stopAudioTrack();
        stopDecoder();
    }

    void shutdown() {
        stop();
        bgExec.shutdownNow();
    }

    void requestIdrNow() {
        InetAddress sender = lastSenderAddr;
        if (sender != null) bgExec.execute(() -> requestIdr(sender));
    }

    void disconnectToIdle(String reason) {
        InetAddress sender = lastSenderAddr;
        if (sender != null) sendDisconnectBurst(sender);
        bgExec.execute(() -> resetToIdle(reason));
    }

    void evaluateWatchdogTick() {
        if (!running) return;
        StreamState cur = streamState;
        if (cur == StreamState.IDLE) return;
        long nowMs = SystemClock.elapsedRealtime();
        if (cur == StreamState.PREPARING) {
            StreamState next = TvReceiverPolicy.evaluatePreparingTimeout(nowMs, lastPrewarmMs);
            if (next == StreamState.IDLE) {
                Log.i(TAG, "preparing timeout; returning to idle");
                bgExec.execute(() -> resetToIdle("preparing-timeout"));
            }
            return;
        }
        long lastMs = lastVideoPacketMs;
        StreamState next = TvReceiverPolicy.evaluateWatchdog(cur, nowMs, lastMs);
        if (next == StreamState.PAUSED_WAIT) {
            if (cur != StreamState.PAUSED_WAIT) {
                recordTraceEvent("watchdog_pause", "no video >=2s");
                setState(StreamState.PAUSED_WAIT);
            }
            long remainMs = Math.max(0L, TvReceiverPolicy.STREAM_IDLE_TIMEOUT_MS - (nowMs - lastMs));
            listener.onPausedCountdown((int) Math.ceil(remainMs / 1000.0), lastSender);
        } else if (next == StreamState.IDLE) {
            Log.i(TAG, "stream idle timeout; returning to idle");
            recordTraceEvent("watchdog_idle", "idle timeout");
            bgExec.execute(() -> resetToIdle("idle-timeout"));
        } else if (cur == StreamState.STREAMING && next == StreamState.STREAMING) {
            // Keep stats, traceRing, and poor-quality toast alive during total video freezes.
            bgExec.execute(this::maybeReportStats);
        }
    }

    private void setState(StreamState next) {
        if (streamState == next) return;
        streamState = next;
        listener.onStateChanged(next);
    }

    void resetToIdle(String reason) {
        synchronized (resetLock) {
            if (streamState == StreamState.IDLE && codec == null && audioTrack == null && activeSessionId == 0L) {
                return;
            }
            Log.i(TAG, "resetToIdle (" + reason + ", sender=" + lastSender + ")");
            TvFramePacer.CadenceSnapshot finalCad = framePacer.cadenceSnapshot();
            int finalStep = framePacer.stepVsyncs();
            int finalAudBufMs = audioTuner.effectiveBufferMs();
            int finalCushMs = framePacer.effectiveCushionMs();
            synchronized (traceLock) {
                if (finalCad.samples > 0 || lastCadenceSnapshot.samples == 0) {
                    lastCadenceSnapshot = finalCad;
                }
                if (finalCad.samples > 0 || lastWinFps > 0.0 || totalDrops > 0L || totalIdrReqs > 0L) {
                    lastSessionSnapshot = new LastSessionSnapshot(
                            true, lastWinFps, lastWinDecodeMs, lastWinMbps,
                            totalDrops, totalNetDrops, totalDecDrops, totalSuperseded, totalSlips, finalStep,
                            totalAudDrops, totalAudTrims, lastAudUnderruns, lastAudPerfMode,
                            finalAudBufMs, finalCushMs,
                            decoderColorSummary, totalIdrReqs);
                }
                traceActiveForSession = false;
            }
            recordTraceEvent("reset_idle", reason);
            InetAddress prevSender = lastSenderAddr;
            if (prevSender != null) {
                lastDisconnectedSender = prevSender;
                lastDisconnectMs = SystemClock.elapsedRealtime();
            }
            sessionEpoch++;
            audioSessionEpoch++;
            pendingAuto720pHint.set(false);
            streamState = StreamState.IDLE;
            activeSessionId = 0L;
            lastSenderAddr = null;
            lastSender = "none";
            lastVideoPacketMs = 0L;
            lastPrewarmMs = 0L;
            cachedConfig = null;
            presentedInEpoch = false;

            releaseWifiLock();
            if (beacon != null) beacon.setBusy(false);
            stopAudioTrack();
            synchronized (audioLock) {
                audioUnderrunAccum = 0;
                audioTrackUnderrunBase = 0;
            }
            audioTuner.resetForSession();
            stopDecoder();
            framePacer.reset();
            lastSentRefreshNs = 0L;
            lastRefreshSendMs = 0L;
            lastWinFps = 0.0;
            lastWinDecodeMs = 0.0;
            lastWinMbps = 0.0;
            totalDrops = 0L;
            totalNetDrops = 0L;
            totalDecDrops = 0L;
            totalSuperseded = 0L;
            totalSlips = 0L;
            totalAudDrops = 0L;
            totalAudTrims = 0L;
            totalAudTrimEvents = 0L;
            totalIdrReqs = 0L;
            lastAudUnderruns = 0;
            lastAudPerfMode = -1;
            decoderColorSummary = "";
            prevReportedIdrReqs = 0L;
            qualityMonitor.reset();

            synchronized (statsLock) {
                submitTimesNs.clear();
                winStartNs = SystemClock.elapsedRealtimeNanos();
                winPresented = 0;
                winSuperseded = 0;
                winBytes = 0;
                winDrops = 0;
                winNetDrops = 0;
                winDecDrops = 0;
                winDecodeSumNs = 0;
                winDecodeMinNs = Long.MAX_VALUE;
                winDecodeMaxNs = 0;
                winAudPkts = 0;
                winAudBytes = 0;
                winAudDrops = 0;
            }
        }
        listener.onResetToIdle();
    }

    private void controlReceiveLoop() {
        try {
            ctlSocket = new DatagramSocket(CONTROL_PORT);
            setSocketTos(ctlSocket);
            Log.i(TAG, "control listening on UDP " + localIpv4() + ":" + CONTROL_PORT);
            byte[] buf = new byte[256];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            while (running) {
                ctlSocket.receive(pkt);
                int len = pkt.getLength();
                InetAddress from = pkt.getAddress();

                TvReceiverPolicy.HelloPacket hello = TvReceiverPolicy.decodeHello(buf, len);
                if (hello != null) {
                    handleHello(from, pkt.getPort(), hello);
                    continue;
                }

                TvReceiverPolicy.PrewarmPacket pr = TvReceiverPolicy.decodePrewarm(buf, len);
                if (pr != null) {
                    handlePrewarm(from, pr);
                    continue;
                }

                TvReceiverPolicy.StatsPacket statsReq = TvReceiverPolicy.decodeStatsRequest(buf, len);
                if (statsReq != null) {
                    handleStatsRequest(from, pkt.getPort(), statsReq);
                    continue;
                }

                TvReceiverPolicy.StatsTraceReq traceReq = TvReceiverPolicy.decodeStatsTraceRequest(buf, len);
                if (traceReq != null) {
                    handleStatsTraceRequest(from, pkt.getPort(), traceReq);
                    continue;
                }

                if (TvReceiverPolicy.isControlMagic(buf, len, TvReceiverPolicy.MAGIC_DISCONNECT)) {
                    InetAddress expected = lastSenderAddr;
                    if (streamState != StreamState.IDLE
                            && (expected == null || from.equals(expected))) {
                        Log.i(TAG, "received PNDC disconnect from " + from.getHostAddress());
                        recordTraceEvent("disconnect", "handheld-disconnect");
                        resetToIdle("handheld-disconnect");
                    }
                }
            }
        } catch (IOException e) {
            if (running) Log.w(TAG, "controlReceiveLoop stopped: " + e.getMessage());
        }
    }

    private void handleHello(InetAddress from, int fromPort, TvReceiverPolicy.HelloPacket hello) {
        boolean probeOnly = (hello.flags & TvReceiverPolicy.HELLO_FLAG_PROBE) != 0;
        int status;
        if (hello.version != TvReceiverPolicy.PROTOCOL_VERSION) {
            status = TvReceiverPolicy.HELLO_STATUS_VERSION_MISMATCH;
            if (!probeOnly) {
                Log.i(TAG, "PNHE version mismatch v=" + hello.version + " from " + from.getHostAddress());
            }
        } else {
            InetAddress owner = lastSenderAddr;
            boolean occupiedByOther = (streamState != StreamState.IDLE)
                    && owner != null && !owner.equals(from)
                    && (activeSessionId == 0L || activeSessionId != hello.sessionId);
            if (occupiedByOther) {
                status = TvReceiverPolicy.HELLO_STATUS_BUSY;
                if (!probeOnly) {
                    Log.i(TAG, "PNHE rejected (busy) from " + from.getHostAddress()
                            + " (active=" + owner.getHostAddress() + ")");
                }
            } else {
                status = TvReceiverPolicy.HELLO_STATUS_OK;
                if (!probeOnly) {
                    boolean sessionSwitch = activeSessionId != 0L
                            && activeSessionId != hello.sessionId
                            && streamState != StreamState.IDLE;
                    lastDisconnectMs = 0L;
                    lastDisconnectedSender = null;
                    pendingAuto720pHint.set((hello.flags & TvReceiverPolicy.HELLO_FLAG_AUTO_720P) != 0);
                    if (activeSessionId != hello.sessionId) {
                        audioSessionEpoch++;
                    }
                    if (sessionSwitch) {
                        resetSessionTelemetry("pnhe_session_switch");
                    } else {
                        beginTraceSession("pnhe");
                    }
                    activeSessionId = hello.sessionId;
                    lastSenderAddr = from;
                    lastSender = from.getHostAddress();
                    lastPrewarmMs = SystemClock.elapsedRealtime();
                    acquireWifiLock();
                    if (beacon != null) beacon.setBusy(true);
                    Log.i(TAG, "PNHE accepted sid=" + Long.toHexString(hello.sessionId)
                            + " from " + from.getHostAddress()
                            + (sessionSwitch ? " (session-switch)" : ""));
                }
            }
        }
        byte[] reply = TvReceiverPolicy.encodeHelloOk(
                TvReceiverPolicy.PROTOCOL_VERSION, status, hello.sessionId, vsyncPeriodNs);
        try {
            DatagramSocket s = ctlSocket;
            if (s != null && !s.isClosed()) {
                s.send(new DatagramPacket(reply, reply.length, from, fromPort));
            }
        } catch (IOException ignored) {}
    }

    private void handleStatsRequest(InetAddress from, int fromPort, TvReceiverPolicy.StatsPacket req) {
        String json = buildStatsJson();
        byte[] reply = TvReceiverPolicy.encodeStatsResponse(req.nonce, json);
        try {
            DatagramSocket s = ctlSocket;
            if (s != null && !s.isClosed()) {
                s.send(new DatagramPacket(reply, reply.length, from, fromPort));
            }
        } catch (IOException ignored) {}
    }

    private void handleStatsTraceRequest(InetAddress from, int fromPort, TvReceiverPolicy.StatsTraceReq req) {
        byte[] chunk = null;
        int snapId = 0;
        int pageCount = 0;
        int pageIdx = req.pageIdx;
        long nowMs = SystemClock.elapsedRealtime();
        synchronized (traceSnapLock) {
            if (pageIdx == 0) {
                String json = buildTraceJson();
                byte[] gz = TvReceiverPolicy.gzipUtf8(json);
                byte[][] pages = TvReceiverPolicy.splitTracePages(gz);
                traceSnapshotSeq++;
                if (traceSnapshotSeq == 0) traceSnapshotSeq = 1;
                traceSnapshotId = traceSnapshotSeq;
                tracePages = pages;
                traceSnapshotMs = nowMs;
                snapId = traceSnapshotId;
                pageCount = pages.length;
                if (pageCount > 0) chunk = pages[0];
            } else if (req.snapshotId == traceSnapshotId
                    && tracePages != null
                    && (nowMs - traceSnapshotMs) < TRACE_SNAPSHOT_TTL_MS
                    && pageIdx < tracePages.length) {
                snapId = traceSnapshotId;
                pageCount = tracePages.length;
                chunk = tracePages[pageIdx];
            }
        }
        if (pageCount == 0) pageIdx = 0;
        byte[] reply = TvReceiverPolicy.encodeStatsTracePage(req.nonce, snapId, pageIdx, pageCount, chunk);
        try {
            DatagramSocket s = ctlSocket;
            if (s != null && !s.isClosed()) {
                s.send(new DatagramPacket(reply, reply.length, from, fromPort));
            }
        } catch (IOException ignored) {}
    }

    private void beginTraceSession(String trigger) {
        synchronized (traceLock) {
            if (traceActiveForSession) return;
            traceActiveForSession = true;
            traceSessionStartMs = SystemClock.elapsedRealtime();
            tracePos = 0;
            traceCount = 0;
            eventPos = 0;
            eventCount = 0;
            prevReportedStep = -1;
            prevReportedUnderruns = 0;
            prevReportedIdrReqs = 0L;
            totalIdrReqs = 0L;
            totalNetDrops = 0L;
            totalDecDrops = 0L;
            qualityMonitor.reset();
            lastCadenceSnapshot = new TvFramePacer.CadenceSnapshot(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0);
            lastSessionSnapshot = new LastSessionSnapshot(false, 0.0, 0.0, 0.0, 0L, 0L, 0L, 0L, 0L, 1, 0L, 0L, 0, -1, 64, 10, "", 0L);
        }
        recordTraceEvent("session_start", trigger);
    }

    private void resetSessionTelemetry(String trigger) {
        synchronized (reportLock) {
            synchronized (statsLock) {
                submitTimesNs.clear();
                winStartNs = SystemClock.elapsedRealtimeNanos();
                winPresented = 0;
                winSuperseded = 0;
                winBytes = 0;
                winDrops = 0;
                winNetDrops = 0;
                winDecDrops = 0;
                winDecodeSumNs = 0;
                winDecodeMinNs = Long.MAX_VALUE;
                winDecodeMaxNs = 0;
                winAudPkts = 0;
                winAudBytes = 0;
                winAudDrops = 0;
            }
            synchronized (audioLock) {
                if (audioTrack != null) {
                    if (audioPlaying) {
                        try {
                            audioTrack.setVolume(0f);
                            audioTrack.pause();
                            audioTrack.flush();
                        } catch (RuntimeException ignored) {}
                    }
                    audioPlaying = false;
                    audioPrefillPkts = 0;
                    audioFadeInNeeded = true;
                    audioWrittenFrames = 0L;
                    audioPlayedFrames = 0L;
                    audioLastHead = 0;
                    audioTrackUnderrunBase = safeUnderrunCount(audioTrack);
                    lastAudLoopUnderruns = audioTrackUnderrunBase;
                } else {
                    audioTrackUnderrunBase = 0;
                    lastAudLoopUnderruns = 0;
                }
                audioUnderrunAccum = 0;
            }
            audioTuner.resetForSession();
            framePacer.resetCadenceAndAdaptation();
            lastWinFps = 0.0;
            lastWinDecodeMs = 0.0;
            lastWinMbps = 0.0;
            totalDrops = 0L;
            totalNetDrops = 0L;
            totalDecDrops = 0L;
            totalSuperseded = 0L;
            totalSlips = 0L;
            totalAudDrops = 0L;
            totalAudTrims = 0L;
            totalAudTrimEvents = 0L;
            totalIdrReqs = 0L;
            lastAudUnderruns = 0;
            prevReportedStep = -1;
            prevReportedUnderruns = 0;
            prevReportedIdrReqs = 0L;
            qualityMonitor.reset();
            synchronized (traceLock) {
                traceActiveForSession = true;
                traceSessionStartMs = SystemClock.elapsedRealtime();
                tracePos = 0;
                traceCount = 0;
                eventPos = 0;
                eventCount = 0;
                lastCadenceSnapshot = new TvFramePacer.CadenceSnapshot(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0);
                lastSessionSnapshot = new LastSessionSnapshot(false, 0.0, 0.0, 0.0, 0L, 0L, 0L, 0L, 0L, 1, 0L, 0L, 0, -1, 64, 10, "", 0L);
            }
            synchronized (traceSnapLock) {
                tracePages = null;
            }
        }
        recordTraceEvent("session_start", trigger);
    }

    private void recordTraceEvent(String kind, String detail) {
        String safeKind = kind == null ? "" : kind;
        String safeDetail = detail == null ? "" : detail;
        if (safeDetail.length() > 64) safeDetail = safeDetail.substring(0, 64);
        synchronized (traceLock) {
            long start = traceSessionStartMs;
            double tSec = start > 0L ? Math.max(0.0, (SystemClock.elapsedRealtime() - start) / 1000.0) : 0.0;
            String entry = String.format(Locale.ROOT, "[%.1f,\"%s\",\"%s\"]",
                    tSec, escapeJson(safeKind), escapeJson(safeDetail));
            eventRing[eventPos] = entry;
            eventPos = (eventPos + 1) % TV_EVENT_MAX;
            if (eventCount < TV_EVENT_MAX) eventCount++;
        }
    }

    private void recordTraceSample(double fps, int step, double decAvgMs, double decMaxMs, double leadMs,
                                   int sup, int slips, long drops, double mbps, double audMbps,
                                   long audDrops, int audUnder) {
        synchronized (traceLock) {
            long start = traceSessionStartMs;
            double tSec = start > 0L ? Math.max(0.0, (SystemClock.elapsedRealtime() - start) / 1000.0) : 0.0;
            String entry = String.format(Locale.ROOT,
                    "[%.1f,%.1f,%d,%.2f,%.2f,%.1f,%d,%d,%d,%.2f,%.2f,%d,%d]",
                    tSec, fps, step, decAvgMs, decMaxMs, leadMs, sup, slips, drops, mbps, audMbps, audDrops, audUnder);
            traceRing[tracePos] = entry;
            tracePos = (tracePos + 1) % TV_TRACE_MAX;
            if (traceCount < TV_TRACE_MAX) traceCount++;
        }
    }

    private TvFramePacer.CadenceSnapshot currentCadenceSnapshot() {
        TvFramePacer.CadenceSnapshot live = framePacer.cadenceSnapshot();
        synchronized (traceLock) {
            if (live.samples > 0) {
                lastCadenceSnapshot = live;
                return live;
            }
            return lastCadenceSnapshot;
        }
    }

    private String buildTraceJson() {
        TvFramePacer.CadenceSnapshot cad = currentCadenceSnapshot();
        StringBuilder sb = new StringBuilder(2048);
        synchronized (traceLock) {
            long start = traceSessionStartMs;
            double sessionSec = start > 0L ? Math.max(0.0, (SystemClock.elapsedRealtime() - start) / 1000.0) : 0.0;
            sb.append('{');
            sb.append("\"session_s\":").append(String.format(Locale.ROOT, "%.1f", sessionSec)).append(',');
            sb.append("\"cadence\":{");
            sb.append("\"samples\":").append(cad.samples).append(',');
            sb.append("\"on_cadence_pct\":").append(String.format(Locale.ROOT, "%.1f", cad.onCadencePct)).append(',');
            sb.append("\"iv_p50_ms\":").append(String.format(Locale.ROOT, "%.2f", cad.p50Ms)).append(',');
            sb.append("\"iv_p95_ms\":").append(String.format(Locale.ROOT, "%.2f", cad.p95Ms)).append(',');
            sb.append("\"iv_p99_ms\":").append(String.format(Locale.ROOT, "%.2f", cad.p99Ms)).append(',');
            sb.append("\"iv_max_ms\":").append(String.format(Locale.ROOT, "%.2f", cad.maxMs)).append(',');
            sb.append("\"step_changes\":").append(cad.stepChanges).append(',');
            sb.append("\"reanchors\":").append(cad.reanchors);
            sb.append("},");
            sb.append("\"fields\":[\"t_s\",\"fps\",\"step\",\"dec_avg\",\"dec_max\",\"lead_ms\",\"sup\",\"slip\",\"drops\",\"mbps\",\"aud_mbps\",\"adrop\",\"under\"],");
            sb.append("\"samples\":[");
            appendRing(sb, traceRing, tracePos, traceCount, TV_TRACE_MAX);
            sb.append("],\"events\":[");
            appendRing(sb, eventRing, eventPos, eventCount, TV_EVENT_MAX);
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

    private String buildStatsJson() {
        String decName = decoderName;
        boolean decHw = decoderHw;
        if (decName == null || decName.isEmpty()) {
            ensureProbedDecoder();
            decName = probedDecoderName == null ? "" : probedDecoderName;
            decHw = probedDecoderHw;
        }
        String tvBuild = "v" + BuildConfig.VERSION_NAME
                + " (" + BuildConfig.TV_BRANCH + "@" + BuildConfig.TV_COMMIT + ")";
        TvFramePacer.CadenceSnapshot cad = currentCadenceSnapshot();
        LastSessionSnapshot snap;
        synchronized (traceLock) {
            snap = lastSessionSnapshot;
        }
        boolean useSnap = streamState == StreamState.IDLE && snap.valid;
        String stateStr = useSnap ? "idle(last)" : streamState.name().toLowerCase(Locale.ROOT);
        double outFps = useSnap ? snap.fps : lastWinFps;
        double outDecMs = useSnap ? snap.decodeMs : lastWinDecodeMs;
        double outMbps = useSnap ? snap.mbps : lastWinMbps;
        long outDrops = Math.max(0L, useSnap ? snap.drops : totalDrops);
        long outNetDrops = Math.max(0L, useSnap ? snap.netDrops : totalNetDrops);
        long outDecDrops = Math.max(0L, useSnap ? snap.decDrops : totalDecDrops);
        long outSup = Math.max(0L, useSnap ? snap.sup : totalSuperseded);
        long outSlips = Math.max(0L, useSnap ? snap.slips : totalSlips);
        int outStep = useSnap ? snap.step : framePacer.stepVsyncs();
        long outAudDrops = Math.max(0L, useSnap ? snap.audDrops : totalAudDrops);
        long outAudTrims = Math.max(0L, useSnap ? snap.audTrims : totalAudTrims);
        int outAudUnder = Math.max(0, useSnap ? snap.audUnderruns : lastAudUnderruns);
        int outAudPerf = useSnap ? snap.audPerfMode : lastAudPerfMode;
        int outAudBufMs = useSnap ? snap.audBufMs : audioTuner.effectiveBufferMs();
        int outCushMs = useSnap ? snap.pacerCushionMs : framePacer.effectiveCushionMs();
        String outColor = useSnap ? snap.color : decoderColorSummary;
        long outIdrReqs = Math.max(0L, useSnap ? snap.idrReqs : totalIdrReqs);

        String cadPart = cad.samples > 0
                ? String.format(Locale.ROOT, " cad=%.1f%% p95=%.1fms reanch=%d",
                        cad.onCadencePct, cad.p95Ms, Math.max(0, cad.reanchors))
                : "";
        String tvPacer = String.format(Locale.ROOT,
                "state=%s preset=%s cush=%dms step=%d sup=%d slip=%d mbps=%.1f idr=%d%s",
                stateStr,
                latencyPreset.key,
                outCushMs,
                outStep,
                outSup,
                outSlips,
                Math.max(0.0, outMbps),
                outIdrReqs,
                cadPart);
        String tvAudio = "perf=" + outAudPerf
                + " buf=" + outAudBufMs
                + " adrop=" + outAudDrops
                + " atrim=" + outAudTrims
                + " under=" + outAudUnder;
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        appendJsonStr(sb, "tv_build", tvBuild, true);
        sb.append("\"protocol_v\":").append(BuildConfig.PROTOCOL_VERSION).append(',');
        appendJsonStr(sb, "tv_soc", resolveTvSoc(), true);
        appendJsonStr(sb, "tv_abi", resolvePrimaryAbi(), true);
        appendJsonStr(sb, "tv_gpu", tvGpuSummary, true);
        appendJsonStr(sb, "tv_net", resolveNetTransport(app), true);
        appendJsonStr(sb, "tv_display", displayModeSummary, true);
        appendJsonStr(sb, "decoder", decName, true);
        sb.append("\"decoder_hw\":").append(decHw ? "true" : "false").append(',');
        sb.append("\"tv_low_latency\":").append(decoderLowLatency ? "true" : "false").append(',');
        sb.append("\"tv_op_rate\":").append(decoderOpRate).append(',');
        sb.append("\"tv_vh\":").append(decoderVendorHints ? "true" : "false").append(',');
        int cap1080p60 = decoderCap1080p60;
        if (cap1080p60 >= 0) {
            sb.append("\"tv_1080p60\":").append(cap1080p60 == 1 ? "true" : "false").append(',');
        }
        appendJsonStr(sb, "tv_color", outColor, true);
        sb.append("\"tv_fps\":").append(String.format(Locale.ROOT, "%.1f", outFps)).append(',');
        sb.append("\"decode_ms\":").append(String.format(Locale.ROOT, "%.2f", outDecMs)).append(',');
        sb.append("\"drops\":").append(outDrops).append(',');
        sb.append("\"net_drops\":").append(outNetDrops).append(',');
        sb.append("\"dec_drops\":").append(outDecDrops).append(',');
        appendJsonStr(sb, "tv_pacer", tvPacer, true);
        sb.append("\"audio_underruns\":").append(outAudUnder).append(',');
        appendJsonStr(sb, "tv_audio", tvAudio, true);
        appendJsonStr(sb, "tv_last_error", lastError, false);
        sb.append('}');
        return sb.toString();
    }

    private void ensureProbedDecoder() {
        if (probedDecoderName != null) return;
        String found = "";
        boolean hw = false;
        try {
            MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for (MediaCodecInfo info : infos) {
                if (info.isEncoder()) continue;
                for (String t : info.getSupportedTypes()) {
                    if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(t)) {
                        boolean isHw = isDecoderHardwareAccelerated(info);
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
        probedDecoderName = found;
        probedDecoderHw = hw;
        if (decoderCap1080p60 < 0 && !found.isEmpty()) {
            try {
                MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
                for (MediaCodecInfo info : infos) {
                    if (!info.isEncoder() && found.equals(info.getName())) {
                        decoderCap1080p60 = probe1080p60Cap(info, MediaFormat.MIMETYPE_VIDEO_AVC);
                        break;
                    }
                }
            } catch (RuntimeException ignored) {}
        }
    }

    private static int probe1080p60Cap(MediaCodecInfo info, String mime) {
        if (info == null || mime == null) return -1;
        try {
            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
            MediaCodecInfo.VideoCapabilities vc = caps != null ? caps.getVideoCapabilities() : null;
            if (vc != null) {
                return vc.areSizeAndRateSupported(1920, 1080, 60.0) ? 1 : 0;
            }
        } catch (RuntimeException ignored) {}
        return -1;
    }

    private static String resolveTvSoc() {
        String chip = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE;
        if (chip == null || chip.isEmpty() || "unknown".equalsIgnoreCase(chip)) {
            chip = Build.HARDWARE == null ? "unknown" : Build.HARDWARE;
        }
        String mfg = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        return (mfg + " " + model + " / " + chip + " (API " + Build.VERSION.SDK_INT + ")").trim();
    }

    private static String resolvePrimaryAbi() {
        String[] abis = Build.SUPPORTED_ABIS;
        return (abis != null && abis.length > 0 && abis[0] != null) ? abis[0] : "unknown";
    }

    private static String resolveNetTransport(Context c) {
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            if (cm == null) return "unknown";
            Network net = cm.getActiveNetwork();
            if (net == null) return "none";
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null) return "unknown";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet";
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                WifiInfo wi = null;
                if (Build.VERSION.SDK_INT >= 29) {
                    TransportInfo ti = caps.getTransportInfo();
                    if (ti instanceof WifiInfo) wi = (WifiInfo) ti;
                }
                if (wi == null) {
                    wi = readLegacyWifiInfo(c);
                }
                int freq = wi != null ? wi.getFrequency() : -1;
                int link = wi != null ? wi.getLinkSpeed() : -1;
                int rssi = wi != null ? wi.getRssi() : -127;
                if ((rssi <= -127 || rssi >= 0) && Build.VERSION.SDK_INT >= 29) {
                    int sig = caps.getSignalStrength();
                    if (sig != Integer.MIN_VALUE) rssi = sig;
                }
                int std = (wi != null && Build.VERSION.SDK_INT >= 30) ? wi.getWifiStandard() : 0;
                return TvReceiverPolicy.formatWifiSummary(freq, link, rssi, std);
            }
            return "other";
        } catch (RuntimeException ignored) {
            return "unknown";
        }
    }

    @SuppressWarnings("deprecation")
    private static WifiInfo readLegacyWifiInfo(Context c) {
        try {
            WifiManager wm = c.getApplicationContext().getSystemService(WifiManager.class);
            return wm != null ? wm.getConnectionInfo() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String formatColorSummary(MediaFormat fmt) {
        if (fmt == null) return "";
        int std = fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD) ? fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD) : -1;
        int rng = fmt.containsKey(MediaFormat.KEY_COLOR_RANGE) ? fmt.getInteger(MediaFormat.KEY_COLOR_RANGE) : -1;
        int xfer = fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER) ? fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) : -1;
        if (std < 0 && rng < 0 && xfer < 0) return "";
        return "std=" + std + " rng=" + rng + " xfer=" + xfer;
    }

    private static void appendJsonStr(StringBuilder sb, String key, String value, boolean comma) {
        sb.append('"').append(key).append("\":\"").append(escapeJson(value)).append('"');
        if (comma) sb.append(',');
    }

    private static String escapeJson(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20) out.append(' ');
            else out.append(c);
        }
        return out.toString();
    }

    private void handlePrewarm(InetAddress from, TvReceiverPolicy.PrewarmPacket pr) {
        InetAddress owner = lastSenderAddr;
        if (streamState != StreamState.IDLE && owner != null && !owner.equals(from)) {
            return;
        }
        lastSenderAddr = from;
        lastSender = from.getHostAddress();
        lastPrewarmMs = SystemClock.elapsedRealtime();
        acquireWifiLock();
        if (beacon != null) beacon.setBusy(true);
        if (streamState != StreamState.PREPARING) {
            beginTraceSession("prewarm");
            presentedInEpoch = false;
            setState(StreamState.PREPARING);
        }
        listener.onPrewarmProgress(pr.done, pr.total, pr.title);
    }

    private void sendDisconnectBurst(InetAddress target) {
        if (target == null) return;
        byte[] payload = TvReceiverPolicy.encodeControlPacket(TvReceiverPolicy.MAGIC_DISCONNECT);
        Thread t = new Thread(() -> {
            try (DatagramSocket s = new DatagramSocket()) {
                setSocketTos(s);
                for (int i = 0; i < TvReceiverPolicy.DISCONNECT_BURST_COUNT; i++) {
                    s.send(new DatagramPacket(payload, payload.length, target, CONTROL_PORT));
                    if (i + 1 < TvReceiverPolicy.DISCONNECT_BURST_COUNT) {
                        try { Thread.sleep(TvReceiverPolicy.DISCONNECT_BURST_SPACING_MS); } catch (InterruptedException ignored) { break; }
                    }
                }
                Log.i(TAG, "sent PNDC disconnect burst to " + target.getHostAddress() + ":" + CONTROL_PORT);
            } catch (IOException e) {
                Log.w(TAG, "PNDC disconnect burst failed: " + e.getMessage());
            }
        }, "pn-tv-dc");
        t.setDaemon(true);
        t.start();
    }

    private void audioReceiveLoop() {
        DatagramChannel ch = null;
        Selector sel = null;
        try {
            ch = DatagramChannel.open(StandardProtocolFamily.INET);
            ch.configureBlocking(false);
            ch.setOption(StandardSocketOptions.SO_RCVBUF, 256 * 1024);
            try {
                ch.setOption(StandardSocketOptions.IP_TOS, TvReceiverPolicy.IP_TOS_AC_VI);
            } catch (IOException | RuntimeException ignored) {}
            ch.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[] {0, 0, 0, 0}), AUDIO_PORT));
            sel = Selector.open();
            ch.register(sel, SelectionKey.OP_READ);
            audChannel = ch;
            audSelector = sel;
            Log.i(TAG, "audio listening on UDP " + localIpv4() + ":" + AUDIO_PORT);

            final int BATCH_CAP = 64;
            final int RECOV_CAP = 16;
            final int MAX_DRAIN_READS = 512;
            final int FRAME_BYTES = 4;
            final int PKT_FRAMES = 240;

            ByteBuffer rxBb = ByteBuffer.allocate(2048);
            byte[][] batchBuf = new byte[BATCH_CAP][2048];
            int[] batchLens = new int[BATCH_CAP];
            int[] batchSeqs = new int[BATCH_CAP];
            int[] batchRates = new int[BATCH_CAP];
            int[] order = new int[BATCH_CAP];
            int[] validIdx = new int[BATCH_CAP];

            byte[][] recovBuf = new byte[RECOV_CAP][2048];
            int[] recovLens = new int[RECOV_CAP];
            int[] recovRates = new int[RECOV_CAP];
            int recovHead = 0;
            int recovCount = 0;
            long recovStartMs = 0L;
            boolean inRecovery = false;

            boolean hasLastSeq = false;
            int lastSeq = 0;
            int prevAudEpoch = audioSessionEpoch;
            List<String[]> pendingEvents = new ArrayList<>(4);

            while (running) {
                int timeoutMs = inRecovery ? (int) TvReceiverPolicy.AUDIO_BURST_SETTLE_MS : 50;
                int ready = sel.select(timeoutMs);
                sel.selectedKeys().clear();
                if (!running) break;

                int localAudEpoch = audioSessionEpoch;
                if (localAudEpoch != prevAudEpoch) {
                    prevAudEpoch = localAudEpoch;
                    hasLastSeq = false;
                    lastSeq = 0;
                    inRecovery = false;
                    recovCount = 0;
                    recovHead = 0;
                }

                long nowMs = SystemClock.elapsedRealtime();
                int batchHead = 0;
                int batchCount = 0;
                int trimmed = 0;
                int reads = 0;
                StreamState curState = streamState;
                InetAddress owner = lastSenderAddr;

                while (reads < MAX_DRAIN_READS) {
                    rxBb.clear();
                    SocketAddress sa = ch.receive(rxBb);
                    if (sa == null) break;
                    reads++;
                    int len = rxBb.position();
                    if (len <= AUDIO_HEADER_BYTES) continue;
                    byte[] raw = rxBb.array();
                    if (TvReceiverPolicy.getInt(raw, 0) != TvReceiverPolicy.MAGIC_AUDIO) continue;
                    if (curState == StreamState.IDLE || curState == StreamState.PREPARING) continue;
                    if (!(sa instanceof InetSocketAddress)) continue;
                    InetAddress from = ((InetSocketAddress) sa).getAddress();
                    if (owner != null && !owner.equals(from)) continue;
                    int rate = TvReceiverPolicy.getInt(raw, 8);
                    int chCount = raw[12] & 0xFF;
                    int pcmBytes = (len - AUDIO_HEADER_BYTES) & ~3;
                    if (rate <= 0 || chCount != 2 || pcmBytes <= 0) continue;

                    int slot;
                    if (batchCount < BATCH_CAP) {
                        slot = (batchHead + batchCount) % BATCH_CAP;
                        batchCount++;
                    } else {
                        slot = batchHead;
                        batchHead = (batchHead + 1) % BATCH_CAP;
                        trimmed++;
                    }
                    System.arraycopy(raw, 0, batchBuf[slot], 0, AUDIO_HEADER_BYTES + pcmBytes);
                    batchLens[slot] = pcmBytes;
                    batchSeqs[slot] = TvReceiverPolicy.getInt(raw, 4);
                    batchRates[slot] = rate;
                }

                // Insertion-sort drained batch by wrap-safe sequence number (O(n) when ordered).
                for (int i = 0; i < batchCount; i++) {
                    int idx = (batchHead + i) % BATCH_CAP;
                    int seq = batchSeqs[idx];
                    int j = i - 1;
                    while (j >= 0 && TvReceiverPolicy.compareAudioSeq(batchSeqs[order[j]], seq) > 0) {
                        order[j + 1] = order[j];
                        j--;
                    }
                    order[j + 1] = idx;
                }

                int validCount = 0;
                for (int i = 0; i < batchCount; i++) {
                    int idx = order[i];
                    int seq = batchSeqs[idx];
                    if (TvReceiverPolicy.isStaleAudioSeq(hasLastSeq, lastSeq, seq)) {
                        continue;
                    }
                    hasLastSeq = true;
                    lastSeq = seq;
                    validIdx[validCount++] = idx;
                }

                LatencyPreset preset = latencyPreset;
                int effBufMs = audioTuner.effectiveBufferMs();
                int targetPrefill = Math.min(RECOV_CAP, Math.max(1, audioTuner.effectivePrefillPkts()));
                int pktsWrote = 0;
                long bytesWrote = 0L;
                int pktsDropped = 0;
                while (recovCount > targetPrefill) {
                    recovHead = (recovHead + 1) % RECOV_CAP;
                    recovCount--;
                    trimmed++;
                }

                if (validCount == 0) {
                    if (inRecovery && TvReceiverPolicy.shouldCommitAudioRecovery(
                            recovCount, targetPrefill, ready == 0, nowMs - recovStartMs)) {
                        int[] res = commitAudioRecovery(recovBuf, recovLens, recovRates,
                                recovHead, recovCount, RECOV_CAP, preset, nowMs, pendingEvents);
                        pktsWrote += res[0];
                        bytesWrote += res[1];
                        pktsDropped += res[2];
                        inRecovery = false;
                        recovCount = 0;
                        recovHead = 0;
                    } else if (lastAudioPktMs > 0L
                            && (nowMs - lastAudioPktMs) >= TvReceiverPolicy.AUDIO_SILENCE_PAUSE_MS) {
                        boolean pausedAny = false;
                        synchronized (audioLock) {
                            if (audioTrack != null && audioPlaying) {
                                try {
                                    audioTrack.setVolume(0f);
                                    audioTrack.pause();
                                    audioTrack.flush();
                                } catch (RuntimeException ignored) {}
                                audioPlaying = false;
                                audioPrefillPkts = 0;
                                audioFadeInNeeded = true;
                                audioWrittenFrames = 0L;
                                audioPlayedFrames = 0L;
                                audioLastHead = 0;
                                pausedAny = true;
                            }
                        }
                        if (pausedAny || inRecovery) {
                            inRecovery = false;
                            recovCount = 0;
                            recovHead = 0;
                            hasLastSeq = false;
                            lastSeq = 0;
                        }
                    }
                } else {
                    boolean needRecovery = inRecovery;
                    if (!needRecovery) {
                        long gapMs = lastAudioPktMs > 0L ? (nowMs - lastAudioPktMs) : 0L;
                        synchronized (audioLock) {
                            boolean playing = audioTrack != null && audioPlaying;
                            boolean trackNeedsRebuild = audioTrack != null
                                    && (audioBufMs != effBufMs || !preset.key.equals(audioPresetKey));
                            int underrunDelta = 0;
                            if (audioTrack != null) {
                                try {
                                    int curUnder = audioTrack.getUnderrunCount();
                                    if ((nowMs - lastAudRecoveryMs) < TvReceiverPolicy.AUDIO_UNDERRUN_COOLDOWN_MS) {
                                        // Absorb FastMixer's post-flush underrun reporting lag cleanly.
                                        lastAudLoopUnderruns = curUnder;
                                    } else {
                                        if (curUnder > lastAudLoopUnderruns) {
                                            underrunDelta = curUnder - lastAudLoopUnderruns;
                                        }
                                        lastAudLoopUnderruns = curUnder;
                                    }
                                } catch (RuntimeException ignored) {}
                            }
                            needRecovery = trackNeedsRebuild || TvReceiverPolicy.shouldEnterAudioRecovery(
                                    playing, gapMs, effBufMs, validCount, targetPrefill, underrunDelta);
                            if (!needRecovery && underrunDelta > 0) {
                                audioFadeInNeeded = true;
                            } else if (needRecovery && playing) {
                                // Pause & flush immediately so AudioTrack does not keep draining dry during burst-settle.
                                try {
                                    audioTrack.setVolume(0f);
                                    audioTrack.pause();
                                    audioTrack.flush();
                                } catch (RuntimeException ignored) {}
                                audioPlaying = false;
                                audioPrefillPkts = 0;
                                audioFadeInNeeded = true;
                                audioWrittenFrames = 0L;
                                audioPlayedFrames = 0L;
                                audioLastHead = 0;
                            }
                        }
                    }
                    lastAudioPktMs = nowMs;

                    if (needRecovery) {
                        if (!inRecovery) {
                            inRecovery = true;
                            recovStartMs = nowMs;
                            recovHead = 0;
                            recovCount = 0;
                        }
                        for (int i = 0; i < validCount; i++) {
                            int idx = validIdx[i];
                            int slot;
                            if (recovCount < RECOV_CAP) {
                                slot = (recovHead + recovCount) % RECOV_CAP;
                                recovCount++;
                            } else {
                                slot = recovHead;
                                recovHead = (recovHead + 1) % RECOV_CAP;
                                trimmed++;
                            }
                            int pcmBytes = batchLens[idx];
                            System.arraycopy(batchBuf[idx], 0, recovBuf[slot], 0, AUDIO_HEADER_BYTES + pcmBytes);
                            recovLens[slot] = pcmBytes;
                            recovRates[slot] = batchRates[idx];
                        }
                        while (recovCount > targetPrefill) {
                            recovHead = (recovHead + 1) % RECOV_CAP;
                            recovCount--;
                            trimmed++;
                        }
                        if (TvReceiverPolicy.shouldCommitAudioRecovery(
                                recovCount, targetPrefill, ready == 0, nowMs - recovStartMs)) {
                            int[] res = commitAudioRecovery(recovBuf, recovLens, recovRates,
                                    recovHead, recovCount, RECOV_CAP, preset, nowMs, pendingEvents);
                            pktsWrote += res[0];
                            bytesWrote += res[1];
                            pktsDropped += res[2];
                            inRecovery = false;
                            recovCount = 0;
                            recovHead = 0;
                        }
                    } else {
                        synchronized (audioLock) {
                            int lastRate = batchRates[validIdx[0]];
                            AudioTrack at = ensureAudioTrackLocked(lastRate, preset, pendingEvents);
                            if (at != null) {
                                updateAudioHeadLocked(at);
                                int capFrames = 0;
                                try { capFrames = at.getBufferSizeInFrames(); } catch (RuntimeException ignored) {}
                                if (capFrames <= 0) capFrames = (lastRate * effBufMs) / 1000;
                                int highWatermark = Math.max(targetPrefill * PKT_FRAMES, capFrames - PKT_FRAMES);
                                long queuedFrames = Math.max(0L, audioWrittenFrames - audioPlayedFrames);
                                int availPkts = (int) Math.max(0L, (highWatermark - queuedFrames) / PKT_FRAMES);

                                TvReceiverPolicy.AudioBurstPlan plan =
                                        TvReceiverPolicy.planSteadyAudioWrite(validCount, availPkts);
                                trimmed += plan.dropOldest;
                                int start = plan.dropOldest;
                                for (int i = start; i < validCount; i++) {
                                    int idx = validIdx[i];
                                    int rate = batchRates[idx];
                                    if (rate != audioRate || audioBufMs != effBufMs || !preset.key.equals(audioPresetKey)) {
                                        at = ensureAudioTrackLocked(rate, preset, pendingEvents);
                                        if (at == null) break;
                                    }
                                    int pcmBytes = batchLens[idx];
                                    if (i == start && (plan.fadeFirst || audioFadeInNeeded)) {
                                        TvReceiverPolicy.applyFadeInPcm16(batchBuf[idx], AUDIO_HEADER_BYTES, pcmBytes);
                                        audioFadeInNeeded = false;
                                        try { at.setVolume(1.0f); } catch (RuntimeException ignored) {}
                                    }
                                    int written;
                                    try {
                                        written = at.write(batchBuf[idx], AUDIO_HEADER_BYTES, pcmBytes,
                                                AudioTrack.WRITE_NON_BLOCKING);
                                    } catch (RuntimeException e) {
                                        written = AudioTrack.ERROR_INVALID_OPERATION;
                                    }
                                    pktsWrote++;
                                    bytesWrote += pcmBytes;
                                    if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                                        pktsDropped++;
                                        releaseAudioTrackLocked();
                                        break;
                                    } else if (written < 0) {
                                        pktsDropped++;
                                        break;
                                    } else {
                                        audioWrittenFrames += written / FRAME_BYTES;
                                        if (written < pcmBytes) {
                                            pktsDropped++;
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Update statsLock and traceLock strictly OUTSIDE audioLock.
                if (!pendingEvents.isEmpty()) {
                    for (int i = 0; i < pendingEvents.size(); i++) {
                        String[] ev = pendingEvents.get(i);
                        recordTraceEvent(ev[0], ev[1]);
                    }
                    pendingEvents.clear();
                }
                if (pktsWrote > 0 || pktsDropped > 0) {
                    synchronized (statsLock) {
                        winAudPkts += pktsWrote;
                        winAudBytes += bytesWrote;
                        winAudDrops += pktsDropped;
                    }
                }
                if (trimmed > 0) {
                    totalAudTrims += trimmed;
                    totalAudTrimEvents++;
                    if (TvReceiverPolicy.shouldRecordAudioTrimEvent(totalAudTrimEvents)) {
                        recordTraceEvent("audio_trim", "trimmed=" + trimmed + " total=" + totalAudTrims);
                    }
                }
            }
        } catch (ClosedSelectorException | CancelledKeyException e) {
            if (running) Log.w(TAG, "audioReceiveLoop selector ended: " + e.getMessage());
        } catch (IOException e) {
            if (running) Log.w(TAG, "audioReceiveLoop stopped: " + e.getMessage());
        } finally {
            audSelector = null;
            audChannel = null;
            if (sel != null) {
                try { sel.close(); } catch (IOException ignored) {}
            }
            if (ch != null) {
                try { ch.close(); } catch (IOException ignored) {}
            }
        }
    }

    private int[] commitAudioRecovery(byte[][] recovBuf, int[] recovLens, int[] recovRates,
                                      int recovHead, int recovCount, int recovCap,
                                      LatencyPreset preset, long nowMs, List<String[]> pendingEvents) {
        int pktsWrote = 0;
        int bytesWrote = 0;
        int pktsDropped = 0;
        if (recovCount <= 0) return new int[] {0, 0, 0};
        synchronized (audioLock) {
            int firstRate = recovRates[recovHead];
            AudioTrack at = ensureAudioTrackLocked(firstRate, preset, pendingEvents);
            if (at == null) return new int[] {0, 0, 0};
            if (audioPlaying) {
                try {
                    at.setVolume(0f);
                    at.pause();
                    at.flush();
                } catch (RuntimeException ignored) {}
                audioPlaying = false;
                audioWrittenFrames = 0L;
                audioPlayedFrames = 0L;
                audioLastHead = 0;
            }
            for (int i = 0; i < recovCount; i++) {
                int slot = (recovHead + i) % recovCap;
                int pcmBytes = recovLens[slot];
                if (i == 0) {
                    TvReceiverPolicy.applyFadeInPcm16(recovBuf[slot], AUDIO_HEADER_BYTES, pcmBytes);
                    audioFadeInNeeded = false;
                    try { at.setVolume(1.0f); } catch (RuntimeException ignored) {}
                }
                int written;
                try {
                    written = at.write(recovBuf[slot], AUDIO_HEADER_BYTES, pcmBytes,
                            AudioTrack.WRITE_NON_BLOCKING);
                } catch (RuntimeException e) {
                    written = AudioTrack.ERROR_INVALID_OPERATION;
                }
                pktsWrote++;
                bytesWrote += pcmBytes;
                if (written == AudioTrack.ERROR_DEAD_OBJECT) {
                    pktsDropped++;
                    releaseAudioTrackLocked();
                    return new int[] {pktsWrote, bytesWrote, pktsDropped};
                } else if (written < 0) {
                    pktsDropped++;
                    break;
                } else {
                    audioWrittenFrames += written / 4;
                    if (written < pcmBytes) {
                        pktsDropped++;
                        break;
                    }
                }
            }
            try {
                at.setVolume(1.0f);
                at.play();
                audioPlaying = true;
                audioPrefillPkts = recovCount;
                lastAudLoopUnderruns = at.getUnderrunCount();
                lastAudRecoveryMs = nowMs;
            } catch (RuntimeException ignored) {}
        }
        return new int[] {pktsWrote, bytesWrote, pktsDropped};
    }

    private void updateAudioHeadLocked(AudioTrack at) {
        try {
            int head = at.getPlaybackHeadPosition();
            int delta = head - audioLastHead;
            if (delta > 0) {
                audioPlayedFrames += delta;
            }
            audioLastHead = head;
        } catch (RuntimeException ignored) {}
    }

    private static int safeUnderrunCount(AudioTrack at) {
        if (at == null) return 0;
        try { return at.getUnderrunCount(); } catch (RuntimeException ignored) { return 0; }
    }

    private int readAudioUnderrunsLocked() {
        return audioUnderrunAccum
                + (audioTrack != null ? Math.max(0, safeUnderrunCount(audioTrack) - audioTrackUnderrunBase) : 0);
    }

    private AudioTrack buildAudioTrack(int rate, int targetBufBytes) {
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        return new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(targetBufBytes)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build();
    }

    private AudioTrack ensureAudioTrackLocked(int rate, LatencyPreset preset, List<String[]> pendingEvents) {
        int effBufMs = audioTuner.effectiveBufferMs();
        if (audioTrack != null && audioRate == rate && audioBufMs == effBufMs && preset.key.equals(audioPresetKey)) {
            return audioTrack;
        }
        releaseAudioTrackLocked();
        try {
            int minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int rawBuf = Math.max(minBuf, (rate * 4 * effBufMs) / 1000);
            int targetBuf = (rawBuf + 3) & ~3;
            AudioTrack at = buildAudioTrack(rate, targetBuf);
            int perf = at.getPerformanceMode();
            if (audioTuner.onTrackPerformanceMode(perf)) {
                int nextBufMs = audioTuner.effectiveBufferMs();
                int nextRaw = Math.max(minBuf, (rate * 4 * nextBufMs) / 1000);
                int nextTargetBuf = (nextRaw + 3) & ~3;
                if (nextTargetBuf > targetBuf) {
                    try { at.release(); } catch (RuntimeException ignored) {}
                    at = buildAudioTrack(rate, nextTargetBuf);
                    targetBuf = nextTargetBuf;
                    effBufMs = nextBufMs;
                    perf = at.getPerformanceMode();
                }
                pendingEvents.add(new String[] {"audio_adapt", "buf=" + effBufMs + "ms reason=perf0"});
            }
            audioTrack = at;
            audioRate = rate;
            audioBufMs = effBufMs;
            audioPresetKey = preset.key;
            audioTrackUnderrunBase = 0;
            audioPlaying = false;
            audioPrefillPkts = 0;
            audioFadeInNeeded = true;
            lastAudPerfMode = perf;
            pendingEvents.add(new String[] {"audio_start", rate + "Hz " + preset.key + " buf=" + targetBuf + "B perf=" + perf});
            Log.i(TAG, "AudioTrack ready (" + preset.label + ", prefill " + (audioTuner.effectivePrefillPkts() * 5) + "ms): "
                    + rate + "Hz stereo, buf=" + targetBuf + "B (" + (targetBuf * 1000 / (rate * 4))
                    + "ms), perf=" + perf);
            return at;
        } catch (RuntimeException e) {
            lastError = "AudioTrack init failed";
            pendingEvents.add(new String[] {"error", lastError});
            Log.e(TAG, "AudioTrack init failed: " + e.getMessage(), e);
            return null;
        }
    }

    private void stopAudioTrack() {
        synchronized (audioLock) {
            releaseAudioTrackLocked();
        }
    }

    private void releaseAudioTrackLocked() {
        AudioTrack at = audioTrack;
        if (at != null) {
            audioUnderrunAccum += Math.max(0, safeUnderrunCount(at) - audioTrackUnderrunBase);
        }
        audioTrackUnderrunBase = 0;
        audioTrack = null;
        audioRate = 0;
        audioBufMs = 0;
        audioPresetKey = "";
        audioPlaying = false;
        audioPrefillPkts = 0;
        audioFadeInNeeded = true;
        audioWrittenFrames = 0L;
        audioPlayedFrames = 0L;
        audioLastHead = 0;
        lastAudLoopUnderruns = 0;
        lastAudRecoveryMs = 0L;
        lastAudPerfMode = -1;
        if (at != null) {
            try { at.setVolume(0f); } catch (RuntimeException ignored) {}
            try { at.pause(); at.flush(); at.stop(); } catch (RuntimeException ignored) {}
            try { at.release(); } catch (RuntimeException ignored) {}
        }
    }

    private void receiveLoop() {
        try {
            rxSocket = new DatagramSocket(DATA_PORT);
            rxSocket.setReceiveBufferSize(4 * 1024 * 1024);
            setSocketTos(rxSocket);
            Log.i(TAG, "listening on UDP " + localIpv4() + ":" + DATA_PORT);

            byte[] buf = new byte[2048];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);

            int prevEpoch = sessionEpoch;
            int curFrameId = -1;
            int lastFedFrameId = -1;
            boolean waitingForIdr = false;
            int curFragCnt = 0;
            int curRecvCnt = 0;
            byte curFlags = 0;
            byte curCodec = 0;
            long curPtsUs = 0;
            byte[][] fragPool = new byte[128][];
            int[] fragLens = new int[128];
            int[] fragStamp = new int[128];
            int reasmStamp = 1;
            byte[] assembled = new byte[512 * 1024];

            while (running) {
                rxSocket.receive(pkt);
                int len = pkt.getLength();
                if (len <= HEADER_BYTES) continue;
                if (TvReceiverPolicy.getInt(buf, 0) != TvReceiverPolicy.MAGIC_DATA) continue;

                int localEpoch = sessionEpoch;
                if (localEpoch != prevEpoch) {
                    prevEpoch = localEpoch;
                    curFrameId = -1;
                    lastFedFrameId = -1;
                    waitingForIdr = false;
                }

                InetAddress sender = pkt.getAddress();
                InetAddress owner = lastSenderAddr;
                if (streamState != StreamState.IDLE && owner != null && !owner.equals(sender)) {
                    continue;
                }

                int frameId = TvReceiverPolicy.getInt(buf, 4);
                int fragIdx = TvReceiverPolicy.getShort(buf, 8) & 0xFFFF;
                int fragCnt = TvReceiverPolicy.getShort(buf, 10) & 0xFFFF;
                byte flags = buf[12];
                byte codecId = buf[13];
                long ptsUs = TvReceiverPolicy.getLong(buf, 16);
                int payloadLen = len - HEADER_BYTES;
                if (fragCnt == 0 || fragIdx >= fragCnt) continue;

                boolean isConfigPkt = frameId == 0 && (flags & FLAG_CONFIG) != 0;
                if (!isConfigPkt && streamState == StreamState.IDLE
                        && TvReceiverPolicy.shouldIgnorePostDisconnectVideo(
                                SystemClock.elapsedRealtime(), lastDisconnectMs,
                                sender.equals(lastDisconnectedSender))) {
                    continue;
                }

                lastSenderAddr = sender;
                lastSender = sender.getHostAddress();
                maybeSendRefreshPeriod(sender);

                // FLAG_CONFIG (frameId == 0) must NOT arm the 2 s / 12 s video watchdog during cold shader prewarm.
                if (frameId == 0 && (flags & FLAG_CONFIG) != 0) {
                    if (streamState == StreamState.IDLE) {
                        acquireWifiLock();
                        if (beacon != null) beacon.setBusy(true);
                        lastPrewarmMs = SystemClock.elapsedRealtime();
                        setState(StreamState.PREPARING);
                    }
                    if (fragCnt == 1) {
                        byte[] cfg = new byte[payloadLen];
                        System.arraycopy(buf, HEADER_BYTES, cfg, 0, payloadLen);
                        cachedConfig = cfg;
                        Log.i(TAG, "received CODEC_CONFIG (" + cfg.length + "B, codec=" + codecId + ") hex=" + hexHead(cfg, 16));
                        boolean sameConfig;
                        synchronized (codecLock) {
                            sameConfig = activeCodecId == codecId && codec != null
                                    && Arrays.equals(activeConfig, cfg);
                        }
                        if (ensureDecoder(codecId, cfg, localEpoch) && !sameConfig) {
                            curFrameId = -1;
                            lastFedFrameId = -1;
                            waitingForIdr = true;
                            requestIdr(sender);
                        }
                    }
                    continue;
                }

                lastVideoPacketMs = SystemClock.elapsedRealtime();
                boolean wasPaused = streamState == StreamState.PAUSED_WAIT;
                if (streamState != StreamState.STREAMING) {
                    beginTraceSession("video");
                    acquireWifiLock();
                    if (beacon != null) beacon.setBusy(true);
                    setState(StreamState.STREAMING);
                }

                if (wasPaused && (flags & FLAG_KEYFRAME) == 0) {
                    requestIdr(sender);
                }

                // Ignore stale or duplicate fragments BEFORE incomplete-frame drop/IDR checks.
                if (TvReceiverPolicy.isStaleOrDuplicateFrame(lastFedFrameId, curFrameId, frameId)) {
                    continue;
                }

                if (frameId != curFrameId) {
                    if (curFrameId >= 0 && curRecvCnt < curFragCnt) {
                        synchronized (statsLock) { winDrops++; winNetDrops++; }
                        waitingForIdr = true;
                        requestIdr(sender);
                    }
                    curFrameId = frameId;
                    curFragCnt = fragCnt;
                    curRecvCnt = 0;
                    curFlags = flags;
                    curCodec = codecId;
                    curPtsUs = ptsUs;
                    reasmStamp++;
                    if (reasmStamp == 0) {
                        Arrays.fill(fragStamp, 0);
                        reasmStamp = 1;
                    }
                    if (fragCnt > fragPool.length) {
                        int nextLen = Math.max(fragCnt, fragPool.length * 2);
                        fragPool = Arrays.copyOf(fragPool, nextLen);
                        fragLens = Arrays.copyOf(fragLens, nextLen);
                        fragStamp = Arrays.copyOf(fragStamp, nextLen);
                    }
                }

                if (fragStamp[fragIdx] != reasmStamp) {
                    byte[] slot = fragPool[fragIdx];
                    if (slot == null || slot.length < payloadLen) {
                        slot = new byte[Math.max(2048, payloadLen)];
                        fragPool[fragIdx] = slot;
                    }
                    System.arraycopy(buf, HEADER_BYTES, slot, 0, payloadLen);
                    fragLens[fragIdx] = payloadLen;
                    fragStamp[fragIdx] = reasmStamp;
                    curRecvCnt++;

                    if (curRecvCnt == curFragCnt) {
                        int totalLen = 0;
                        for (int i = 0; i < curFragCnt; i++) {
                            if (fragStamp[i] == reasmStamp) totalLen += fragLens[i];
                        }
                        if (totalLen > assembled.length) {
                            assembled = new byte[Math.max(totalLen, assembled.length * 2)];
                        }
                        int off = 0;
                        for (int i = 0; i < curFragCnt; i++) {
                            if (fragStamp[i] == reasmStamp) {
                                int n = fragLens[i];
                                System.arraycopy(fragPool[i], 0, assembled, off, n);
                                off += n;
                            }
                        }
                        synchronized (statsLock) { winBytes += totalLen; }
                        boolean isKey = (curFlags & FLAG_KEYFRAME) != 0;
                        if (!isKey && TvReceiverPolicy.hasFrameGap(lastFedFrameId, curFrameId)) {
                            synchronized (statsLock) { winDrops++; winNetDrops++; }
                            waitingForIdr = true;
                        }
                        if (waitingForIdr && !isKey) {
                            requestIdr(sender);
                            curFrameId = -1;
                            continue;
                        }
                        boolean hasDecoder;
                        synchronized (codecLock) {
                            hasDecoder = (localEpoch == sessionEpoch && codec != null && activeCodecId == curCodec);
                        }
                        byte[] seed = hasDecoder ? null : (isKey ? Arrays.copyOf(assembled, totalLen) : cachedConfig);
                        if (!ensureDecoder(curCodec, seed, localEpoch)) {
                            waitingForIdr = true;
                            if (!isKey) requestIdr(sender);
                        } else if (feedDecoder(assembled, totalLen, curPtsUs, isKey)) {
                            waitingForIdr = false;
                            lastFedFrameId = curFrameId;
                        } else {
                            waitingForIdr = true;
                            requestIdr(sender);
                        }
                        curFrameId = -1;
                    }
                }
            }
        } catch (IOException e) {
            if (running) Log.w(TAG, "receive loop stopped: " + e.getMessage());
        }
    }

    private static boolean isDecoderHardwareAccelerated(MediaCodecInfo info) {
        if (info == null) return false;
        if (Build.VERSION.SDK_INT >= 29) {
            return info.isHardwareAccelerated();
        }
        return TvReceiverPolicy.isLikelyHardwareDecoder(info.getName());
    }

    private boolean ensureDecoder(int codecId, byte[] seedData, int epoch) {
        Surface s = surface;
        if (s == null || !s.isValid()) return false;
        synchronized (codecLock) {
            if (epoch != sessionEpoch) return false;
            if (codec != null && activeCodecId == codecId
                    && (seedData == null || Arrays.equals(activeConfig, seedData))) {
                return true;
            }
            if (seedData == null || seedData.length == 0) return false;
            stopDecoderLocked();
            String mime = codecId == CODEC_HEVC ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
            int[][] attempts = {
                    {Short.MAX_VALUE, 1},
                    {120, 1},
                    {0, 1},
                    {0, 0}
            };
            for (int[] attempt : attempts) {
                int opRate = attempt[0];
                boolean useVendorHints = attempt[1] != 0;
                MediaCodec mc = null;
                try {
                    mc = MediaCodec.createDecoderByType(mime);
                    String mcName = mc.getName();
                    MediaFormat fmt = MediaFormat.createVideoFormat(mime, 1920, 1080);
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
                    fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1920 * 1080);
                    fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
                    fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
                    fmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                    if (codecId != CODEC_HEVC) {
                        TvH264Csd csd = TvH264Csd.extract(seedData);
                        if (csd != null && csd.csd0 != null) {
                            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd.csd0));
                            if (csd.csd1 != null) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(csd.csd1));
                        }
                    } else {
                        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(seedData));
                    }
                    if (Build.VERSION.SDK_INT >= 30) {
                        fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    }
                    if (opRate > 0) {
                        fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, opRate);
                    }
                    int appliedHints = 0;
                    if (useVendorHints) {
                        for (TvReceiverPolicy.DecoderHint hint : TvReceiverPolicy.vendorLowLatencyHints(mcName)) {
                            try {
                                fmt.setInteger(hint.key, hint.value);
                                appliedHints++;
                            } catch (RuntimeException ignored) {}
                        }
                    }
                    mc.configure(fmt, s, null, 0);
                    mc.start();
                    codec = mc;
                    activeCodecId = codecId;
                    activeConfig = Arrays.copyOf(seedData, seedData.length);
                    decoderName = mcName;
                    decoderHw = isDecoderHardwareAccelerated(mc.getCodecInfo());
                    boolean llSupported = false;
                    if (Build.VERSION.SDK_INT >= 30) {
                        try {
                            llSupported = mc.getCodecInfo().getCapabilitiesForType(mime)
                                    .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency);
                        } catch (RuntimeException ignored) {}
                    }
                    decoderLowLatency = llSupported;
                    decoderVendorHints = appliedHints > 0;
                    decoderOpRate = opRate;
                    decoderCap1080p60 = probe1080p60Cap(mc.getCodecInfo(), mime);
                    lastError = "";
                    MediaFormat outFmt = mc.getOutputFormat();
                    decoderColorSummary = formatColorSummary(outFmt);
                    presentedInEpoch = false;
                    framePacer.reset();
                    final int myEpoch = epoch;
                    recordTraceEvent("decoder_start", mcName + " hw=" + decoderHw + " op=" + opRate);
                    Log.i(TAG, "decoder started: " + mcName + " mime=" + mime
                            + " hw=" + decoderHw + " opRate=" + opRate
                            + " vendorHints=" + decoderVendorHints + " outFmt=" + outFmt);
                    drainThread = new Thread(() -> drainLoop(myEpoch), "pn-tv-drain");
                    drainThread.start();
                    return true;
                } catch (IOException | RuntimeException e) {
                    lastError = "decoder init failed (opRate=" + opRate + ")";
                    recordTraceEvent("error", lastError);
                    Log.w(TAG, "decoder init attempt failed (mime=" + mime + ", opRate=" + opRate
                            + ", vendorHints=" + useVendorHints + "): " + e.getMessage());
                    if (mc != null) {
                        try { mc.release(); } catch (RuntimeException ignored) {}
                    }
                }
            }
            return false;
        }
    }

    private boolean feedDecoder(byte[] data, int len, long ptsUs, boolean isKey) {
        MediaCodec mc;
        synchronized (codecLock) { mc = codec; }
        if (mc == null) return false;
        try {
            int inIdx = mc.dequeueInputBuffer(5_000);
            if (inIdx < 0) {
                synchronized (statsLock) { winDrops++; winDecDrops++; }
                return false;
            }
            ByteBuffer inBuf = mc.getInputBuffer(inIdx);
            if (inBuf == null || inBuf.capacity() < len) {
                mc.queueInputBuffer(inIdx, 0, 0, ptsUs, 0);
                synchronized (statsLock) { winDrops++; winDecDrops++; }
                return false;
            }
            inBuf.clear();
            inBuf.put(data, 0, len);
            long submitNs = System.nanoTime();
            long localPtsUs = submitNs / 1000L;
            synchronized (statsLock) {
                submitTimesNs.put(localPtsUs, submitNs);
                if (submitTimesNs.size() > 120) submitTimesNs.removeAt(0);
            }
            int flags = isKey ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            mc.queueInputBuffer(inIdx, 0, len, localPtsUs, flags);
            return true;
        } catch (RuntimeException e) {
            if (running) Log.w(TAG, "feedDecoder error: " + e.getMessage());
            synchronized (statsLock) { winDrops++; winDecDrops++; }
            return false;
        }
    }

    private void drainLoop(int myEpoch) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running && myEpoch == sessionEpoch) {
            MediaCodec mc;
            synchronized (codecLock) { mc = codec; }
            if (mc == null) break;
            try {
                int outIdx = mc.dequeueOutputBuffer(info, 10_000);
                if (outIdx >= 0) {
                    long doneNs = System.nanoTime();
                    recordDecodeTime(info.presentationTimeUs, doneNs);
                    long renderTsNs = framePacer.schedule(doneNs, vsyncPhaseNs, vsyncPeriodNs);
                    if (renderTsNs == TvFramePacer.DROP) {
                        mc.releaseOutputBuffer(outIdx, false);
                        synchronized (statsLock) {
                            winSuperseded++;
                        }
                    } else {
                        mc.releaseOutputBuffer(outIdx, renderTsNs);
                        if (!presentedInEpoch && myEpoch == sessionEpoch) {
                            presentedInEpoch = true;
                            listener.onVideoLocked();
                            if (pendingAuto720pHint.getAndSet(false)) {
                                recordTraceEvent("auto_720p", "started at Low (720p) for TV display");
                                listener.onTopToast("720p TV detected: started at Low (720p). Change in Cast menu anytime.");
                            }
                        }
                        synchronized (statsLock) {
                            winPresented++;
                        }
                    }
                    maybeReportStats();
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = mc.getOutputFormat();
                    int rawW = outFmt.containsKey(MediaFormat.KEY_WIDTH) ? outFmt.getInteger(MediaFormat.KEY_WIDTH) : videoW;
                    int rawH = outFmt.containsKey(MediaFormat.KEY_HEIGHT) ? outFmt.getInteger(MediaFormat.KEY_HEIGHT) : videoH;
                    int cl = outFmt.containsKey("crop-left") ? outFmt.getInteger("crop-left") : -1;
                    int cr = outFmt.containsKey("crop-right") ? outFmt.getInteger("crop-right") : -1;
                    int ct = outFmt.containsKey("crop-top") ? outFmt.getInteger("crop-top") : -1;
                    int cb = outFmt.containsKey("crop-bottom") ? outFmt.getInteger("crop-bottom") : -1;
                    int[] resolved = TvReceiverPolicy.resolveOutputSize(rawW, rawH, cl, cr, ct, cb);
                    videoW = resolved[0];
                    videoH = resolved[1];
                    String color = formatColorSummary(outFmt);
                    if (!color.isEmpty()) decoderColorSummary = color;
                    recordTraceEvent("format_change", videoW + "x" + videoH + " " + color);
                    Log.i(TAG, "output format: " + videoW + "x" + videoH + " (raw " + rawW + "x" + rawH + ") " + outFmt);
                }
            } catch (RuntimeException e) {
                if (running && myEpoch == sessionEpoch) Log.w(TAG, "drainLoop error: " + e.getMessage());
                break;
            }
        }
    }

    private void recordDecodeTime(long ptsUs, long doneNs) {
        synchronized (statsLock) {
            Long subNs = submitTimesNs.get(ptsUs);
            if (subNs != null) {
                long dt = doneNs - subNs;
                winDecodeSumNs += dt;
                if (dt < winDecodeMinNs) winDecodeMinNs = dt;
                if (dt > winDecodeMaxNs) winDecodeMaxNs = dt;
                submitTimesNs.remove(ptsUs);
            }
        }
    }

    private void maybeReportStats() {
        synchronized (reportLock) {
            if (streamState != StreamState.STREAMING) return;
            maybeReportStatsLocked();
        }
    }

    private void maybeReportStatsLocked() {
        double secs, fps, mbps, avgDecMs, minDecMs, maxDecMs, audMbps;
        long drops, netDrops, decDrops, audPkts, audDrops;
        int sup, presented;
        synchronized (statsLock) {
            long nowNs = SystemClock.elapsedRealtimeNanos();
            long elapsed = nowNs - winStartNs;
            if (elapsed < 1_000_000_000L) return;

            secs = elapsed / 1e9;
            presented = winPresented;
            fps = presented / secs;
            mbps = (winBytes * 8.0) / 1e6 / secs;
            int decSamples = presented + winSuperseded;
            avgDecMs = decSamples > 0 ? (winDecodeSumNs / (double) decSamples) / 1e6 : 0.0;
            minDecMs = winDecodeMinNs == Long.MAX_VALUE ? 0.0 : winDecodeMinNs / 1e6;
            maxDecMs = winDecodeMaxNs / 1e6;
            drops = winDrops;
            netDrops = winNetDrops;
            decDrops = winDecDrops;
            sup = winSuperseded;
            audPkts = winAudPkts;
            audMbps = (winAudBytes * 8.0) / 1e6 / secs;
            audDrops = winAudDrops;

            winStartNs = nowNs;
            winPresented = 0;
            winSuperseded = 0;
            winBytes = 0;
            winDrops = 0;
            winNetDrops = 0;
            winDecDrops = 0;
            winDecodeSumNs = 0;
            winDecodeMinNs = Long.MAX_VALUE;
            winDecodeMaxNs = 0;
            winAudPkts = 0;
            winAudBytes = 0;
            winAudDrops = 0;
        }

        int audUnder;
        synchronized (audioLock) {
            audUnder = readAudioUnderrunsLocked();
        }
        long nowMs = SystemClock.elapsedRealtime();
        int slips = framePacer.drainSlips();
        int step = framePacer.stepVsyncs();
        double leadMs = framePacer.lastLeadNs() / 1e6;
        lastWinFps = fps;
        lastWinDecodeMs = avgDecMs;
        lastWinMbps = mbps;
        totalDrops += drops;
        totalNetDrops += netDrops;
        totalDecDrops += decDrops;
        totalSuperseded += sup;
        totalSlips += slips;
        totalAudDrops += audDrops;
        lastAudUnderruns = audUnder;
        recordTraceSample(fps, step, avgDecMs, maxDecMs, leadMs, sup, slips, drops, mbps, audMbps, audDrops, audUnder);
        if (prevReportedStep >= 0 && step != prevReportedStep) {
            recordTraceEvent("step_change", prevReportedStep + "->" + step);
        }
        prevReportedStep = step;
        if (audUnder > prevReportedUnderruns) {
            recordTraceEvent("audio_underrun", "+" + (audUnder - prevReportedUnderruns) + " total=" + audUnder);
        }
        int audUnderDelta = Math.max(0, audUnder - prevReportedUnderruns);
        prevReportedUnderruns = audUnder;
        long idrNow = totalIdrReqs;
        long idrDelta = Math.max(0L, idrNow - prevReportedIdrReqs);
        prevReportedIdrReqs = idrNow;

        int prevAudBuf = audioTuner.effectiveBufferMs();
        if (audioTuner.recordSecond(nowMs, traceSessionStartMs, audUnderDelta)) {
            recordTraceEvent("audio_adapt", "buf=" + prevAudBuf + "->" + audioTuner.effectiveBufferMs() + "ms reason=underruns");
        }
        int cushDelta = framePacer.adaptWindow(presented, slips, sup, nowMs, traceSessionStartMs);
        if (cushDelta != 0) {
            int effCush = framePacer.effectiveCushionMs();
            recordTraceEvent("pacer_adapt", "cush=" + (effCush - cushDelta) + "->" + effCush + "ms");
        }

        String triggerDetail = qualityMonitor.recordSecond(
                nowMs, traceSessionStartMs, drops, idrDelta, audUnderDelta);
        if (triggerDetail != null) {
            recordTraceEvent("poor_quality", triggerDetail);
            listener.onTopToast(TvReceiverPolicy.poorQualityHint(latencyPreset));
        }

        String adaptTag = "";
        if (framePacer.effectiveCushionMs() > framePacer.baseCushionMs()) {
            adaptTag += "  |  cush " + framePacer.effectiveCushionMs() + "ms";
        }
        if (audioTuner.isAdapted()) {
            adaptTag += "  |  buf " + audioTuner.effectiveBufferMs() + "ms";
        }
        String line = String.format(Locale.ROOT,
                "Peanuts TV  %dx%d  |  %.1f fps (%dx)  |  dec %.1f ms (%.1f-%.1f)  |  sup %d  |  slip %d  |  lead %.1f ms  |  drops %d  |  %.1f Mbps%s\nAudio: %.2f Mbps (%d pkt/s, drop %d, under %d)  |  %s -> %s:%d\nOK: hide HUD  |  Menu / Down: settings  |  Back x2: disconnect",
                videoW, videoH, fps, step, avgDecMs, minDecMs, maxDecMs, sup, slips, leadMs, drops, mbps, adaptTag,
                audMbps, Math.round(audPkts / secs), audDrops, audUnder, lastSender, localIpv4(), DATA_PORT);
        Log.i(TAG, String.format(Locale.ROOT,
                "stats %dx%d fps=%.1f step=%d cush=%dms dec=%.2fms (%.2f-%.2f) sup=%d slip=%d lead=%.1fms mbps=%.2f drops=%d aud=%.2fMbps buf=%dms pkts=%d adrop=%d under=%d from=%s",
                videoW, videoH, fps, step, framePacer.effectiveCushionMs(), avgDecMs, minDecMs, maxDecMs, sup, slips, leadMs, mbps, drops,
                audMbps, audioTuner.effectiveBufferMs(), audPkts, audDrops, audUnder, lastSender));
        listener.onHudStats(line);
    }

    private void maybeSendRefreshPeriod(InetAddress sender) {
        long periodNs = vsyncPeriodNs;
        if (periodNs <= 0L) return;
        long nowMs = SystemClock.elapsedRealtime();
        long prevNs = lastSentRefreshNs;
        if (periodNs == prevNs && (nowMs - lastRefreshSendMs) < 5_000L) return;
        lastSentRefreshNs = periodNs;
        lastRefreshSendMs = nowMs;
        try {
            DatagramSocket s = rxSocket;
            if (s == null || s.isClosed()) return;
            byte[] pkt = TvReceiverPolicy.encodeRefreshPacket(periodNs);
            s.send(new DatagramPacket(pkt, pkt.length, sender, CONTROL_PORT));
            if (periodNs != prevNs) {
                Log.i(TAG, String.format(Locale.ROOT,
                        "sent PNRF refresh %.3f ms (%.2f Hz) to %s",
                        periodNs / 1e6, 1e9 / periodNs, sender.getHostAddress()));
            }
        } catch (IOException ignored) {}
    }

    private void requestIdr(InetAddress sender) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastIdrReqMs < TvReceiverPolicy.IDR_RETRY_MS) return;
        lastIdrReqMs = now;
        try {
            DatagramSocket s = rxSocket;
            if (s == null || s.isClosed()) return;
            byte[] req = TvReceiverPolicy.encodeControlPacket(TvReceiverPolicy.MAGIC_IDR);
            s.send(new DatagramPacket(req, req.length, sender, CONTROL_PORT));
            totalIdrReqs++;
            if (TvReceiverPolicy.shouldRecordIdrEvent(totalIdrReqs)) {
                recordTraceEvent("idr_req", totalIdrReqs <= 3L ? "gap/recovery" : "gap/recovery #" + totalIdrReqs);
            }
        } catch (IOException ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void acquireWifiLock() {
        if (wifiLock != null) return;
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm == null) return;
            int mode = Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            WifiManager.WifiLock lock = wm.createWifiLock(mode, TAG);
            lock.setReferenceCounted(false);
            lock.acquire();
            wifiLock = lock;
        } catch (RuntimeException ignored) {}
    }

    private void releaseWifiLock() {
        WifiManager.WifiLock lock = wifiLock;
        wifiLock = null;
        if (lock != null) {
            try { lock.release(); } catch (RuntimeException ignored) {}
        }
    }

    private static void setSocketTos(DatagramSocket s) {
        if (s == null) return;
        try { s.setTrafficClass(TvReceiverPolicy.IP_TOS_AC_VI); } catch (SocketException ignored) {}
    }

    private void stopDecoder() {
        synchronized (codecLock) { stopDecoderLocked(); }
    }

    private void stopDecoderLocked() {
        MediaCodec mc = codec;
        codec = null;
        activeCodecId = -1;
        activeConfig = null;
        if (mc != null) {
            try { mc.flush(); } catch (RuntimeException ignored) {}
            try { mc.stop(); } catch (RuntimeException ignored) {}
            try { mc.release(); } catch (RuntimeException ignored) {}
        }
        drainThread = null;
    }

    static String localIpv4() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (SocketException ignored) {}
        return "0.0.0.0";
    }

    private static void joinQuietly(Thread t) {
        if (t == null) return;
        try { t.join(300); } catch (InterruptedException ignored) {}
    }

    private static String hexHead(byte[] b, int max) {
        int n = Math.min(b.length, max);
        StringBuilder sb = new StringBuilder(n * 3);
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.ROOT, "%02x", b[i] & 0xFF));
        }
        return sb.toString();
    }
}
