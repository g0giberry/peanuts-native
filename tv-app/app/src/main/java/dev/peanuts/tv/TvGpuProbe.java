// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import android.app.ActivityManager;
import android.content.Context;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.util.Log;

/**
 * One-time off-thread GPU/EGL/RAM probe for {@code PNST} diagnostics.
 * Never calls {@code EGL14.eglTerminate} on {@code EGL_DEFAULT_DISPLAY} because
 * Android HWUI's {@code RenderThread} shares that display.
 */
final class TvGpuProbe {
    private static final String TAG = "PeanutsTv";
    private static final int EGL_OPENGL_ES3_BIT_KHR = 0x0040;
    private static final String EXT_PRESENTATION_TIME = "EGL_ANDROID_presentation_time";

    private TvGpuProbe() {}

    static String probe(Context app) {
        String renderer = null;
        String glVersion = null;
        boolean hasPresentationTime = false;
        long totalRamMb = 0L;

        try {
            ActivityManager am = app.getSystemService(ActivityManager.class);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                if (mi.totalMem > 0L) {
                    totalRamMb = mi.totalMem / (1024L * 1024L);
                }
            }
        } catch (RuntimeException ignored) {}

        EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        EGLSurface surface = EGL14.EGL_NO_SURFACE;
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] ver = new int[2];
            if (display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, ver, 0, ver, 1)) {
                String eglExt = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS);
                hasPresentationTime = hasExtension(eglExt, EXT_PRESENTATION_TIME);

                EGLConfig[] cfg = new EGLConfig[1];
                int[] num = new int[1];
                int[] attrEs3 = {
                        EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_NONE
                };
                int[] attrEs2 = {
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_NONE
                };

                EGLConfig chosen = null;
                int clientVer = 2;
                if (EGL14.eglChooseConfig(display, attrEs3, 0, cfg, 0, 1, num, 0) && num[0] > 0) {
                    ctx = EGL14.eglCreateContext(display, cfg[0], EGL14.EGL_NO_CONTEXT,
                            new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
                    if (ctx != EGL14.EGL_NO_CONTEXT) {
                        chosen = cfg[0];
                        clientVer = 3;
                    }
                }
                if (chosen == null && EGL14.eglChooseConfig(display, attrEs2, 0, cfg, 0, 1, num, 0) && num[0] > 0) {
                    ctx = EGL14.eglCreateContext(display, cfg[0], EGL14.EGL_NO_CONTEXT,
                            new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
                    if (ctx != EGL14.EGL_NO_CONTEXT) {
                        chosen = cfg[0];
                    }
                }
                if (chosen != null && ctx != EGL14.EGL_NO_CONTEXT) {
                    surface = EGL14.eglCreatePbufferSurface(display, chosen,
                            new int[] {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
                    if (surface != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, surface, surface, ctx)) {
                        renderer = GLES20.glGetString(GLES20.GL_RENDERER);
                        glVersion = GLES20.glGetString(GLES20.GL_VERSION);
                    }
                }
                Log.i(TAG, "tv_gpu probed (es=" + clientVer + ", pt=" + hasPresentationTime
                        + ", ramMB=" + totalRamMb + "): " + renderer + " / " + glVersion);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "tv_gpu probe failed: " + e.getMessage());
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY) {
                try {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                } catch (RuntimeException ignored) {}
                if (surface != EGL14.EGL_NO_SURFACE) {
                    try { EGL14.eglDestroySurface(display, surface); } catch (RuntimeException ignored) {}
                }
                if (ctx != EGL14.EGL_NO_CONTEXT) {
                    try { EGL14.eglDestroyContext(display, ctx); } catch (RuntimeException ignored) {}
                }
            }
            try { EGL14.eglReleaseThread(); } catch (RuntimeException ignored) {}
        }

        return TvReceiverPolicy.formatTvGpuSummary(renderer, glVersion, hasPresentationTime, totalRamMb);
    }

    private static boolean hasExtension(String extList, String target) {
        if (extList == null || extList.isEmpty() || target == null || target.isEmpty()) return false;
        int len = extList.length();
        int i = 0;
        while (i < len) {
            while (i < len && Character.isWhitespace(extList.charAt(i))) i++;
            int start = i;
            while (i < len && !Character.isWhitespace(extList.charAt(i))) i++;
            if (i > start && extList.regionMatches(start, target, 0, target.length())
                    && (i - start) == target.length()) {
                return true;
            }
        }
        return false;
    }
}
