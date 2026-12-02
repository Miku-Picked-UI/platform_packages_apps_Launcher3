/*
 * Based on iOneUi by Orvex Studio (https://t.me/Orvex_Studio), licensed under GPL-3.0.
 * Copyright (C) 2026 Orvex Studio
 * Copyright (C) 2026 Miku-Picked UI
 *
 * Portions derived from CherryPick Icons (CPI-Kostubet-Edition) by Kostubet and its
 * contributors (https://github.com/Kostubet/CPI-Kostubet-Edition), licensed under GPL-3.0.
 */

package com.android.launcher3.picked;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.util.Log;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewGroup;
import android.window.ScreenCaptureInternal;

/**
 * Hardware-accelerated Launcher DragLayer overlay that captures the live app window SurfaceControl
 * via {@link ScreenCaptureInternal#captureLayers} and renders it through Skia's 3x3 projective
 * homography ({@link AppWindowDeformation#writeProjectiveMatrix}) + liquid droplet capsule clip
 * ({@link Ba31kGenieMotion}), matching iOneUi's exact Genie funnel open &amp; close animation.
 */
public final class GenieWarpOverlayView extends View {
    private static final String TAG = "GenieWarpOverlayView";
    private static final float CAPTURE_SCALE = 0.55f;
    private static final long CROSSFADE_NS = 85_000_000L;

    private static volatile Handler sCaptureHandler;

    private final Ba31kGenieMotion mGenie = new Ba31kGenieMotion();
    private final Matrix mProjMatrix = new Matrix();
    private final float[] mScratch16 = new float[16];
    private final RectF mDrawRect = new RectF();
    private final Rect mSrcRect = new Rect();
    private final Rect mContentCrop = new Rect();
    private final Path mClipPath = new Path();
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    private final boolean mOpening;
    private final boolean mDroplet;
    private final double mStrength;
    private final double mResponse;
    private final double mDamping;
    private final float mIconLeftFrac;
    private final float mIconWidthFrac;
    private final float mIconRow;
    private final Rect mCaptureCrop;
    private final Object mCaptureToken = new Object();

    private SurfaceControl mLeashCopy;
    private volatile Bitmap mBitmap;
    private volatile Bitmap mPrevBitmap;
    private volatile long mCrossfadeStartNs = 0L;
    private volatile boolean mSecure = false;
    private volatile boolean mDetached = false;

    private boolean mHasProj = false;
    private float mCornerRadius = 0f;
    private float mDrawAlpha = 0f;
    private float mLastOpenFraction = 0f;

    private GenieWarpOverlayView(
            Context context,
            SurfaceControl leash,
            Rect captureCrop,
            RectF iconBounds,
            int screenWidth,
            int screenHeight,
            boolean opening) {
        super(context);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        mOpening = opening;
        mDroplet = IosAppMotion.isDropletEnabled(context);
        int mode = IosAppMotion.mode(context);
        // Strong visible Genie trapezoid funnel matching demo.mp4 (ba31k = 1.25, CPI = 0.95).
        mStrength = (mode == IosAppMotion.MODE_CPI_GENIE) ? 0.95 : 1.25;
        mResponse = opening
                ? IosAppMotion.openResponseSec(context)
                : IosAppMotion.closeResponseSec(context);
        mDamping = (mode == IosAppMotion.MODE_CPI_GENIE) ? 1.0 : IosAppMotion.damping(context);

        float sw = Math.max(1f, screenWidth);
        float sh = Math.max(1f, screenHeight);
        mIconLeftFrac = Math.max(0f, Math.min(1f, iconBounds.centerX() / sw));
        mIconWidthFrac = Math.max(0.04f, Math.min(0.6f, iconBounds.width() / sw));
        mIconRow = Math.max(-1f, Math.min(1f, (iconBounds.centerY() / sh) * 2f - 1f));
        // Transition leashes are boundless container layers in SurfaceFlinger: a non-empty
        // sourceCrop is mandatory or ScreenCaptureInternal.captureLayers fails with -22 (EINVAL).
        if (captureCrop != null && captureCrop.width() > 0 && captureCrop.height() > 0) {
            mCaptureCrop = new Rect(0, 0, captureCrop.width(), captureCrop.height());
        } else {
            mCaptureCrop = new Rect(0, 0, Math.max(1, screenWidth), Math.max(1, screenHeight));
        }

        try {
            if (leash != null && leash.isValid()) {
                mLeashCopy = new SurfaceControl(leash, "GenieWarpOverlay");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to copy leash for Genie warp", t);
            mLeashCopy = null;
        }
    }

    /**
     * Attaches a Genie warp overlay into {@code parent} (the Launcher DragLayer). If
     * {@code insertBelow} is a child of {@code parent} (such as FloatingIconView), inserts right
     * below it so the morphing app icon renders cleanly on top.
     */
    public static GenieWarpOverlayView attach(
            ViewGroup parent,
            View insertBelow,
            SurfaceControl leash,
            Rect captureCrop,
            RectF iconBounds,
            int screenWidth,
            int screenHeight,
            boolean opening) {
        if (parent == null || leash == null || !leash.isValid()) {
            return null;
        }
        GenieWarpOverlayView view = new GenieWarpOverlayView(
                parent.getContext(), leash, captureCrop, iconBounds,
                screenWidth, screenHeight, opening);
        if (view.mLeashCopy == null) {
            return null;
        }
        ViewGroup.LayoutParams lp = new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        int idx = (insertBelow != null) ? parent.indexOfChild(insertBelow) : -1;
        if (idx < 0) {
            // Keep FloatingIconView / FloatingWidgetView on top so the icon crossfades cleanly.
            for (int i = parent.getChildCount() - 1; i >= 0; i--) {
                String name = parent.getChildAt(i).getClass().getSimpleName();
                if (name.contains("Floating")) {
                    idx = i;
                }
            }
        }
        if (idx >= 0) {
            parent.addView(view, idx, lp);
        } else {
            parent.addView(view, lp);
        }
        view.triggerCaptures();
        return view;
    }

    private static Handler getCaptureHandler() {
        Handler h = sCaptureHandler;
        if (h == null) {
            synchronized (GenieWarpOverlayView.class) {
                h = sCaptureHandler;
                if (h == null) {
                    HandlerThread ht = new HandlerThread("GenieCapture",
                            Process.THREAD_PRIORITY_DISPLAY);
                    ht.start();
                    h = new Handler(ht.getLooper());
                    sCaptureHandler = h;
                }
            }
        }
        return h;
    }

    private void triggerCaptures() {
        Handler h = getCaptureHandler();
        h.postAtTime(this::captureOnce, mCaptureToken, android.os.SystemClock.uptimeMillis());
        if (mOpening) {
            // Re-capture once the app draws its first content frame / replaces splash screen.
            long now = android.os.SystemClock.uptimeMillis();
            h.postAtTime(this::captureOnce, mCaptureToken, now + 24L);
            h.postAtTime(this::captureOnce, mCaptureToken, now + 60L);
            h.postAtTime(this::captureOnce, mCaptureToken, now + 115L);
        }
    }

    private void captureOnce() {
        if (mDetached || mSecure) return;
        SurfaceControl sc = mLeashCopy;
        if (sc == null || !sc.isValid()) return;
        try {
            ScreenCaptureInternal.LayerCaptureArgs args =
                    new ScreenCaptureInternal.LayerCaptureArgs.Builder(sc)
                            .setSourceCrop(mCaptureCrop)
                            .setFrameScale(CAPTURE_SCALE)
                            .build();
            ScreenCaptureInternal.ScreenshotHardwareBuffer buf =
                    ScreenCaptureInternal.captureLayers(args);
            if (buf == null) return;
            if (buf.containsSecureLayers()) {
                mSecure = true;
                postInvalidate();
                return;
            }
            Bitmap bmp = buf.asBitmap();
            if (bmp == null || bmp.getWidth() <= 1 || bmp.getHeight() <= 1) return;
            if (mDetached) {
                bmp.recycle();
                return;
            }
            // Skip completely transparent frame-0 captures on app open so we never flash blank.
            if (mOpening && mBitmap == null && !hasVisiblePixels(bmp)) {
                bmp.recycle();
                return;
            }
            mPrevBitmap = mBitmap;
            mBitmap = bmp;
            if (mPrevBitmap != null) {
                mCrossfadeStartNs = System.nanoTime();
            }
            postInvalidate();
        } catch (Throwable t) {
            Log.w(TAG, "captureLayers failed", t);
        }
    }

    private static boolean hasVisiblePixels(Bitmap bmp) {
        try {
            // Hardware bitmaps cannot call getPixel directly; copy a tiny 4x4 sample if needed.
            Bitmap sample = Bitmap.createScaledBitmap(bmp, 4, 4, false);
            Bitmap sw = (sample.getConfig() == Bitmap.Config.HARDWARE)
                    ? sample.copy(Bitmap.Config.ARGB_8888, false)
                    : sample;
            boolean visible = false;
            if (sw != null) {
                for (int y = 0; y < sw.getHeight() && !visible; y++) {
                    for (int x = 0; x < sw.getWidth(); x++) {
                        if ((sw.getPixel(x, y) >>> 24) > 16) {
                            visible = true;
                            break;
                        }
                    }
                }
                if (sw != sample) sw.recycle();
            }
            if (sample != bmp) sample.recycle();
            return visible;
        } catch (Throwable ignored) {
            return true;
        }
    }

    public boolean updateFrame(
            RectF rect, float openFraction, float baseCornerRadius, float alpha) {
        return updateFrame(rect, null, openFraction, baseCornerRadius, alpha);
    }

    /**
     * Updates the current animation frame.
     *
     * @param rect             Visible cropped window bounds in DragLayer coordinates.
     * @param contentCrop      Optional source crop within the captured full-window buffer so the
     *                         overlay aligns 1:1 with the real SurfaceControl crop during open.
     * @param openFraction     0 = icon size, 1 = full screen (works for both open and close).
     * @param baseCornerRadius Base corner radius in DragLayer pixels.
     * @param alpha            Target window alpha in [0, 1].
     * @return {@code true} if this overlay is actively drawing the warped window and the caller
     *         should hide the real SurfaceControl leash ({@code alpha = 0}) for this frame.
     */
    public boolean updateFrame(
            RectF rect, Rect contentCrop, float openFraction, float baseCornerRadius, float alpha) {
        if (mDetached || rect == null || rect.width() < 1f || rect.height() < 1f) {
            return false;
        }
        mDrawRect.set(rect);
        if (contentCrop != null && contentCrop.width() > 0 && contentCrop.height() > 0) {
            mContentCrop.set(contentCrop);
        } else {
            mContentCrop.setEmpty();
        }
        mDrawAlpha = Math.max(0f, Math.min(1f, alpha));
        mLastOpenFraction = Math.max(0f, Math.min(1f, openFraction));

        AppWindowDeformation def = mGenie.sample(
                mLastOpenFraction,
                mIconLeftFrac,
                mIconWidthFrac,
                mIconRow,
                mStrength,
                mResponse,
                mDamping,
                1.0,
                mOpening,
                System.nanoTime());

        // On app open, smoothly relax Genie warp to identity before handoff so the live window
        // lands pixel-perfect full screen with zero shift or pop.
        if (mOpening && def != null && mLastOpenFraction > 0.80f) {
            float remain = Math.max(0f, (0.97f - mLastOpenFraction) / 0.17f);
            def = AppWindowDeformation.lerpToIdentity(def, remain);
        }

        if (def != null && def != AppWindowDeformation.IDENTITY
                && def.isVisible(rect.width(), rect.height())) {
            mHasProj = def.writeProjectiveMatrix(
                    mProjMatrix, rect.left, rect.top, rect.width(), rect.height(), mScratch16);
        } else {
            mHasProj = false;
            mProjMatrix.reset();
        }

        if (mDroplet) {
            float droplet = Ba31kGenieMotion.droplet(mLastOpenFraction, mOpening, 1.0);
            float maxCapsule = Math.min(rect.width(), rect.height()) * 0.5f;
            float clampedBase = Math.min(baseCornerRadius, maxCapsule);
            mCornerRadius = clampedBase + (maxCapsule - clampedBase) * droplet * 0.92f;
        } else {
            mCornerRadius = Math.min(baseCornerRadius, Math.min(rect.width(), rect.height()) * 0.5f);
        }

        boolean active = isActive();
        invalidate();
        return active;
    }

    public boolean isActive() {
        if (mDetached || mSecure || mDrawAlpha <= 0.01f) return false;
        Bitmap bmp = mBitmap;
        if (bmp == null || bmp.isRecycled()) return false;
        if (mOpening && mLastOpenFraction >= 0.985f) return false;
        return true;
    }

    private void computeSrcRect(Bitmap bmp, Rect out) {
        int bw = bmp.getWidth();
        int bh = bmp.getHeight();
        if (mContentCrop.isEmpty() || mCaptureCrop.width() <= 0 || mCaptureCrop.height() <= 0) {
            out.set(0, 0, bw, bh);
            return;
        }
        float sx = bw / (float) mCaptureCrop.width();
        float sy = bh / (float) mCaptureCrop.height();
        int l = Math.max(0, Math.min(bw - 1, Math.round(mContentCrop.left * sx)));
        int t = Math.max(0, Math.min(bh - 1, Math.round(mContentCrop.top * sy)));
        int r = Math.max(l + 1, Math.min(bw, Math.round(mContentCrop.right * sx)));
        int b = Math.max(t + 1, Math.min(bh, Math.round(mContentCrop.bottom * sy)));
        out.set(l, t, r, b);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!isActive()) return;
        Bitmap bmp = mBitmap;
        if (bmp == null || bmp.isRecycled()) return;

        canvas.save();
        if (mHasProj) {
            canvas.concat(mProjMatrix);
        }
        mClipPath.rewind();
        mClipPath.addRoundRect(mDrawRect, mCornerRadius, mCornerRadius, Path.Direction.CW);
        canvas.clipPath(mClipPath);

        Bitmap prev = mPrevBitmap;
        long fadeStart = mCrossfadeStartNs;
        float blend = 1f;
        if (prev != null && !prev.isRecycled() && fadeStart > 0L) {
            float t = (System.nanoTime() - fadeStart) / (float) CROSSFADE_NS;
            if (t < 1f) {
                blend = Math.max(0f, Math.min(1f, t));
                computeSrcRect(prev, mSrcRect);
                mPaint.setAlpha(Math.round(mDrawAlpha * 255f));
                canvas.drawBitmap(prev, mSrcRect, mDrawRect, mPaint);
            } else {
                mPrevBitmap = null;
            }
        }

        computeSrcRect(bmp, mSrcRect);
        mPaint.setAlpha(Math.round(mDrawAlpha * blend * 255f));
        canvas.drawBitmap(bmp, mSrcRect, mDrawRect, mPaint);
        canvas.restore();
    }

    public void detach() {
        if (mDetached) return;
        mDetached = true;
        getCaptureHandler().removeCallbacksAndMessages(mCaptureToken);
        ViewGroup parent = (ViewGroup) getParent();
        if (parent != null) {
            parent.removeView(this);
        }
        SurfaceControl sc = mLeashCopy;
        mLeashCopy = null;
        if (sc != null) {
            getCaptureHandler().post(() -> {
                try {
                    sc.release();
                } catch (Throwable ignored) {}
            });
        }
        mBitmap = null;
        mPrevBitmap = null;
    }
}
