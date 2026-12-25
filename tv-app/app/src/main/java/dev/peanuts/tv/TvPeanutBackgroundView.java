// SPDX-License-Identifier: GPL-3.0-only
package dev.peanuts.tv;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.provider.Settings;
import android.view.Choreographer;
import android.view.View;

/**
 * Port of the handheld app's {@code PeanutBackgroundView} scrolling peanut grid for the TV
 * idle and Preparing shaders screens. Zero per-frame allocation, capped at ~60 redraws/s,
 * and pauses automatically when animations/reduced-motion are disabled or while streaming.
 */
final class TvPeanutBackgroundView extends View implements Choreographer.FrameCallback {
    private static final float GRID_DEG = -14f;
    private static final float TILE_DP = 76f;
    private static final float STEP_DP = 124f;
    private static final float ROW_DP = 96f;
    private static final float SPEED_X_DP = 9f;
    private static final float SPEED_Y_DP = 6f;
    private static final long MIN_FRAME_NS = 15_000_000L;
    private static final int DARK_ALPHA = 40;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private Bitmap tile;
    private boolean wanted;
    private boolean attached;
    private boolean posted;
    private long lastNs;
    private double phase;

    TvPeanutBackgroundView(Context c) {
        super(c);
        density = getResources().getDisplayMetrics().density;
        paint.setAlpha(DARK_ALPHA);
        setBackgroundColor(TvLook.BG);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setRunning(boolean on) {
        wanted = on;
        update();
    }

    private boolean animationsAllowed() {
        if (!ValueAnimator.areAnimatorsEnabled()) return false;
        try {
            float scale = Settings.Global.getFloat(
                    getContext().getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            return scale > 0f;
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    private boolean isAnimating() {
        return wanted && attached && animationsAllowed();
    }

    private void update() {
        boolean run = isAnimating();
        if (run && !posted) {
            lastNs = 0L;
            posted = true;
            Choreographer.getInstance().postFrameCallback(this);
        } else if (!run && posted) {
            posted = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }
    }

    @Override public void doFrame(long nowNs) {
        posted = false;
        if (!isAnimating()) return;
        if (lastNs == 0L) lastNs = nowNs;
        long dt = nowNs - lastNs;
        if (dt >= MIN_FRAME_NS) {
            phase += Math.min(dt, 100_000_000L) / 1e9;
            lastNs = nowNs;
            invalidate();
        }
        posted = true;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        attached = true;
        update();
    }

    @Override protected void onDetachedFromWindow() {
        attached = false;
        update();
        super.onDetachedFromWindow();
    }

    private Bitmap peanutTile() {
        if (tile == null) {
            int px = Math.max(1, Math.round(TILE_DP * density));
            Drawable d = getContext().getDrawable(R.drawable.ic_peanut);
            tile = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
            if (d != null) {
                d.setBounds(0, 0, px, px);
                d.draw(new Canvas(tile));
            }
        }
        return tile;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) return;

        Bitmap b = peanutTile();
        float step = STEP_DP * density;
        float row = ROW_DP * density;
        float half = b.getWidth() / 2f;
        double wx = phase * SPEED_X_DP * density;
        double wy = phase * SPEED_Y_DP * density;
        int shiftC = (int) Math.floor(wx / step);
        int shiftR = (int) Math.floor(wy / (2.0 * row));
        float cx = w / 2f;
        float cy = h / 2f;
        float reach = (float) Math.hypot(w, h) / 2f + step;
        int cols = (int) Math.ceil(reach / step) + 1;
        int rows = 2 * ((int) Math.ceil(reach / row / 2.0) + 1);

        canvas.save();
        canvas.rotate(GRID_DEG, cx, cy);
        for (int r = -rows; r <= rows; r++) {
            int rowId = r - 2 * shiftR - 1;
            boolean odd = (rowId & 1) == 0;
            float y = cy + (float) (rowId * (double) row + wy);
            double xShift = odd ? step / 2.0 : 0.0;
            float tilt = odd ? 28f : -8f;
            for (int c = -cols; c <= cols; c++) {
                int colId = c - shiftC - 1;
                float x = cx + (float) (colId * (double) step + xShift + wx);
                canvas.save();
                canvas.translate(x, y);
                canvas.rotate(tilt);
                canvas.drawBitmap(b, -half, -half, paint);
                canvas.restore();
            }
        }
        canvas.restore();
    }
}
