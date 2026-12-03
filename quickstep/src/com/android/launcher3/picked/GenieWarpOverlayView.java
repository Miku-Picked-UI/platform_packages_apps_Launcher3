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
    private final RectF mTargetIconBounds = new RectF();
    private final Rect mCaptureCrop;
    private final Object mCaptureToken = new Object();
    private final float mCloseStiffness;
    private final float mCloseDamping;

    private SurfaceControl mLeashCopy;
    private volatile Bitmap mBitmap;
    private volatile Bitmap mPrevBitmap;
    private volatile long mCrossfadeStartNs = 0L;
    private volatile boolean mSecure = false;
    private volatile boolean mDetached = false;

    private boolean mHasProj = false;
    private float mCornerRadius = 0f;
    private float mBaseCornerRadius = 0f;
    private float mDrawAlpha = 0f;
    private float mLastOpenFraction = 0f;

    // Velocity tracking + self-driven parallel completion when WM/Launcher interrupts a close.
    private long mPrevUpdateNs = 0L;
    private final RectF mPrevRect = new RectF();
    private float mVelCx = 0f, mVelCy = 0f, mVelW = 0f, mVelH = 0f;
    private boolean mParallelFinishing = false;
    private long mParallelStartNs = 0L;
    private long mParallelLastNs = 0L;
    private float mParallelStartW = 1f;
    private float mParallelStartDist = 1f;
    private float mParallelStartOpenFrac = 1f;
    private float mParallelStartAlpha = 1f;
    private final Runnable mParallelFrame = this::stepParallelFinish;
    private final Runnable mSafetyDetach = this::detach;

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
        // Strong visible Genie trapezoid funnel matching demo.mp4 (iOS 27 = 1.45, CPI = 1.25).
        mStrength = (mode == IosAppMotion.MODE_CPI_GENIE) ? 1.25 : 1.45;
        mResponse = opening
                ? IosAppMotion.openResponseSec(context)
                : IosAppMotion.closeResponseSec(context);
        mDamping = (mode == IosAppMotion.MODE_CPI_GENIE) ? 1.0 : IosAppMotion.damping(context);
        mCloseStiffness = IosAppMotion.closeStiffness(context);
        mCloseDamping = IosAppMotion.closeDamping(context);
        mTargetIconBounds.set(iconBounds);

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
        // Safety watchdog: an aborted WM transition can never leave a stale overlay stuck on home.
        view.postDelayed(view.mSafetyDetach, 1600L);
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
        if (mOpening) {
            // Async capture + retries once the app draws its first content frame / replaces splash.
            long now = android.os.SystemClock.uptimeMillis();
            h.postAtTime(this::captureOnce, mCaptureToken, now);
            h.postAtTime(this::captureOnce, mCaptureToken, now + 24L);
            h.postAtTime(this::captureOnce, mCaptureToken, now + 60L);
            h.postAtTime(this::captureOnce, mCaptureToken, now + 115L);
        } else {
            // Closing app is already rendered on screen: capture immediately so frame 0 after
            // finger lift is warped in 3D Genie + droplet with zero stock rectangle flash.
            captureOnce();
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
        if (mDetached || mParallelFinishing || rect == null
                || rect.width() < 1f || rect.height() < 1f) {
            return false;
        }
        long nowNs = System.nanoTime();
        if (mPrevUpdateNs > 0L && !mPrevRect.isEmpty()) {
            float dt = (nowNs - mPrevUpdateNs) * 1e-9f;
            if (dt > 0.001f && dt < 0.1f) {
                float blend = 0.5f;
                mVelCx = mVelCx * (1f - blend) + ((rect.centerX() - mPrevRect.centerX()) / dt) * blend;
                mVelCy = mVelCy * (1f - blend) + ((rect.centerY() - mPrevRect.centerY()) / dt) * blend;
                mVelW = mVelW * (1f - blend) + ((rect.width() - mPrevRect.width()) / dt) * blend;
                mVelH = mVelH * (1f - blend) + ((rect.height() - mPrevRect.height()) / dt) * blend;
            }
        }
        mPrevUpdateNs = nowNs;
        mPrevRect.set(rect);
        mBaseCornerRadius = baseCornerRadius;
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

    /**
     * Hands this closing overlay over to an independent self-driven spring loop so it finishes
     * flying smoothly into its icon in parallel even after WM/Launcher cancels the closing
     * transition (e.g. when the user immediately taps another app mid-close).
     */
    public void finishInParallel() {
        if (mDetached || mParallelFinishing) return;
        if (mOpening || mSecure || mBitmap == null || mBitmap.isRecycled()
                || mDrawRect.isEmpty() || mTargetIconBounds.isEmpty() || mDrawAlpha <= 0.02f) {
            detach();
            return;
        }
        mParallelFinishing = true;
        // Release SurfaceControl immediately so WM can start the next app with zero contention.
        getCaptureHandler().removeCallbacksAndMessages(mCaptureToken);
        SurfaceControl sc = mLeashCopy;
        mLeashCopy = null;
        if (sc != null) {
            getCaptureHandler().post(() -> {
                try {
                    sc.release();
                } catch (Throwable ignored) {}
            });
        }
        long now = System.nanoTime();
        mParallelStartNs = now;
        mParallelLastNs = now;
        mParallelStartW = Math.max(mDrawRect.width(), mTargetIconBounds.width() + 1f);
        mParallelStartDist = Math.max(1f, (float) Math.hypot(
                mDrawRect.centerX() - mTargetIconBounds.centerX(),
                mDrawRect.centerY() - mTargetIconBounds.centerY()));
        mParallelStartOpenFrac = Math.max(0.05f, mLastOpenFraction);
        mParallelStartAlpha = mDrawAlpha;
        // Clamp tracked velocities so a dropped frame right before handoff never spikes.
        mVelCx = Math.max(-8000f, Math.min(8000f, mVelCx));
        mVelCy = Math.max(-8000f, Math.min(8000f, mVelCy));
        mVelW = Math.max(-8000f, Math.min(8000f, mVelW));
        mVelH = Math.max(-8000f, Math.min(8000f, mVelH));
        removeCallbacks(mSafetyDetach);
        postDelayed(mSafetyDetach, 1400L);
        postOnAnimation(mParallelFrame);
    }

    public boolean isFinishingInParallel() {
        return mParallelFinishing;
    }

    private void stepParallelFinish() {
        if (mDetached || !mParallelFinishing) return;
        long now = System.nanoTime();
        float dt = Math.min(0.033f, Math.max(0.001f, (now - mParallelLastNs) * 1e-9f));
        mParallelLastNs = now;

        float cx = mDrawRect.centerX();
        float cy = mDrawRect.centerY();
        float w = mDrawRect.width();
        float h = mDrawRect.height();

        float targetCx = mTargetIconBounds.centerX();
        float targetCy = mTargetIconBounds.centerY();
        float targetW = Math.max(1f, mTargetIconBounds.width());
        float targetH = Math.max(1f, mTargetIconBounds.height());

        // Balanced springs so position and size converge together onto the icon (instead of width
        // finishing early and fading out in mid-air before reaching the icon).
        float kx = mCloseStiffness * 1.05f;
        float ky = mCloseStiffness * 1.00f;
        float ks = mCloseStiffness * 0.95f;
        float cxDamp = 2f * Math.min(0.96f, mCloseDamping * 1.04f) * (float) Math.sqrt(kx);
        float cyDamp = 2f * Math.min(0.96f, mCloseDamping * 1.02f) * (float) Math.sqrt(ky);
        float csDamp = 2f * Math.min(0.96f, mCloseDamping * 1.02f) * (float) Math.sqrt(ks);

        // Semi-implicit Euler sub-steps (2x) for unconditionally stable 120Hz spring physics.
        float subDt = dt * 0.5f;
        for (int i = 0; i < 2; i++) {
            mVelCx += (-kx * (cx - targetCx) - cxDamp * mVelCx) * subDt;
            mVelCy += (-ky * (cy - targetCy) - cyDamp * mVelCy) * subDt;
            mVelW += (-ks * (w - targetW) - csDamp * mVelW) * subDt;
            mVelH += (-ks * (h - targetH) - csDamp * mVelH) * subDt;
            cx += mVelCx * subDt;
            cy += mVelCy * subDt;
            w = Math.max(targetW * 0.6f, w + mVelW * subDt);
            h = Math.max(targetH * 0.6f, h + mVelH * subDt);
        }

        mDrawRect.set(cx - w * 0.5f, cy - h * 0.5f, cx + w * 0.5f, cy + h * 0.5f);
        float span = Math.max(1f, mParallelStartW - targetW);
        float sizeFrac = Math.max(0f, Math.min(1f, (w - targetW) / span));
        float distNow = (float) Math.hypot(cx - targetCx, cy - targetCy);
        float posFrac = Math.max(0f, Math.min(1f, distNow / mParallelStartDist));
        float fracLeft = Math.max(sizeFrac, posFrac);
        mLastOpenFraction = mParallelStartOpenFrac * fracLeft;
        float progress = 1f - mLastOpenFraction;
        mDrawAlpha = Math.min(mParallelStartAlpha,
                1f - Math.max(0f, Math.min(1f, (progress - 0.72f) / 0.24f)));

        AppWindowDeformation def = mGenie.sample(
                mLastOpenFraction,
                mIconLeftFrac,
                mIconWidthFrac,
                mIconRow,
                mStrength,
                mResponse,
                mDamping,
                1.0,
                false,
                now);
        if (def != null && def != AppWindowDeformation.IDENTITY
                && def.isVisible(w, h)) {
            mHasProj = def.writeProjectiveMatrix(
                    mProjMatrix, mDrawRect.left, mDrawRect.top, w, h, mScratch16);
        } else {
            mHasProj = false;
            mProjMatrix.reset();
        }
        float maxCapsule = Math.min(w, h) * 0.5f;
        if (mDroplet) {
            float droplet = Ba31kGenieMotion.droplet(mLastOpenFraction, false, 1.0);
            float base = Math.min(Math.max(mBaseCornerRadius, maxCapsule * progress), maxCapsule);
            mCornerRadius = base + (maxCapsule - base) * droplet * 0.92f;
        } else {
            mCornerRadius = Math.min(mBaseCornerRadius, maxCapsule);
        }

        boolean settled = (distNow < 2.5f
                && Math.abs(w - targetW) < 2.5f
                && Math.abs(mVelCx) < 50f
                && Math.abs(mVelCy) < 50f)
                || (mDrawAlpha <= 0.01f && distNow < Math.max(24f, targetW * 0.45f))
                || (now - mParallelStartNs) > 1_200_000_000L;

        invalidate();
        if (settled) {
            detach();
        } else {
            postOnAnimation(mParallelFrame);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        detach();
    }

    public void detach() {
        if (mDetached) return;
        mDetached = true;
        mParallelFinishing = false;
        removeCallbacks(mParallelFrame);
        removeCallbacks(mSafetyDetach);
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
