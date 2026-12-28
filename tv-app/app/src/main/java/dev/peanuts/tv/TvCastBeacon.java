// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.util.Log;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * Advertises this Android TV receiver on the local network as {@code _peanuts-tv._udp}
 * via Android {@link NsdManager}, mirroring Peanuts Local's {@code RoomBeacon} lifecycle.
 */
final class TvCastBeacon {
    private static final String TAG = "PeanutsTvBeacon";
    private static final String SERVICE_TYPE = "_peanuts-tv._udp";
    private static final long RETRY_MS = 1500;
    private static final int MAX_RETRIES = 3;

    interface Listener {
        void onBeaconState(boolean active, String displayName, String serviceName);
    }

    private final Context app;
    private final NsdManager nsd;
    private final Listener listener;
    private final int videoPort;
    private final int controlPort;
    private final int audioPort;
    private final String codecs;
    private volatile int width;
    private volatile int height;
    private volatile int fps;

    private HandlerThread thread;
    private Handler handler;
    private WifiManager.MulticastLock lock;
    private NsdManager.RegistrationListener reg;
    private String serviceName;
    private String displayName;
    private volatile boolean busy;
    private int failures;

    TvCastBeacon(Context c, int videoPort, int controlPort, int audioPort,
                 int width, int height, int fps, String codecs, Listener listener) {
        this.app = c.getApplicationContext();
        this.nsd = app.getSystemService(NsdManager.class);
        this.videoPort = videoPort;
        this.controlPort = controlPort;
        this.audioPort = audioPort;
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.codecs = codecs;
        this.listener = listener;
    }

    synchronized void start() {
        stop();
        if (nsd == null) {
            Log.w(TAG, "NsdManager unavailable; TV discovery beacon disabled");
            return;
        }
        displayName = resolveFriendlyName(app);
        serviceName = String.format(Locale.ROOT, "PeanutsTV-%08x", new SecureRandom().nextInt());
        failures = 0;
        lock = acquireMulticastLock(app);
        thread = new HandlerThread("pn-tv-beacon");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(this::register);
    }

    synchronized void setBusy(boolean nextBusy) {
        if (this.busy == nextBusy) return;
        this.busy = nextBusy;
        if (handler != null) {
            handler.post(this::register);
        }
    }

    void updateMode(int w, int h, int f) {
        if (this.width == w && this.height == h && this.fps == f) return;
        synchronized (this) {
            if (this.width == w && this.height == h && this.fps == f) return;
            this.width = w;
            this.height = h;
            this.fps = f;
            if (handler != null) {
                handler.post(this::register);
            }
        }
    }

    synchronized void stop() {
        if (thread == null && reg == null) return;
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
            handler = null;
        }
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        unregister();
        if (lock != null) {
            try { lock.release(); } catch (RuntimeException ignored) {}
            lock = null;
        }
        if (listener != null) listener.onBeaconState(false, displayName, serviceName);
        Log.i(TAG, "beacon stopped");
    }

    private synchronized void register() {
        if (handler == null || nsd == null) return;
        unregister();

        NsdServiceInfo si = new NsdServiceInfo();
        si.setServiceName(serviceName);
        si.setServiceType(SERVICE_TYPE);
        si.setPort(videoPort);
        si.setAttribute("v", String.valueOf(TvReceiverPolicy.PROTOCOL_VERSION));
        si.setAttribute("n", displayName);
        si.setAttribute("vp", String.valueOf(videoPort));
        si.setAttribute("cp", String.valueOf(controlPort));
        si.setAttribute("ap", String.valueOf(audioPort));
        si.setAttribute("c", codecs);
        si.setAttribute("w", String.valueOf(width));
        si.setAttribute("h", String.valueOf(height));
        si.setAttribute("fps", String.valueOf(fps));
        si.setAttribute("busy", busy ? "1" : "0");

        NsdManager.RegistrationListener l = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo info) {
                String actual = info.getServiceName();
                Log.i(TAG, "registered \"" + actual + "\" (" + displayName + ") on port " + videoPort
                        + (busy ? " busy=1" : " busy=0"));
                synchronized (TvCastBeacon.this) {
                    if (reg != this) return;
                    serviceName = actual;
                    failures = 0;
                }
                if (listener != null) listener.onBeaconState(true, displayName, actual);
            }

            @Override public void onRegistrationFailed(NsdServiceInfo info, int errorCode) {
                Log.w(TAG, "registration failed for \"" + serviceName + "\": err=" + errorCode);
                synchronized (TvCastBeacon.this) {
                    if (reg != this) return;
                    reg = null;
                    if (++failures <= MAX_RETRIES && handler != null) {
                        handler.postDelayed(TvCastBeacon.this::register, RETRY_MS);
                    }
                }
                if (listener != null) listener.onBeaconState(false, displayName, serviceName);
            }

            @Override public void onServiceUnregistered(NsdServiceInfo info) {}

            @Override public void onUnregistrationFailed(NsdServiceInfo info, int errorCode) {
                Log.w(TAG, "unregistration failed: err=" + errorCode);
            }
        };

        try {
            nsd.registerService(si, NsdManager.PROTOCOL_DNS_SD, l);
            reg = l;
        } catch (RuntimeException e) {
            Log.w(TAG, "registerService threw: " + e);
            if (++failures <= MAX_RETRIES && handler != null) {
                handler.postDelayed(this::register, RETRY_MS);
            }
        }
    }

    private void unregister() {
        if (reg == null || nsd == null) return;
        try { nsd.unregisterService(reg); } catch (RuntimeException ignored) {}
        reg = null;
    }

    private static WifiManager.MulticastLock acquireMulticastLock(Context app) {
        if (Build.VERSION.SDK_INT >= 33) return null;
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm == null) return null;
            WifiManager.MulticastLock l = wm.createMulticastLock(TAG);
            l.setReferenceCounted(false);
            l.acquire();
            return l;
        } catch (RuntimeException e) {
            Log.w(TAG, "no multicast lock: " + e);
            return null;
        }
    }

    static String resolveFriendlyName(Context c) {
        String raw = null;
        try {
            raw = Settings.Global.getString(c.getContentResolver(), Settings.Global.DEVICE_NAME);
        } catch (RuntimeException ignored) {}
        if (raw == null || raw.trim().isEmpty()) {
            raw = Build.MODEL;
        }
        if (raw == null || raw.trim().isEmpty()) {
            return "Peanuts TV";
        }
        StringBuilder cleaned = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            cleaned.append(ch < 0x20 || ch == 0x7F ? ' ' : ch);
        }
        String s = cleaned.toString().trim();
        if (s.isEmpty()) return "Peanuts TV";
        int bytes = 0, i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int n = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + n > 32) break;
            bytes += n;
            i += Character.charCount(cp);
        }
        String cut = s.substring(0, i).trim();
        return cut.isEmpty() ? "Peanuts TV" : cut;
    }
}
