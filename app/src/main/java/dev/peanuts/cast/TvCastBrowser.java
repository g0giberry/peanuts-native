// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.cast;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.ext.SdkExtensions;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Discovers Peanuts TV receivers advertising {@code _peanuts-tv._udp} on the local network.
 * Follows the {@code dev.peanuts.local.RoomBrowser} NSD pattern: {@code registerServiceInfoCallback}
 * on API 34+, serialized {@code resolveService} with retries on older releases, loss grace window,
 * and automatic {@link WifiManager.MulticastLock} management. All callbacks run on the main thread.
 */
public final class TvCastBrowser {
    public static final String TAG = "pn-tv-cast";
    private static final int RETRY_MS = 500;
    private static final int ATTEMPTS = 3;
    private static final int LOST_GRACE_MS = 2000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public static final class Found {
        public final String service;
        public final String host;
        public final TvCastTxt txt;
        public final long foundMs;
        public final long resolveMs;

        Found(String service, String host, TvCastTxt txt, long foundMs, long resolveMs) {
            this.service = service;
            this.host = host;
            this.txt = txt;
            this.foundMs = foundMs;
            this.resolveMs = resolveMs;
        }

        public String endpoint() {
            return host + ":" + txt.videoPort;
        }
    }

    public interface Listener {
        void changed(List<Found> receivers);
    }

    private static final class Entry {
        final NsdServiceInfo info;
        final long foundMs;
        long resolveStart;
        int attempts;
        Found found;
        Object callback; // API 34+: NsdManager.ServiceInfoCallback
        Runnable loss;

        Entry(NsdServiceInfo info, long foundMs) {
            this.info = info;
            this.foundMs = foundMs;
        }
    }

    private final Context app;
    private final NsdManager nsd;
    private final Listener listener;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private boolean running;
    private boolean resolving;
    private long started;
    private NsdManager.DiscoveryListener discovery;
    private WifiManager.MulticastLock lock;

    public TvCastBrowser(Context c, Listener listener) {
        this.app = c.getApplicationContext();
        this.nsd = app.getSystemService(NsdManager.class);
        this.listener = listener;
    }

    /** Starts mDNS browsing on the main thread; no-op if already running. */
    public void start() {
        if (running || nsd == null) return;
        running = true;
        started = SystemClock.elapsedRealtime();
        lock = acquireMulticastLock(app, TAG);
        discovery = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String type, int error) {
                Log.w(TAG, "tv discovery start failed: " + error);
            }
            @Override public void onStopDiscoveryFailed(String type, int error) {
                Log.w(TAG, "tv discovery stop failed: " + error);
            }
            @Override public void onDiscoveryStarted(String type) {
                Log.i(TAG, "browsing " + type);
            }
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onServiceFound(NsdServiceInfo s) {
                MAIN.post(() -> found(this, s));
            }
            @Override public void onServiceLost(NsdServiceInfo s) {
                MAIN.post(() -> lost(this, s.getServiceName()));
            }
        };
        try {
            nsd.discoverServices(TvCastTxt.TYPE, NsdManager.PROTOCOL_DNS_SD, discovery);
        } catch (RuntimeException e) {
            Log.w(TAG, "tv discovery failed to start: " + e);
        }
    }

    /** Stops browsing and clears discovered receivers (main thread); safe to call repeatedly. */
    public void stop() {
        if (!running) return;
        running = false;
        if (nsd != null && discovery != null) {
            try { nsd.stopServiceDiscovery(discovery); } catch (RuntimeException ignored) {}
        }
        discovery = null;
        for (Entry e : entries.values()) {
            cancelLoss(e);
            forget(e);
        }
        entries.clear();
        queue.clear();
        resolving = false;
        if (lock != null) {
            try { lock.release(); } catch (RuntimeException ignored) {}
            lock = null;
        }
    }

    public List<Found> receivers() {
        List<Found> out = new ArrayList<>();
        for (Entry e : entries.values()) {
            if (e.found != null) out.add(e.found);
        }
        return out;
    }

    private void found(NsdManager.DiscoveryListener from, NsdServiceInfo s) {
        String name = s.getServiceName();
        if (!running || from != discovery || name == null) return;
        Entry was = entries.get(name);
        if (was != null) {
            if (was.loss == null) return;
            cancelLoss(was);
            forget(was);
            was.attempts = 0;
            if (Build.VERSION.SDK_INT >= 34) follow(was);
            else { queue.add(name); next(); }
            return;
        }
        Entry e = new Entry(s, SystemClock.elapsedRealtime() - started);
        entries.put(name, e);
        if (Build.VERSION.SDK_INT >= 34) follow(e);
        else { queue.add(name); next(); }
    }

    private void lost(NsdManager.DiscoveryListener from, String name) {
        if (!running || from != discovery || name == null) return;
        Entry e = entries.get(name);
        if (e == null || e.loss != null) return;
        e.loss = () -> {
            if (!running || entries.get(name) != e || e.loss == null) return;
            e.loss = null;
            entries.remove(name);
            Log.i(TAG, "lost tv \"" + name + "\"");
            forget(e);
            if (e.found != null) changed();
        };
        MAIN.postDelayed(e.loss, LOST_GRACE_MS);
    }

    private static void cancelLoss(Entry e) {
        if (e.loss == null) return;
        MAIN.removeCallbacks(e.loss);
        e.loss = null;
    }

    private void forget(Entry e) {
        if (Build.VERSION.SDK_INT >= 34 && e.callback != null && nsd != null) {
            try { nsd.unregisterServiceInfoCallback((NsdManager.ServiceInfoCallback) e.callback); }
            catch (RuntimeException ignored) {}
            e.callback = null;
        }
    }

    private void follow(Entry e) {
        if (Build.VERSION.SDK_INT < 34 || nsd == null) return;
        e.resolveStart = SystemClock.elapsedRealtime();
        NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
            @Override public void onServiceInfoCallbackRegistrationFailed(int error) {
                Log.w(TAG, "tv \"" + e.info.getServiceName() + "\" resolve callback failed: " + error);
            }
            @Override public void onServiceUpdated(NsdServiceInfo s) {
                if (entries.get(e.info.getServiceName()) != e) return;
                InetAddress addr = null;
                for (InetAddress x : s.getHostAddresses()) {
                    if (TvCastTxt.lanHost(x) != null) { addr = x; break; }
                }
                resolved(e, addr, s.getPort(), s.getAttributes());
            }
            @Override public void onServiceLost() {}
            @Override public void onServiceInfoCallbackUnregistered() {}
        };
        e.callback = cb;
        try {
            nsd.registerServiceInfoCallback(e.info, app.getMainExecutor(), cb);
        } catch (RuntimeException x) {
            e.callback = null;
            Log.w(TAG, "tv \"" + e.info.getServiceName() + "\" registerServiceInfoCallback failed: " + x);
        }
    }

    @SuppressWarnings("deprecation")
    private void next() {
        if (resolving || !running || nsd == null) return;
        String name = queue.poll();
        if (name == null) return;
        Entry e = entries.get(name);
        if (e == null) { next(); return; }
        resolving = true;
        e.attempts++;
        e.resolveStart = SystemClock.elapsedRealtime();
        NsdManager.ResolveListener l = new NsdManager.ResolveListener() {
            @Override public void onResolveFailed(NsdServiceInfo s, int error) {
                MAIN.post(() -> {
                    if (!running) return;
                    resolving = false;
                    if (entries.get(name) == e && e.attempts < ATTEMPTS) {
                        queue.add(name);
                        MAIN.postDelayed(TvCastBrowser.this::next, RETRY_MS);
                    } else {
                        if (entries.get(name) == e) Log.w(TAG, "tv \"" + name + "\" not resolved: " + error);
                        next();
                    }
                });
            }
            @Override public void onServiceResolved(NsdServiceInfo s) {
                MAIN.post(() -> {
                    if (!running) return;
                    resolving = false;
                    if (entries.get(name) == e) resolved(e, s.getHost(), s.getPort(), s.getAttributes());
                    next();
                });
            }
        };
        try {
            nsd.resolveService(e.info, l);
        } catch (RuntimeException x) {
            resolving = false;
            Log.w(TAG, "tv \"" + name + "\" resolve failed: " + x);
            next();
        }
    }

    private void resolved(Entry e, InetAddress addr, int srvPort, Map<String, byte[]> attrs) {
        String name = e.info.getServiceName();
        String host = TvCastTxt.lanHost(addr);
        TvCastTxt txt = TvCastTxt.decode(attrs, srvPort);
        long ms = SystemClock.elapsedRealtime() - e.resolveStart;
        String why = txt == null ? "invalid TXT record"
                : host == null ? "no LAN IPv4 address"
                : own(host) ? "this device's own address"
                : null;
        Found was = e.found;
        e.found = why == null ? new Found(name, host, txt, e.foundMs, ms) : null;
        boolean changedMeta = was != null && e.found != null
                && (was.txt.busy != e.found.txt.busy
                || was.txt.version != e.found.txt.version
                || was.txt.width != e.found.txt.width
                || was.txt.height != e.found.txt.height
                || was.txt.fps != e.found.txt.fps
                || !was.host.equals(e.found.host)
                || !was.txt.name.equals(e.found.txt.name));
        if (was == null || changedMeta) {
            Log.i(TAG, "found tv \"" + name + "\" after " + e.foundMs + "ms (resolve " + ms + "ms): "
                    + (why != null ? "ignored: " + why
                    : txt.name + " " + host + ":" + txt.videoPort + " ctl=" + txt.controlPort
                    + " aud=" + txt.audioPort + " v=" + txt.version
                    + (txt.busy ? " busy=1" : "") + " " + txt.modeSummary()));
        }
        if (was != null || e.found != null) changed();
    }

    private void changed() {
        if (listener != null) listener.changed(Collections.unmodifiableList(receivers()));
    }

    private static boolean own(String host) {
        if (host.startsWith("127.")) return true;
        Set<String> mine = new HashSet<>();
        try {
            for (NetworkInterface i : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(i.getInetAddresses())) {
                    mine.add(a.getHostAddress());
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "own addresses unreadable: " + e);
        }
        return mine.contains(host);
    }

    private static WifiManager.MulticastLock acquireMulticastLock(Context app, String tag) {
        int ext = Build.VERSION.SDK_INT >= 33
                ? SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) : 0;
        if (!TvCastTxt.needsMulticastLock(Build.VERSION.SDK_INT, ext)) return null;
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm == null) return null;
            WifiManager.MulticastLock l = wm.createMulticastLock(tag);
            l.setReferenceCounted(false);
            l.acquire();
            return l;
        } catch (RuntimeException e) {
            Log.w(TAG, "no multicast lock: " + e);
            return null;
        }
    }
}
